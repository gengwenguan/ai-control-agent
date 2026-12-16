use std::collections::HashMap;
use std::net::SocketAddr;
use std::sync::{
    Arc, Mutex,
    atomic::{AtomicBool, Ordering},
};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use anyhow::{Context, Result, bail, ensure};
use bytes::Bytes;
use moq_net::{
    Prefix, Prefixes, SessionError, Timestamp, broadcast as moq_broadcast, datagram, frame, group,
    session, track,
};
use moq_tokio::server;
use serde::{Deserialize, Serialize};
use tokio::sync::{Semaphore, broadcast, mpsc, watch};
use tokio::task::JoinSet;

use crate::media_datagrams::AudioPacket;
use crate::video::{AccessUnit, MAX_PACKET, Video, VideoDatagrams, VideoProgress};
use crate::{ControlCatalog, Identity, Publication, endpoint_matches, listen};

#[path = "hub.rs"]
mod hub;
pub use hub::{HubConfig, MAX_JPEG, SNAPSHOT_AGE};

pub const COMMANDS: &str = "commands";
pub const RESULTS: &str = "results";
const VIDEO_FEEDBACK: &str = "video-feedback";
const DRAG_MOVES: &str = "drag-moves";
const MAX_MOVE_DATAGRAM: usize = 1000;
const EVENT_CAPACITY: usize = 96;
const MAX_PEERS: usize = 8;
const MAX_TICKETS: usize = 24;
const MAX_MESSAGE: usize = 16 * 1024;
const MAX_WAIT: Duration = Duration::from_secs(10);
const MAX_COMMAND_ENDS: usize = 128;

#[derive(Debug, Serialize)]
#[serde(tag = "type", rename_all = "camelCase")]
pub enum Event {
    Opened {
        id: String,
    },
    Command {
        id: String,
        message: String,
    },
    DragMove {
        id: String,
        message: String,
    },
    Snapshot {
        id: String,
        seq: u64,
    },
    ClockProbe {
        id: String,
        seq: u64,
    },
    HubStatus {
        phase: &'static str,
    },
    Video {
        id: String,
        active: bool,
    },
    Audio {
        id: String,
        active: bool,
    },
    KeyFrame,
    HubVideoRate { id: String, bps: u32 },
    Closed {
        id: String,
        reason: CloseReason,
        detail: String,
        video: Option<VideoProgress>,
    },
}

#[derive(Debug, Clone, Copy, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum CloseReason {
    LocalClose,
    TransportClosed,
    VideoConsumptionTimeout,
    CommandTimeout,
    CommandGap,
    InvalidCommand,
    WorkerError,
    SessionSetupFailed,
}

impl std::fmt::Display for CloseReason {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{self:?}")
    }
}
impl std::error::Error for CloseReason {}

impl CloseReason {
    fn code(self) -> SessionError {
        match self {
            Self::LocalClose | Self::TransportClosed => SessionError::Cancel,
            Self::VideoConsumptionTimeout => SessionError::App(0),
            Self::CommandGap => SessionError::App(1),
            Self::CommandTimeout => SessionError::Timeout,
            Self::InvalidCommand => SessionError::ProtocolViolation,
            Self::WorkerError | Self::SessionSetupFailed => SessionError::Internal,
        }
    }
}

struct Ticket {
    id: String,
    expires: Instant,
    audio: bool,
}

enum Reply {
    Result(Bytes),
    Snapshot {
        seq: u64,
        metadata: Bytes,
        jpeg: Bytes,
    },
    AllowVideo,
}

#[derive(Clone)]
struct Peer {
    close: watch::Sender<bool>,
    reply: mpsc::Sender<Reply>,
}

struct Shared {
    events: flume::Sender<Event>,
    video: broadcast::Sender<AccessUnit>,
    audio: broadcast::Sender<AudioPacket>,
    peers: Mutex<HashMap<String, Peer>>,
    tickets: Mutex<HashMap<String, Ticket>>,
    alive: AtomicBool,
    key_frame: Mutex<Option<Instant>>,
}

pub struct Bridge {
    state: Arc<Shared>,
    pub identity: Option<Arc<Identity>>,
    pub local_addr: Option<SocketAddr>,
    pub events: flume::Receiver<Event>,
    stop: watch::Sender<bool>,
    worker: Mutex<Option<JoinHandle<()>>>,
}

impl Shared {
    fn new() -> (Arc<Self>, flume::Receiver<Event>) {
        let (tx, events) = flume::bounded(EVENT_CAPACITY);
        let (video, _) = broadcast::channel(3);
        let (audio, _) = broadcast::channel(3);
        let state = Arc::new(Self {
            events: tx,
            video,
            audio,
            peers: Mutex::default(),
            tickets: Mutex::default(),
            alive: AtomicBool::new(false),
            key_frame: Mutex::default(),
        });
        (state, events)
    }
}

impl Bridge {
    pub fn start(bind: SocketAddr, identity: Arc<Identity>, instance_id: String) -> Result<Self> {
        let (state, events) = Shared::new();
        let (stop, mut stopped) = watch::channel(false);
        let (ready, startup) = std::sync::mpsc::sync_channel(1);
        let shared = state.clone();
        let tls = identity.clone();
        let worker = thread::Builder::new().name("moq-udp".into()).spawn(move || {
            #[cfg(target_os = "android")]
            let _handshake_logs = crate::handshake_log::attach();
            let result = (|| -> Result<()> {
                let runtime = tokio::runtime::Builder::new_current_thread().enable_all().build()?;
                runtime.block_on(async {
                    let listener = listen(bind, tls.clone()).await?;
                    let addr = listener.local_addr().context("UDP listener has no address")?;
                    #[cfg(target_os = "android")]
                    crate::handshake_log::record(c"udp_listener_ready");
                    shared.alive.store(true, Ordering::Release);
                    ready.send(Ok(addr))?;
                    tokio::select! {
                        _ = stopped.changed() => Ok(()),
                        result = serve(listener, &tls.host, addr.port(), instance_id, shared.clone()) => result,
                    }
                })
            })();
            shared.alive.store(false, Ordering::Release);
            if let Err(error) = result {
                let _ = ready.try_send(Err(error));
            }
        })?;
        let local_addr = startup.recv_timeout(Duration::from_secs(3))??;
        Ok(Self {
            state,
            identity: Some(identity),
            local_addr: Some(local_addr),
            events,
            stop,
            worker: Mutex::new(Some(worker)),
        })
    }

    pub fn alive(&self) -> bool {
        self.state.alive.load(Ordering::Acquire)
    }

    pub fn issue(&self, secret: String, id: String, audio: bool) -> bool {
        if self.identity.is_none() || !self.alive() {
            return false;
        }
        let now = Instant::now();
        let mut tickets = self.state.tickets.lock().unwrap();
        tickets.retain(|_, ticket| ticket.expires > now);
        if tickets.len() >= MAX_TICKETS {
            return false;
        }
        tickets.insert(
            secret,
            Ticket {
                id,
                expires: now + MAX_WAIT,
                audio,
            },
        );
        true
    }

    pub fn publish(&self, packet: Bytes) -> bool {
        if packet.len() > MAX_PACKET {
            return false;
        }
        AccessUnit::parse(packet).is_ok_and(|unit| self.state.video.send(unit).is_ok())
    }

    pub fn publish_audio(&self, timestamp_us: u64, packet: Bytes) {
        if !packet.is_empty()
            && packet.len() <= MAX_MESSAGE
            && let Ok(timestamp) = Timestamp::from_micros(timestamp_us)
        {
            let _ = self.state.audio.send(AudioPacket {
                frame: frame::Frame::new(timestamp, packet),
                captured: Instant::now(),
            });
        }
    }

    pub fn allow_video(&self, id: &str) -> bool {
        self.reply(id, Reply::AllowVideo)
    }

    pub fn result(&self, id: &str, message: Bytes) -> bool {
        if message.len() > MAX_MESSAGE {
            return false;
        }
        self.reply(id, Reply::Result(message))
    }

    pub fn snapshot(&self, id: &str, seq: u64, metadata: Bytes, jpeg: Bytes) -> bool {
        if self.identity.is_some() || metadata.len() > MAX_MESSAGE || jpeg.len() > MAX_JPEG {
            return false;
        }
        self.reply(
            id,
            Reply::Snapshot {
                seq,
                metadata,
                jpeg,
            },
        )
    }

    fn reply(&self, id: &str, reply: Reply) -> bool {
        self.state
            .peers
            .lock()
            .unwrap()
            .get(id)
            .is_some_and(|peer| peer.reply.try_send(reply).is_ok())
    }

    pub fn close_peer(&self, id: &str) {
        if let Some(peer) = self.state.peers.lock().unwrap().get(id) {
            peer.close.send_replace(true);
        }
    }

    pub fn stop(&self) {
        self.stop.send_replace(true);
        if let Some(worker) = self.worker.lock().unwrap().take() {
            let _ = worker.join();
        }
    }
}

impl Drop for Bridge {
    fn drop(&mut self) {
        self.stop();
    }
}

async fn serve(
    mut listener: server::Listener,
    host: &str,
    port: u16,
    instance_id: String,
    state: Arc<Shared>,
) -> Result<()> {
    let slots = Arc::new(Semaphore::new(MAX_PEERS));
    loop {
        let request = listener.accept().await?;
        if !endpoint_matches(&request, host, port) {
            #[cfg(target_os = "android")]
            crate::handshake_log::record(c"moq_endpoint_rejected");
            request.reject(SessionError::Unauthorized);
            continue;
        }
        let Ok(slot) = slots.clone().try_acquire_owned() else {
            #[cfg(target_os = "android")]
            crate::handshake_log::record(c"moq_peer_limit");
            request.reject(SessionError::TooManyRequests);
            continue;
        };
        let ticket = request
            .token()
            .filter(|token| token.kind == 0)
            .and_then(|token| std::str::from_utf8(&token.value).ok())
            .and_then(|token| state.tickets.lock().unwrap().remove(token))
            .filter(|ticket| ticket.expires > Instant::now());
        let Some(Ticket { id, audio, .. }) = ticket else {
            #[cfg(target_os = "android")]
            crate::handshake_log::record(c"moq_ticket_rejected");
            request.reject(SessionError::Unauthorized);
            continue;
        };
        #[cfg(target_os = "android")]
        crate::handshake_log::record(c"moq_setup_admitted");
        let instance = instance_id.clone();
        let shared = state.clone();
        tokio::spawn(async move {
            let _slot = slot;
            let (reason, detail, video) = match peer(request, &id, &instance, &shared, audio).await
            {
                Ok((reason, detail, video)) => (reason, detail, Some(video)),
                Err(error) => (CloseReason::SessionSetupFailed, format!("{error:#}"), None),
            };
            shared.peers.lock().unwrap().remove(&id);
            let _ = shared
                .events
                .send_async(Event::Closed {
                    id,
                    reason,
                    detail,
                    video,
                })
                .await;
        });
    }
}

async fn peer(
    request: server::Request,
    id: &str,
    instance: &str,
    state: &Shared,
    audio: bool,
) -> Result<(CloseReason, String, VideoProgress)> {
    let namespace = format!("ai-control/{instance}/screen");
    let commands_namespace = format!("ai-control/{instance}/control/{id}");
    let repair = request
        .query()
        .is_some_and(|query| query.split('&').any(|item| item == "videoRepair=1"));
    let mut publication = Publication::with_repair(
        &namespace,
        Some(ControlCatalog {
            control_session_id: id.into(),
            commands_namespace: commands_namespace.clone(),
            commands_track: COMMANDS.into(),
            results_track: RESULTS.into(),
            video_feedback_track: VIDEO_FEEDBACK.into(),
            drag_move_track: Some(DRAG_MOVES.into()),
            drag_move_action_anchor: true,
            media_switch: true,
            snapshot_track: None,
            actions: None,
            video_clock: None,
        }),
        audio,
        repair,
    )?;
    let mut results = publication.results.take().context("no results track")?;
    let incoming = moq_tokio::origin::spawn();
    let allowed = Prefixes::from(Prefix::try_from(commands_namespace.as_str())?);
    let scope = incoming.scope("", &allowed)?;
    let mut limits = session::Limits::default();
    limits.announces = 1;
    limits.live_edges = Some(64 * 1024);
    let session = request
        .with_publisher(&publication.origin)
        .with_subscriber(scope)
        .with_limits(limits)
        .ok()
        .await?;
    ensure!(
        session.version().to_string() == crate::VERSION,
        "unexpected MoQ version"
    );
    let (reply, mut replies) = mpsc::channel(64);
    let (close, mut closing) = watch::channel(false);
    state
        .peers
        .lock()
        .unwrap()
        .insert(id.into(), Peer { close, reply });
    let notify = |event| state.events.try_send(event);
    let (send_command, mut commands) = mpsc::channel(64);
    let receiver = receive_commands(&incoming, &commands_namespace, send_command);
    let open_feedback = open_datagrams(&incoming, &commands_namespace, VIDEO_FEEDBACK);
    let open_moves = open_datagrams(&incoming, &commands_namespace, DRAG_MOVES);
    // Keep producers alive until the session driver has sent its chosen close.
    // Dropping an unfinished video group first can race that close with a
    // generic protocol/track error and hide the actual timeout reason.
    let mut video = Video::default();
    let mut datagram_video = VideoDatagrams::new(publication.datagram_video.clone());
    let datagram_audio = publication.datagram_audio.clone();
    let mut result_index = 0;

    let (reason, detail) = {
        let work = async {
            notify(Event::Opened { id: id.into() })?;
            let mut demand = publication.video.demand();
            let refresh_demand = demand.clone();
            let mut frames = state.video.subscribe();
            let mut audio_demand = publication.audio.as_ref().map(track::Producer::demand);
            let mut video_stream_wanted = false;
            let mut video_datagrams_wanted = false;
            let mut audio_stream_wanted = false;
            let mut audio_datagrams_wanted = false;
            let mut audio_frames: Option<broadcast::Receiver<AudioPacket>> = None;
            let mut audio_last = None;
            let mut requested = false;
            let mut allowed = false;
            let mut waiting_for_key = false;
            let mut media = None;
            let mut switch = None;
            let mut command_seq = 0;
            let mut action_seq = 0;
            let mut command_at = Instant::now();
            let mut opening_feedback = true;
            let mut feedback: Option<(moq_broadcast::Consumer, datagram::Consumer)> = None;
            let mut opening_moves = true;
            let mut moves: Option<(moq_broadcast::Consumer, datagram::Consumer)> = None;
            let mut move_seq = 0;
            tokio::pin!(open_feedback, open_moves);
            let mut tick = tokio::time::interval(Duration::from_millis(100));
            loop {
                let stream_active = MediaTransport::Stream.active(
                    media,
                    video_stream_wanted,
                    video_datagrams_wanted,
                );
                let datagram_active = MediaTransport::Datagram.active(
                    media,
                    video_stream_wanted,
                    video_datagrams_wanted,
                );
                tokio::select! {
                    track = &mut open_feedback, if opening_feedback && video_stream_wanted => {
                        opening_feedback = false;
                        feedback = track;
                    },
                    packet = async { feedback.as_mut().unwrap().1.recv().await }, if feedback.is_some() => {
                        match packet {
                            Ok(Some(packet)) => {
                                // Object 0's Group ID is the consumed PTS in microseconds.
                                // Ignore malformed or future feedback; only valid progress
                                // can release the window. Duplicate/old PTS are no-ops.
                                if stream_active && packet.payload.is_empty() {
                                    let _ = video.acknowledge(packet.timestamp.value());
                                }
                            }
                            // Older clients can still acknowledge over commands.
                            Ok(None) | Err(_) => feedback = None,
                        }
                    },
                    track = &mut open_moves, if opening_moves => {
                        opening_moves = false;
                        moves = track;
                    },
                    packet = async { moves.as_mut().unwrap().1.recv().await }, if moves.is_some() => {
                        match packet {
                            Ok(Some(packet)) => {
                                let seq = packet.timestamp.value();
                                if seq > move_seq && packet.payload.len() <= MAX_MOVE_DATAGRAM
                                    && let Ok(movement) = serde_json::from_slice::<DragMove>(&packet.payload)
                                    // New clients anchor to the last action. Older ones may
                                    // also reference a later heartbeat or clock already received.
                                    && action_seq != 0
                                    && (action_seq..=command_seq).contains(&movement.after_command_seq)
                                {
                                    move_seq = seq;
                                    // Reserve space for reliable commands and lifecycle events.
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
                    },
                    message = commands.recv() => {
                        let command = message.context("commands closed")?;
                        if command.control_session_id != id || command.instance_id != instance {
                            bail!(CloseReason::InvalidCommand);
                        }
                        command_seq = command.seq;
                        command_at = Instant::now();
                        match command.message {
                            Command::VideoConsumed { timestamp_us } => {
                                if stream_active {
                                    video.acknowledge(timestamp_us.parse().context(CloseReason::InvalidCommand)?)
                                        .context(CloseReason::InvalidCommand)?;
                                }
                            }
                            Command::RequestVideoKey => {
                                if allowed && datagram_active {
                                    key_frame(state);
                                }
                            }
                            Command::SetMediaTransport { transport, request_id } => {
                                switch = Some((transport, request_id));
                                if allowed { key_frame(state); }
                            }
                            Command::Action { request_id, path, body } => {
                                if body.get("requestId").and_then(|value| value.as_str()) != Some(&request_id)
                                    || body.get("instanceId").and_then(|value| value.as_str()) != Some(instance) {
                                    bail!(CloseReason::InvalidCommand);
                                }
                                action_seq = command.seq;
                                let message = serde_json::json!({ "path": path, "body": body }).to_string();
                                notify(Event::Command { id: id.into(), message })?;
                            }
                            Command::Clock { id: clock } => {
                                notify(Event::Command { id: id.into(), message: format!("clock:{clock}") })?;
                            }
                            Command::Ping => (),
                            Command::Snapshot | Command::SetVideoBitrate { .. } => bail!(CloseReason::InvalidCommand),
                        }
                    },
                    reply = replies.recv() => match reply.context("control worker closed")? {
                        Reply::Result(bytes) => {
                            results.write_frame(frame::Frame::new(Timestamp::unscaled(result_index), bytes))?;
                            result_index += 1;
                        }
                        Reply::AllowVideo => {
                            allowed = requested;
                            frames = state.video.subscribe();
                            if allowed { key_frame(state); }
                        }
                        Reply::Snapshot { .. } => bail!(CloseReason::WorkerError),
                    },
                    wanted = demand.wanted_changed() => {
                        video_stream_wanted = wanted?;
                        if !video_stream_wanted {
                            video.discard(&publication.video)?;
                            waiting_for_key = false;
                        } else if allowed {
                            waiting_for_key = true;
                            key_frame(state);
                        }
                    },
                    priority = async { publication.video_datagrams.as_mut().unwrap().priority_changed().await }, if publication.video_datagrams.is_some() => {
                        let wanted = priority.is_some();
                        if wanted != video_datagrams_wanted {
                            video_datagrams_wanted = wanted;
                            datagram_video.clear();
                            if wanted && allowed { key_frame(state); }
                        }
                    },
                    wanted = async { audio_demand.as_mut().unwrap().wanted_changed().await }, if audio_demand.is_some() => {
                        audio_stream_wanted = match wanted {
                            Ok(value) => value,
                            Err(_) => {
                                audio_demand = None;
                                false
                            }
                        };
                    },
                    priority = async { publication.audio_datagrams.as_mut().unwrap().priority_changed().await }, if publication.audio_datagrams.is_some() => {
                        audio_datagrams_wanted = priority.is_some();
                        if !audio_datagrams_wanted { datagram_audio.clear(); }
                    },
                    packet = async { audio_frames.as_mut().unwrap().recv().await }, if audio_frames.is_some() => {
                        if let Ok(packet) = packet {
                            let pts = packet.frame.timestamp.value();
                            if audio_last.is_none_or(|last| pts > last) {
                                audio_last = Some(pts);
                                if MediaTransport::Datagram.active(media, audio_stream_wanted, audio_datagrams_wanted)
                                {
                                    datagram_audio.audio(packet.clone())?;
                                }
                                if MediaTransport::Stream.active(media, audio_stream_wanted, audio_datagrams_wanted)
                                    && let Some(track) = publication.audio.as_mut() {
                                    let _ = track.write_frame(packet.frame);
                                }
                            }
                        }
                    },
                    refresh = refresh_demand.refresh(), if allowed && stream_active && !waiting_for_key => {
                        refresh?;
                        // Keep delivering the current GOP until its replacement IDR
                        // arrives; a refresh must not create its own media gap.
                        waiting_for_key = true;
                        key_frame(state);
                    },
                    unit = frames.recv(), if allowed => match unit {
                        Ok(frame) => {
                            if frame.key_frame() && let Some((target, request_id)) = switch
                                && target.active(Some(target), video_stream_wanted, video_datagrams_wanted) {
                                if media != Some(target) {
                                    video.discard(&publication.video)?;
                                    video = Video::default();
                                    datagram_video.clear();
                                    datagram_audio.clear();
                                    waiting_for_key = false;
                                }
                                media = Some(target);
                                switch = None;
                                if let Some(request_id) = request_id {
                                    let result = serde_json::to_vec(&serde_json::json!({
                                        "type": "mediaTransport", "requestId": request_id,
                                        "timestampUs": frame.timestamp_us().to_string(),
                                    }))?;
                                    results.write_frame(frame::Frame::new(Timestamp::unscaled(result_index), result))?;
                                    result_index += 1;
                                }
                            }
                            if MediaTransport::Datagram.active(media, video_stream_wanted, video_datagrams_wanted) &&
                                !datagram_video.start(&mut publication, frame.clone())? {
                                key_frame(state);
                            }
                            if MediaTransport::Stream.active(media, video_stream_wanted, video_datagrams_wanted) {
                                let refreshing = waiting_for_key && !frame.key_frame();
                                waiting_for_key = video.on_frame(&mut publication, frame)? || refreshing;
                                if waiting_for_key { key_frame(state); }
                            }
                        }
                        Err(broadcast::error::RecvError::Lagged(_)) => {
                            video.discard(&publication.video)?;
                            datagram_video.clear();
                            waiting_for_key = true;
                            key_frame(state);
                        }
                        Err(error) => return Err::<(), anyhow::Error>(error.into()),
                    },
                    _ = tick.tick() => {
                        if allowed && datagram_active && datagram_video.source.needs_key() {
                            // Callback sets only a flag. Encoder/JNI work stays outside
                            // QUIC's connection lock; retry through the shared rate limit.
                            key_frame(state);
                        }
                        if allowed && let Some((target, _)) = switch
                            && target.active(Some(target), video_stream_wanted, video_datagrams_wanted) {
                            // A request made just after a preceding IDR can be
                            // coalesced by the encoder's shared rate limit.
                            key_frame(state);
                        }
                        if stream_active && video.stalled() {
                            return Err(anyhow::Error::new(CloseReason::VideoConsumptionTimeout).context(format!(
                                "controlSeq={command_seq}, controlAgeMs={}",
                                command_at.elapsed().as_millis(),
                            )));
                        }
                    }
                }
                let video_wanted = video_stream_wanted || video_datagrams_wanted;
                if video_wanted != requested {
                    requested = video_wanted;
                    allowed = false;
                    datagram_video.clear();
                    notify(Event::Video {
                        id: id.into(),
                        active: requested,
                    })?;
                }
                let audio_wanted = audio_stream_wanted || audio_datagrams_wanted;
                if audio_wanted != audio_frames.is_some() {
                    audio_frames = audio_wanted.then(|| state.audio.subscribe());
                    state
                        .events
                        .send_async(Event::Audio {
                            id: id.into(),
                            active: audio_wanted,
                        })
                        .await?;
                }
            }
        };
        tokio::pin!(work, receiver);
        tokio::select! {
            result = &mut work => close_failure(result, CloseReason::WorkerError),
            result = &mut receiver => close_failure(result, CloseReason::InvalidCommand),
            _ = closing.changed() => (CloseReason::LocalClose, String::new()),
            error = session.closed() => (CloseReason::TransportClosed, format!("{error:#}")),
        }
    };
    // moq-net 0.22 can replace an explicit transport abort with a secondary
    // control-stream error. Deliver the application reason on the ordered
    // results track before draining, so the viewer retains the initiating cause.
    let final_result = serde_json::json!({
        "type": "closed", "code": reason.code().to_code(), "reason": reason, "detail": detail,
    });
    let _ = results.write_frame(frame::Frame::new(
        Timestamp::unscaled(result_index),
        Bytes::from(final_result.to_string()),
    ));
    let _ = results.finish();
    let _ = video.cut();
    let _ = publication.video.finish();
    if let Some(audio) = publication.audio {
        let _ = audio.finish();
    }
    let _ = publication.catalog.finish();
    let _ = session.close().await;
    Ok((reason, detail, video.progress()))
}

async fn open_datagrams(
    incoming: &moq_net::origin::Producer,
    path: &str,
    name: &str,
) -> Option<(moq_broadcast::Consumer, datagram::Consumer)> {
    let mut route = incoming.consume().follow(path, None).ok()?;
    let broadcast = route.available().await.ok()??;
    let mut datagrams = broadcast.datagrams(name).ok()?;
    datagrams.set_priority(32);
    Some((broadcast, datagrams))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct DragMove {
    after_command_seq: u64,
    body: serde_json::Value,
}

fn close_failure(result: Result<()>, fallback: CloseReason) -> (CloseReason, String) {
    match result {
        Err(error) => (
            error
                .downcast_ref::<CloseReason>()
                .copied()
                .unwrap_or(fallback),
            format!("{error:#}"),
        ),
        Ok(()) => (fallback, "worker ended".into()),
    }
}

async fn receive_commands(
    incoming: &moq_net::origin::Producer,
    path: &str,
    sender: mpsc::Sender<Envelope>,
) -> Result<()> {
    let (broadcast, commands) = subscribe_commands(incoming, path).await?;
    // Keep the broadcast handle alive while consuming its track.
    let _broadcast = broadcast;
    forward_commands(commands, sender).await
}

async fn subscribe_commands(
    incoming: &moq_net::origin::Producer,
    path: &str,
) -> Result<(moq_broadcast::Consumer, track::Ordered)> {
    // The browser only learns the private namespace after reading Catalog. A
    // one-shot request would fail if its initial discovery snapshot is empty.
    let mut route = incoming.consume().follow(path, None)?;
    tokio::time::timeout(MAX_WAIT, async {
        let broadcast = route.available().await?.context("command route closed")?;
        let subscriber = broadcast
            .track(COMMANDS)?
            .subscribe(
                track::Subscription::default().with_ranges([
                    // Absolute group zero is canonicalized to a live join by the
                    // pinned IETF SDK. Anchor at one to include startup commands.
                    track::Range::from(track::Start::Time(1))
                        .with_order(track::Order::Ascending)
                        .with_priority(32),
                ]),
            )
            .await?;
        Ok::<_, anyhow::Error>((broadcast, subscriber.ordered()))
    })
    .await
    .map_err(|_| CloseReason::CommandTimeout)?
}

async fn forward_commands(
    mut commands: track::Ordered,
    sender: mpsc::Sender<Envelope>,
) -> Result<()> {
    let mut endings = JoinSet::new();
    for expected in 1.. {
        let (command, group) = tokio::time::timeout(MAX_WAIT, async {
            // A completed end check must not cancel a read that already took
            // its group and is still waiting for the command payload.
            let command = next_command(&mut commands, expected);
            tokio::pin!(command);
            loop {
                tokio::select! {
                    biased;
                    ended = endings.join_next(), if !endings.is_empty() => {
                        let result = ended.context("command check task closed")?;
                        result??;
                    },
                    command = &mut command => return command,
                }
            }
        })
        .await
        .map_err(|_| CloseReason::CommandTimeout)??;
        ensure!(
            endings.len() < MAX_COMMAND_ENDS,
            CloseReason::InvalidCommand
        );
        // Apply backpressure without turning a short consumer pause into a
        // protocol failure. The peer driver still owns cancellation/timeouts.
        sender
            .send(command)
            .await
            .context("command consumer closed")?;
        endings.spawn(check_command_end(group));
    }
    unreachable!()
}

fn key_frame(state: &Shared) {
    let mut last = state.key_frame.lock().unwrap();
    if last.is_none_or(|last| last.elapsed() >= Duration::from_millis(150))
        && state.events.try_send(Event::KeyFrame).is_ok()
    {
        *last = Some(Instant::now());
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Envelope {
    control_session_id: String,
    instance_id: String,
    seq: u64,
    #[serde(flatten)]
    message: Command,
}

#[derive(Clone, Copy, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
enum MediaTransport {
    Stream,
    Datagram,
}

impl MediaTransport {
    fn active(self, selected: Option<Self>, stream: bool, datagram: bool) -> bool {
        match self {
            Self::Stream => stream && selected != Some(Self::Datagram),
            Self::Datagram => datagram && selected.map_or(!stream, |selected| selected == self),
        }
    }
}

#[derive(Deserialize)]
#[serde(
    tag = "type",
    rename_all = "camelCase",
    rename_all_fields = "camelCase"
)]
enum Command {
    Action {
        request_id: String,
        path: String,
        body: serde_json::Value,
    },
    VideoConsumed {
        timestamp_us: String,
    },
    RequestVideoKey,
    SetVideoBitrate { bps: u32 },
    SetMediaTransport {
        transport: MediaTransport,
        request_id: Option<u32>,
    },
    Clock {
        id: String,
    },
    Ping,
    Snapshot,
}

async fn next_command(
    track: &mut track::Ordered,
    expected: u64,
) -> Result<(Envelope, group::Consumer)> {
    let item = track
        .next_item()
        .await
        .with_context(|| format!("read command group expected={expected}"))?;
    let mut group = match item {
        Some(track::Item::Group(group)) => group,
        Some(track::Item::Gap { range, error, .. }) => {
            return Err(anyhow::Error::new(CloseReason::CommandGap)
                .context(format!("expected={expected} gap={range:?} error={error}")));
        }
        None => {
            return Err(anyhow::Error::new(CloseReason::CommandGap)
                .context(format!("expected={expected} track closed")));
        }
        Some(_) => {
            return Err(anyhow::Error::new(CloseReason::InvalidCommand)
                .context(format!("expected={expected} unsupported track item")));
        }
    };
    if group.start != expected {
        return Err(anyhow::Error::new(CloseReason::CommandGap)
            .context(format!("expected={expected} group={}", group.start)));
    }
    let frame = group
        .read_frame()
        .await
        .context(CloseReason::InvalidCommand)?
        .context(CloseReason::InvalidCommand)?;
    ensure!(
        frame.payload.len() <= MAX_MESSAGE,
        CloseReason::InvalidCommand
    );
    let action: Envelope =
        serde_json::from_slice(&frame.payload).context(CloseReason::InvalidCommand)?;
    if action.seq != expected {
        return Err(anyhow::Error::new(CloseReason::CommandGap).context(format!(
            "expected={expected} group={} seq={}",
            group.start, action.seq
        )));
    }
    Ok((action, group))
}

async fn check_command_end(mut group: group::Consumer) -> Result<()> {
    // The complete, validated message has already been queued. A delayed FIN,
    // reset or expiry cannot undo it or block later commands. Only an extra
    // object violates the one-command-per-group contract.
    if matches!(
        tokio::time::timeout(MAX_WAIT, group.read_frame()).await,
        Ok(Ok(Some(_)))
    ) {
        bail!(CloseReason::InvalidCommand);
    }
    Ok(())
}

#[cfg(test)]
#[path = "bridge_tests.rs"]
mod tests;
