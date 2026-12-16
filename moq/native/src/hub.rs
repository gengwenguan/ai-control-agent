use std::path::PathBuf;

use moq_net::setup;
use moq_tokio::client;
use url::Url;

use super::*;

pub const MAX_JPEG: usize = 2 * 1024 * 1024;
pub const SNAPSHOT_AGE: Duration = Duration::from_secs(6);
const SCREENSHOTS: &str = "screenshots";
const ACTIONS: [&str; 4] = ["tap", "swipe", "global", "drag"];

fn supported_action(path: &str) -> bool {
    path.strip_prefix("/api/v1/actions/")
        .is_some_and(|name| ACTIONS.contains(&name))
}

#[cfg(test)]
#[path = "hub_tests.rs"]
mod tests;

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

fn room_publication(room: &str, id: &str, audio: bool) -> Result<Publication> {
    Publication::with_repair(
        &format!("remote/{room}/device"),
        Some(ControlCatalog {
            control_session_id: id.into(),
            commands_namespace: format!("remote/{room}/control/{id}"),
            commands_track: COMMANDS.into(),
            results_track: RESULTS.into(),
            video_feedback_track: String::new(),
            drag_move_track: Some(DRAG_MOVES.into()),
            drag_move_action_anchor: true,
            media_switch: false,
            snapshot_track: Some(SCREENSHOTS.into()),
            actions: Some(ACTIONS.iter().copied().chain(["evaluationRepair","adaptiveVideoBitrate"]).map(String::from).collect()),
            video_clock: Some(true),
        }),
        audio,
        true,
    )
}

async fn connect(
    config: &HubConfig,
    id: &str,
    instance: &str,
    audio: bool,
    state: &Shared,
) -> &'static str {
    let commands_namespace = format!("remote/{}/control/{id}", config.room);
    let Ok(mut publication) = room_publication(&config.room, id, audio) else {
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
        let (route, commands) = subscribe_commands(&incoming, &commands_namespace).await?;
        let mut moves = route.datagrams(DRAG_MOVES).ok();
        if let Some(moves) = &mut moves {
            moves.set_priority(32);
        }
        run_control(&mut publication, commands, moves, id, instance, state).await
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
    mut moves: Option<datagram::Consumer>,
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
        let mut reliable_video = Video::default();
        let mut datagram_video = VideoDatagrams::new(publication.datagram_video.clone());
        let datagram_audio = publication.datagram_audio.clone();
        let mut video_datagrams_wanted = false;
        let mut audio_datagrams_wanted = false;
        let mut video_requested = false;
        let mut audio_requested = false;
        let mut video_stream_demand = publication.video.demand();
        let refresh_demand = video_stream_demand.clone();
        let mut audio_stream_demand = publication.audio.as_ref().map(track::Producer::demand);
        let mut video_frames = state.video.subscribe();
        let mut audio_frames = state.audio.subscribe();
        // Android acknowledges a capture request separately from track demand.
        let mut video_ready = false;
        let mut pending_video_rate = None;
        let mut waiting_for_stream_key = false;
        let mut action_seq = 0;
        let mut move_seq = 0;
        let mut tick = tokio::time::interval(Duration::from_millis(100));
        loop {
            tokio::select! {
                command = inbox.recv() => {
                    let command = command.context("command reader stopped")?;
                    ensure!(command.control_session_id == id && command.instance_id == instance, CloseReason::InvalidCommand);
                    match command.message {
                        Command::Action { request_id, path, body } => {
                            if path == "/internal/evaluation/video-repair" {
                                ensure!(body["requestId"].as_str()==Some(&request_id)
                                    && body["instanceId"].as_str()==Some(instance), CloseReason::InvalidCommand);
                                if let Some(enabled)=body.get("enabled"){
                                    publication.datagram_video.allow_repair(enabled.as_bool().context("invalid evaluation repair setting")?);
                                }
                                let ack=serde_json::to_vec(&serde_json::json!({"type":"result","instanceId":instance,
                                    "requestId":request_id,"httpStatus":200,"body":{"enabled":body["enabled"],
                                        "repairs":publication.datagram_video.repairs()}}))?;
                                results.write_frame(frame::Frame::new(Timestamp::unscaled(result_index),ack))?;
                                result_index+=1;
                                continue;
                            }
                            ensure!(
                                supported_action(&path)
                                    && body["requestId"].as_str() == Some(&request_id)
                                    && body["instanceId"].as_str() == Some(instance),
                                CloseReason::InvalidCommand
                            );
                            action_seq = command.seq;
                            let message = serde_json::json!({ "path": path, "body": body }).to_string();
                            notify(Event::Command { id: id.into(), message })?;
                        }
                        Command::Snapshot => {
                            if pending_snapshot.is_none() {
                                pending_snapshot = Some(command.seq);
                                notify(Event::Snapshot { id: id.into(), seq: command.seq })?;
                            }
                        }
                        Command::Clock { id: probe_id } => {
                            // No action queue or transport shutdown if a timing
                            // sample cannot be delivered to the Android worker.
                            if probe_id == command.seq.to_string() {
                                let _ = notify(Event::ClockProbe { id: id.into(), seq: command.seq });
                            }
                        }
                        Command::VideoConsumed { timestamp_us } => {
                            if let Ok(pts) = timestamp_us.parse() {
                                let _ = reliable_video.acknowledge(pts);
                            }
                        }
                        Command::Ping => (),
                        Command::SetVideoBitrate { bps } => {
                            if matches!(bps, 180_000 | 260_000 | 420_000 | 700_000) {
                                pending_video_rate = Some(bps);
                            }
                        }
                        Command::RequestVideoKey => {
                            if video_ready && video_datagrams_wanted {
                                key_frame(state);
                            }
                        }
                        _ => bail!(CloseReason::InvalidCommand),
                    }
                }
                packet = async { moves.as_mut().unwrap().recv().await }, if moves.is_some() => {
                    match packet {
                        Ok(Some(packet)) => {
                            let seq = packet.timestamp.value();
                            if seq > move_seq && packet.payload.len() <= MAX_MOVE_DATAGRAM
                                && let Ok(movement) = serde_json::from_slice::<DragMove>(&packet.payload)
                                && action_seq != 0 && movement.after_command_seq == action_seq
                            {
                                move_seq = seq;
                                if state.events.len() < EVENT_CAPACITY / 2 {
                                    let message = serde_json::json!({
                                        "path": "/api/v1/actions/drag", "body": movement.body
                                    }).to_string();
                                    let _ = notify(Event::DragMove { id: id.into(), message });
                                }
                            }
                        }
                        Ok(None) | Err(_) => moves = None,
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
                        video_ready = video_requested;
                        video_frames = state.video.subscribe();
                        if video_ready {
                            key_frame(state);
                        }
                    }
                },
                wanted = video_stream_demand.wanted_changed() => {
                    let active = wanted?;
                    if !active {
                        reliable_video.discard(&publication.video)?;
                        reliable_video = Video::default();
                        waiting_for_stream_key = false;
                    }
                    if active && video_ready {
                        key_frame(state);
                    }
                }
                priority = async { publication.video_datagrams.as_mut().unwrap().priority_changed().await },
                    if publication.video_datagrams.is_some() => {
                    video_datagrams_wanted = priority.is_some();
                    datagram_video.clear();
                    if video_datagrams_wanted && video_ready {
                        key_frame(state);
                    }
                }
                priority = async { publication.audio_datagrams.as_mut().unwrap().priority_changed().await },
                    if publication.audio_datagrams.is_some() => {
                    audio_datagrams_wanted = priority.is_some();
                    if !audio_datagrams_wanted {
                        datagram_audio.clear();
                    }
                }
                refresh = refresh_demand.refresh(),
                    if video_ready && video_stream_demand.wanted() && !waiting_for_stream_key => {
                    refresh?;
                    waiting_for_stream_key = true;
                    key_frame(state);
                }
                unit = video_frames.recv(), if video_ready => match unit {
                    Ok(unit) => {
                        if video_datagrams_wanted && !datagram_video.start(publication, unit.clone())? {
                            key_frame(state);
                        }
                        if video_stream_demand.wanted() {
                            let refreshing = waiting_for_stream_key && !unit.key_frame();
                            waiting_for_stream_key = reliable_video.on_frame(publication, unit)? || refreshing;
                            if waiting_for_stream_key {
                                key_frame(state);
                            }
                        }
                    }
                    Err(broadcast::error::RecvError::Lagged(_)) => {
                        reliable_video.discard(&publication.video)?;
                        datagram_video.clear();
                        waiting_for_stream_key = true;
                        key_frame(state);
                    }
                    Err(error) => return Err(error.into()),
                },
                wanted = async { audio_stream_demand.as_mut().unwrap().wanted_changed().await },
                    if audio_stream_demand.is_some() => {
                    wanted?;
                }
                packet = audio_frames.recv(), if audio_requested => {
                    if let Ok(packet) = packet {
                        if audio_datagrams_wanted {
                            datagram_audio.audio(packet.clone())?;
                        }
                        if audio_stream_demand.as_ref().is_some_and(|d| d.wanted()) {
                            let _ = publication.audio.as_mut().unwrap().write_frame(packet.frame);
                        }
                    }
                }
                _ = tick.tick(), if video_ready => {
                    if video_datagrams_wanted && datagram_video.source.needs_key() {
                        key_frame(state);
                    }
                    if video_stream_demand.wanted() && reliable_video.stalled() {
                        reliable_video.discard(&publication.video)?;
                        reliable_video = Video::default();
                        waiting_for_stream_key = true;
                        key_frame(state);
                    }
                }
            }
            // Rate hints are optional. Coalesce them while Android's event queue
            // is busy; a rate adjustment must never close the control session.
            if let Some(requested) = pending_video_rate {
                let exclusive = video_ready && video_datagrams_wanted && !video_stream_demand.wanted();
                let bps = if exclusive { requested } else { 700_000 };
                if notify(Event::HubVideoRate { id: id.into(), bps }).is_ok() {
                    pending_video_rate = None;
                }
            }
            // Stop capture only when neither transport still needs it.
            let wanted = video_stream_demand.wanted() || video_datagrams_wanted;
            if wanted != video_requested {
                video_requested = wanted;
                video_ready = false;
                datagram_video.clear();
                notify(Event::Video {
                    id: id.into(),
                    active: wanted,
                })?;
            }
            let wanted = audio_stream_demand.as_ref().is_some_and(|d| d.wanted()) || audio_datagrams_wanted;
            if wanted != audio_requested {
                audio_requested = wanted;
                audio_frames = state.audio.subscribe();
                if !wanted {
                    datagram_audio.clear();
                }
                notify(Event::Audio {
                    id: id.into(),
                    active: wanted,
                })?;
            }
        }
    };
    tokio::select! {
        result = work => result,
        result = receive => result,
        _ = closing.changed() => Ok(()),
    }
}
