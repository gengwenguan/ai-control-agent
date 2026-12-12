use std::path::PathBuf;

use moq_net::setup;
use moq_tokio::client;
use url::Url;

use super::*;

pub const MAX_JPEG: usize = 2 * 1024 * 1024;
pub const SNAPSHOT_AGE: Duration = Duration::from_secs(6);
const SCREENSHOTS: &str = "screenshots";
const TAP: &str = "/api/v1/actions/tap";

pub struct HubConfig {
    url: Url,
    room: String,
    token: String,
    roots: PathBuf,
}

impl HubConfig {
    pub fn new(address: &str, room: String, token: String, roots: PathBuf) -> Result<Self> {
        let url = Url::parse(address).context("invalid Hub address")?;
        ensure!(
            url.scheme() == "moqt"
                && url.host_str().is_some()
                && url.port().is_some_and(|port| port > 0)
                && url.username().is_empty()
                && url.password().is_none()
                && matches!(url.path(), "" | "/")
                && url.query().is_none()
                && url.fragment().is_none(),
            "invalid Hub address"
        );
        ensure!(
            (1..=64).contains(&room.len())
                && room
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b"-_".contains(&b))
                && token.len() == 64
                && token.bytes().all(|b| b.is_ascii_hexdigit()),
            "invalid Hub room or device token"
        );
        Ok(Self {
            url,
            room,
            token,
            roots,
        })
    }
}

impl Bridge {
    pub fn start_hub(config: HubConfig, instance: String, audio: bool) -> Result<Self> {
        let runtime = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()?;
        let (state, events) = Shared::new();
        let (stop, mut stopped) = watch::channel(false);
        let shared = state.clone();
        state.alive.store(true, Ordering::Release);
        let worker = thread::Builder::new()
            .name("moq-hub".into())
            .spawn(move || {
                runtime.block_on(async {
                    tokio::select! {
                        _ = stopped.changed() => (),
                        _ = reconnect(config, &instance, audio, &shared) => (),
                    }
                });
                shared.alive.store(false, Ordering::Release);
            })?;
        Ok(Self {
            state,
            identity: None,
            local_addr: None,
            events,
            stop,
            worker: Mutex::new(Some(worker)),
        })
    }
}

async fn reconnect(config: HubConfig, instance: &str, audio: bool, state: &Shared) {
    let mut delay = Duration::from_secs(1);
    for attempt in 1u64.. {
        let id = format!("{instance}-{attempt:x}");
        let started = Instant::now();
        let _ = state.events.try_send(Event::HubStatus {
            phase: "connecting",
        });
        let phase = connect(&config, &id, instance, audio, state).await;
        state.peers.lock().unwrap().remove(&id);
        let _ = state.events.try_send(Event::Closed {
            id,
            reason: CloseReason::TransportClosed,
            detail: String::new(),
            video: None,
        });
        let _ = state.events.try_send(Event::HubStatus { phase });
        if started.elapsed() >= Duration::from_secs(30) {
            delay = Duration::from_secs(1);
        }
        tokio::time::sleep(delay).await;
        delay = (delay * 2).min(Duration::from_secs(16));
    }
}

async fn connect(
    config: &HubConfig,
    id: &str,
    instance: &str,
    audio: bool,
    state: &Shared,
) -> &'static str {
    let commands_namespace = format!("remote/{}/control/{id}", config.room);
    let Ok(mut publication) = Publication::new(
        &format!("remote/{}/device", config.room),
        Some(ControlCatalog {
            control_session_id: id.into(),
            commands_namespace: commands_namespace.clone(),
            commands_track: COMMANDS.into(),
            results_track: RESULTS.into(),
            video_feedback_track: String::new(),
            drag_move_track: None,
            drag_move_action_anchor: false,
            media_switch: false,
            snapshot_track: Some(SCREENSHOTS.into()),
        }),
        audio,
    ) else {
        return "room_failed";
    };
    let incoming = moq_tokio::origin::spawn();
    let mut cfg = client::Config::default();
    cfg.connect.version = vec![crate::VERSION.parse().expect("known version")];
    cfg.connect.tls.root = vec![config.roots.clone()];
    cfg.quic.gso = Some(false);
    cfg.quic.max_streams = Some(128);
    let mut limits = session::Limits::default();
    limits.announces = 1;
    limits.live_edges = Some(64 * 1024);
    let Ok(client) = cfg.init() else {
        return "tls_failed";
    };
    let client = client
        .with_reconnect(false)
        .with_credentials(setup::Token {
            kind: 0,
            value: config.token.as_bytes().to_vec(),
        })
        .with_publisher(&publication.origin)
        .with_subscriber(incoming.clone())
        .with_limits(limits);
    let Ok(Ok(connection)) =
        tokio::time::timeout(MAX_WAIT, client.connect(config.url.clone())).await
    else {
        return "connect_failed";
    };
    let work = async {
        let (_route, commands) = subscribe_commands(&incoming, &commands_namespace).await?;
        run_control(&mut publication, commands, id, instance, state).await
    };
    let phase = tokio::select! {
        result = work => match result {
            Ok(()) => "disconnected",
            Err(error) if error.is::<CloseReason>() => "command_failed",
            Err(_) => "room_failed",
        },
        _ = connection.closed() => "disconnected",
    };
    let _ = tokio::time::timeout(Duration::from_millis(300), connection.close()).await;
    phase
}

async fn run_control(
    publication: &mut Publication,
    commands: track::Ordered,
    id: &str,
    instance: &str,
    state: &Shared,
) -> Result<()> {
    let (reply, mut replies) = mpsc::channel(64);
    let (close, mut closing) = watch::channel(false);
    state
        .peers
        .lock()
        .unwrap()
        .insert(id.into(), Peer { close, reply });
    let notify = |event| state.events.try_send(event);
    notify(Event::Opened { id: id.into() })?;
    let (sender, mut inbox) = mpsc::channel(64);
    let receive = forward_commands(commands, sender);
    let work = async {
        let mut results = publication.results.take().context("no results track")?;
        let mut screenshots = publication
            .screenshots
            .take()
            .context("no snapshot track")?;
        let mut result_index = 0;
        let mut pending_snapshot = None;
        let mut video = Video::default();
        let mut video_demand = publication.video.demand();
        let refresh_demand = video_demand.clone();
        let mut audio_demand = publication.audio.as_ref().map(track::Producer::demand);
        let mut frames = state.video.subscribe();
        let mut audio_frames = state.audio.subscribe();
        let mut allow_video = false;
        let mut waiting_for_key = false;
        let mut tick = tokio::time::interval(Duration::from_millis(100));
        loop {
            tokio::select! {
                command = inbox.recv() => {
                    let command = command.context("command reader stopped")?;
                    ensure!(command.control_session_id == id && command.instance_id == instance, CloseReason::InvalidCommand);
                    match command.message {
                        Command::Action { request_id, path, body } => {
                            ensure!(
                                path == TAP
                                    && body["requestId"].as_str() == Some(&request_id)
                                    && body["instanceId"].as_str() == Some(instance),
                                CloseReason::InvalidCommand
                            );
                            let message = serde_json::json!({ "path": path, "body": body }).to_string();
                            notify(Event::Command { id: id.into(), message })?;
                        }
                        Command::Snapshot => {
                            if pending_snapshot.is_none() {
                                pending_snapshot = Some(command.seq);
                                notify(Event::Snapshot { id: id.into(), seq: command.seq })?;
                            }
                        }
                        Command::VideoConsumed { timestamp_us } => {
                            if let Ok(pts) = timestamp_us.parse() {
                                let _ = video.acknowledge(pts);
                            }
                        }
                        Command::Ping => (),
                        _ => bail!(CloseReason::InvalidCommand),
                    }
                }
                reply = replies.recv() => match reply.context("control worker stopped")? {
                    Reply::Result(bytes) => {
                        results.write_frame(frame::Frame::new(Timestamp::unscaled(result_index), bytes))?;
                        if result_index == 0 {
                            notify(Event::HubStatus { phase: "online" })?;
                        }
                        result_index += 1;
                    }
                    Reply::Snapshot { seq, metadata, jpeg } => {
                        if pending_snapshot == Some(seq) {
                            pending_snapshot = None;
                            if !jpeg.is_empty() {
                                screenshots.write_frame(frame::Frame::new(Timestamp::unscaled(seq), jpeg))?;
                            }
                            results.write_frame(frame::Frame::new(Timestamp::unscaled(result_index), metadata))?;
                            result_index += 1;
                        }
                    }
                    Reply::AllowVideo => {
                        allow_video = video_demand.wanted();
                        frames = state.video.subscribe();
                        if allow_video { key_frame(state); }
                    }
                },
                wanted = video_demand.wanted_changed() => {
                    let active = wanted?;
                    allow_video = false;
                    if !active {
                        video.discard(&publication.video)?;
                        video = Video::default();
                        waiting_for_key = false;
                    }
                    notify(Event::Video { id: id.into(), active })?;
                }
                refresh = refresh_demand.refresh(), if allow_video && !waiting_for_key => {
                    refresh?;
                    waiting_for_key = true;
                    key_frame(state);
                }
                unit = frames.recv(), if allow_video => match unit {
                    Ok(unit) => {
                        let refreshing = waiting_for_key && !unit.key_frame();
                        waiting_for_key = video.on_frame(publication, unit)? || refreshing;
                        if waiting_for_key { key_frame(state); }
                    }
                    Err(broadcast::error::RecvError::Lagged(_)) => {
                        video.discard(&publication.video)?;
                        waiting_for_key = true;
                        key_frame(state);
                    }
                    Err(error) => return Err(error.into()),
                },
                wanted = async { audio_demand.as_mut().unwrap().wanted_changed().await },
                    if audio_demand.is_some() => {
                    let active = wanted?;
                    if active { audio_frames = state.audio.subscribe(); }
                    notify(Event::Audio { id: id.into(), active })?;
                }
                packet = audio_frames.recv(), if audio_demand.as_ref().is_some_and(|d| d.wanted()) => {
                    if let Ok(packet) = packet {
                        let _ = publication.audio.as_mut().unwrap().write_frame(packet);
                    }
                }
                _ = tick.tick(), if allow_video => {
                    if video.stalled() {
                        video.discard(&publication.video)?;
                        video = Video::default();
                        waiting_for_key = true;
                        key_frame(state);
                    }
                }
            }
        }
    };
    tokio::select! {
        result = work => result,
        result = receive => result,
        _ = closing.changed() => Ok(()),
    }
}
