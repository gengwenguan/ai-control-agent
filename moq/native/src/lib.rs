use std::net::SocketAddr;
use std::sync::{Arc, RwLock};
use std::time::Duration;

use anyhow::{Context, Result};
use moq_net::{Timescale, Timestamp, cache, datagram, origin, track};
use moq_tokio::{Transport, server, tls};
use rustls::pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer};
use rustls::server::{ClientHello, ResolvesServerCert};
use rustls::sign::CertifiedKey;
use serde::{Deserialize, Serialize};

pub mod bridge;
mod media_datagrams;
mod video;

#[cfg(target_os = "android")]
mod handshake_log;
#[cfg(target_os = "android")]
mod jni_bridge;

pub const VERSION: &str = "moq-transport-22";
pub const ENDPOINT: &str = "/api/v1/moq";
pub const VIDEO: &str = "video";
pub const FRAME_FORMAT: &str = "ai-control.screen.v1";
pub const VIDEO_DATAGRAM: &str = "video-datagram";
const VIDEO_DATAGRAM_FORMAT: &str = "ai-control.screen.fragments.v1";
pub const AUDIO: &str = "audio";
pub const AUDIO_DATAGRAM: &str = "audio-datagram";
const AUDIO_FORMAT: &str = "ai-control.audio.v1";

const VIDEO_MAX_AGE: Duration = Duration::from_millis(500);
const RESULTS_MAX_AGE: Duration = Duration::from_secs(3);

pub struct Identity {
    key: RwLock<Arc<CertifiedKey>>,
    host: String,
}

// Do not include certificates or key objects in error or diagnostic formatting.
impl std::fmt::Debug for Identity {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("ai-control TLS identity")
    }
}

impl Identity {
    pub fn new(host: String, chain: Vec<Vec<u8>>, pkcs8: Vec<u8>) -> Result<Self> {
        Ok(Self {
            key: RwLock::new(Self::certified(chain, pkcs8)?),
            host,
        })
    }

    fn certified(chain: Vec<Vec<u8>>, pkcs8: Vec<u8>) -> Result<Arc<CertifiedKey>> {
        let key = CertifiedKey::from_der(
            chain.into_iter().map(CertificateDer::from).collect(),
            PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(pkcs8)),
            &moq_tokio::crypto::provider(),
        )?;
        key.keys_match()?;
        Ok(Arc::new(key))
    }

    pub fn update(&self, chain: Vec<Vec<u8>>, pkcs8: Vec<u8>) -> Result<()> {
        let key = Self::certified(chain, pkcs8)?;
        *self.key.write().unwrap() = key;
        Ok(())
    }
}

impl ResolvesServerCert for Identity {
    fn resolve(&self, hello: ClientHello<'_>) -> Option<Arc<CertifiedKey>> {
        let matches = hello.server_name() == Some(self.host.as_str());
        #[cfg(target_os = "android")]
        handshake_log::record(if matches {
            c"tls_server_name_matched"
        } else {
            c"tls_server_name_mismatch"
        });
        matches.then(|| self.key.read().unwrap().clone())
    }
}

pub async fn listen(bind: SocketAddr, identity: Arc<Identity>) -> Result<server::Listener> {
    let mut config = server::Config::default();
    config.listen.bind = Some(moq_tokio::listen::Bind::Addr(bind));
    config.listen.version = vec![VERSION.parse().map_err(anyhow::Error::msg)?];
    config.listen.implementation = Some("ai-control-agent/1".into());
    config.tls = Some(tls::Serve::resolver(identity, &tls::Listen::default())?);
    // Commands/results use one short stream per group. Leave room for a burst
    // after a browser pause while retaining bounded connection byte windows.
    config.quic.max_streams = Some(128);
    config.quic.send_window = Some(256 * 1024);
    config.quic.stream_receive_window = Some(64 * 1024);
    config.quic.receive_window = Some(moq_net::transport::MIN_RECEIVE_WINDOW);
    // Android kernels may not expose UDP segmentation offload.
    config.quic.gso = Some(false);
    Ok(config.init()?.listen().await?)
}

pub fn endpoint_matches(request: &server::Request, host: &str, port: u16) -> bool {
    request.transport() == Transport::WebTransport
        && request.path() == ENDPOINT
        && request.url().is_some_and(|url| {
            url.host_str() == Some(host) && url.port_or_known_default() == Some(port)
        })
}

#[derive(Clone, Default, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CatalogExtension {
    pub timescale: u32,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub control: Option<ControlCatalog>,
    #[serde(skip_serializing_if = "Vec::is_empty", default)]
    pub media: Vec<MediaBinding>,
}

#[derive(Clone, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct MediaBinding {
    name: String,
    source_id: String,
    transport: MediaTransport,
    primary: bool,
}

#[derive(Clone, Copy, Deserialize, Serialize)]
#[serde(rename_all = "lowercase")]
enum MediaTransport {
    Stream,
    Datagram,
}

#[derive(Clone, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ControlCatalog {
    pub control_session_id: String,
    pub commands_namespace: String,
    pub commands_track: String,
    pub results_track: String,
    pub video_feedback_track: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub drag_move_track: Option<String>,
    #[serde(default)]
    pub drag_move_action_anchor: bool,
    #[serde(default)]
    pub media_switch: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub snapshot_track: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub actions: Option<Vec<String>>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub video_clock: Option<bool>,
}

#[derive(Clone, PartialEq, Eq)]
pub struct VideoConfig {
    pub codec: String,
    pub width: u32,
    pub height: u32,
}

pub struct Publication {
    // Keep the route and origin alive for the lifetime of the peer.
    _route: origin::Route,
    pub origin: origin::Producer,
    pub catalog: track::Producer,
    pub video: track::Producer,
    pub video_datagrams: Option<datagram::Producer>,
    pub audio: Option<track::Producer>,
    pub audio_datagrams: Option<datagram::Producer>,
    pub(crate) datagram_video: media_datagrams::MediaDatagrams,
    pub(crate) datagram_audio: media_datagrams::MediaDatagrams,
    pub results: Option<track::Producer>,
    pub screenshots: Option<track::Producer>,
    control: Option<ControlCatalog>,
    catalog_index: u64,
    video_config: Option<VideoConfig>,
}

impl Publication {
    pub fn new(namespace: &str, control: Option<ControlCatalog>, audio: bool) -> Result<Self> {
        Self::with_repair(namespace, control, audio, false)
    }

    pub(crate) fn with_repair(
        namespace: &str,
        control: Option<ControlCatalog>,
        audio: bool,
        repair: bool,
    ) -> Result<Self> {
        let mut options = origin::Config::default();
        // The SDK shares one pool across tracks. Idle reclamation must not
        // remove a result before the ordered reader gets a chance to FETCH it.
        let snapshots = control
            .as_ref()
            .and_then(|item| item.snapshot_track.as_deref());
        let expiry = if snapshots.is_some() {
            bridge::SNAPSHOT_AGE
        } else if control.is_some() {
            RESULTS_MAX_AGE
        } else {
            VIDEO_MAX_AGE
        };
        options.pool = cache::Pool::new(
            cache::Config::default()
                .with_capacity(if snapshots.is_some() {
                    8 * 1024 * 1024
                } else {
                    512 * 1024
                })
                .with_expiry(expiry),
        );
        let origin = moq_tokio::origin::spawn_config(options);
        let route = origin.route(namespace, origin::RouteOptions::default())?;
        let broadcast = route.broadcast();
        let catalog = broadcast
            .create_track(
                moq_msf::DEFAULT_NAME,
                track::Info::default().with_priority(32),
            )
            .context("create catalog track")?;
        let video = broadcast
            .create_track(
                VIDEO,
                track::Info::default()
                    .with_timescale(Timescale::MICRO)
                    .with_max_age(VIDEO_MAX_AGE)
                    .with_refresh(track::Refresh::default().with_ratio(Some(0))),
            )
            .context("create video track")?;
        let results = control
            .as_ref()
            .map(|control| {
                broadcast
                    .create_track(
                        control.results_track.as_str(),
                        track::Info::default()
                            .with_priority(32)
                            .with_max_age(RESULTS_MAX_AGE),
                    )
                    .context("create results track")
            })
            .transpose()?;
        let screenshots = snapshots
            .map(|name| {
                broadcast
                    .create_track(
                        name,
                        track::Info::default().with_max_age(bridge::SNAPSHOT_AGE),
                    )
                    .context("create snapshot track")
            })
            .transpose()?;
        let audio = audio
            .then(|| {
                broadcast
                    .create_track(
                        AUDIO,
                        track::Info::default()
                            .with_timescale(Timescale::MICRO)
                            .with_max_age(Duration::from_millis(250)),
                    )
                    .context("create audio track")
            })
            .transpose()?;
        let live_datagrams = |name| {
            broadcast
                .create_datagrams(name, datagram::Info::default())
                .with_context(|| format!("create {name} track"))
        };
        let mut video_datagrams = control
            .is_some()
            .then(|| live_datagrams(VIDEO_DATAGRAM))
            .transpose()?;
        let mut audio_datagrams = (control.is_some() && audio.is_some())
            .then(|| live_datagrams(AUDIO_DATAGRAM))
            .transpose()?;
        let datagram_video = media_datagrams::MediaDatagrams::configured(true, repair);
        let datagram_audio = media_datagrams::MediaDatagrams::new(false);
        // Install before the origin is exposed: existing consumers cannot change source.
        if let Some(track) = video_datagrams.as_mut() {
            track.set_scheduled_source(Arc::new(datagram_video.clone()), datagram_video.options)?;
        }
        if let Some(track) = audio_datagrams.as_mut() {
            track.set_scheduled_source(Arc::new(datagram_audio.clone()), datagram_audio.options)?;
        }
        let mut publication = Self {
            _route: route,
            origin,
            catalog,
            video,
            video_datagrams,
            audio,
            audio_datagrams,
            datagram_video,
            datagram_audio,
            results,
            screenshots,
            control,
            catalog_index: 0,
            video_config: None,
        };
        publication.snapshot()?;
        Ok(publication)
    }

    fn snapshot(&mut self) -> Result<()> {
        let mut video =
            moq_msf::Track::new(VIDEO, moq_msf::Packaging::Unknown(FRAME_FORMAT.into()));
        video.is_live = true;
        video.role = Some(moq_msf::Role::Video);
        if let Some(config) = &self.video_config {
            video.codec = Some(config.codec.clone());
            video.width = Some(config.width);
            video.height = Some(config.height);
        }
        let mut tracks = vec![video.clone()];
        if self.video_datagrams.is_some() {
            video.name = VIDEO_DATAGRAM.into();
            video.packaging = moq_msf::Packaging::Unknown(VIDEO_DATAGRAM_FORMAT.into());
            tracks.push(video);
        }
        for (name, present) in [
            (AUDIO, self.audio.is_some()),
            (AUDIO_DATAGRAM, self.audio_datagrams.is_some()),
        ] {
            if !present {
                continue;
            }
            let mut audio =
                moq_msf::Track::new(name, moq_msf::Packaging::Unknown(AUDIO_FORMAT.into()));
            audio.is_live = true;
            audio.role = Some(moq_msf::Role::Audio);
            audio.codec = Some("opus".into());
            audio.samplerate = Some(48_000);
            audio.channel_config = Some("2".into());
            tracks.push(audio);
        }
        let media = if self.control.is_some() {
            [
                (VIDEO, "screen", MediaTransport::Stream, true),
                (
                    VIDEO_DATAGRAM,
                    "screen",
                    MediaTransport::Datagram,
                    self.video_datagrams.is_some(),
                ),
                (
                    AUDIO,
                    "device-audio",
                    MediaTransport::Stream,
                    self.audio.is_some(),
                ),
                (
                    AUDIO_DATAGRAM,
                    "device-audio",
                    MediaTransport::Datagram,
                    self.audio_datagrams.is_some(),
                ),
            ]
            .into_iter()
            .filter(|(_, _, _, present)| *present)
            .map(|(name, source_id, transport, _)| MediaBinding {
                name: name.into(),
                source_id: source_id.into(),
                transport,
                primary: true,
            })
            .collect()
        } else {
            Vec::new()
        };
        let catalog = moq_msf::Catalog::with_ext(
            tracks,
            CatalogExtension {
                timescale: 1_000_000,
                control: self.control.clone(),
                media,
            },
        );
        self.catalog.write_frame(moq_net::frame::Frame::new(
            Timestamp::unscaled(self.catalog_index),
            bytes::Bytes::from(catalog.to_json()?),
        ))?;
        self.catalog_index += 1;
        Ok(())
    }

    pub fn configure_video(&mut self, config: VideoConfig) -> Result<()> {
        if self.video_config.as_ref() != Some(&config) {
            self.video_config = Some(config);
            self.snapshot()?;
        }
        Ok(())
    }
}

#[cfg(test)]
#[path = "catalog_tests.rs"]
mod catalog_tests;
