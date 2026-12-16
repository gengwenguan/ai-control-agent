//! Loopback fixture of the production bridge. Test controls get an echo result.
use std::collections::HashSet;
use std::sync::Arc;
use std::time::{Duration, Instant};

use ai_control_moq::Identity;
use ai_control_moq::bridge::{Bridge, Event};
use anyhow::{Context, Result, ensure};
use serde_json::{Value, json};

fn main() -> Result<()> {
    moq_tokio::Log::default().init()?;
    let mut args = std::env::args().skip(1);
    let cert = std::fs::read(args.next().context("certificate DER path")?)?;
    let key = std::fs::read(args.next().context("PKCS#8 DER path")?)?;
    let tls = Arc::new(Identity::new("localhost".into(), vec![cert], key)?);
    let server = Bridge::start("[::1]:0".parse()?, tls, "fixture".into())?;
    ensure!(server.issue("fast-ticket".into(), "fast".into(), true));
    ensure!(server.issue("slow-ticket".into(), "slow".into(), false));
    println!("{}", server.local_addr.context("listener address")?.port());
    let start = Instant::now();
    let mut next_frame = Instant::now();
    let mut viewers = HashSet::new();
    let mut audio_viewers = HashSet::new();
    let mut next_audio = start;
    let key_delay = Duration::from_millis(
        std::env::var("MOQ_FIXTURE_KEY_DELAY_MS")
            .ok()
            .map(|value| value.parse())
            .transpose()?
            .unwrap_or(0),
    );
    let mut key_at = None;
    let fragment_fixture = std::env::var_os("MOQ_FIXTURE_FRAGMENT_VIDEO").is_some();
    loop {
        let next = if audio_viewers.is_empty() {
            next_frame
        } else {
            next_frame.min(next_audio)
        };
        if let Ok(event) = server.events.recv_deadline(next) {
            match event {
                Event::Snapshot { .. } | Event::ClockProbe { .. } | Event::HubStatus { .. } | Event::HubVideoRate { .. } => {
                    unreachable!("direct listener")
                }
                Event::Opened { id } => {
                    server.result(&id, json!({"type":"ready"}).to_string().into());
                }
                Event::Command { id, message } => {
                    if let Ok(data) = serde_json::from_str::<Value>(&message) {
                        server.result(
                            &id,
                            json!({"type":"result", "peer":id, "requestId":data["body"]["requestId"]})
                                .to_string()
                                .into(),
                        );
                    }
                }
                Event::DragMove { id, message } => {
                    let data: Value = serde_json::from_str(&message)?;
                    server.result(
                        &id,
                        json!({"type":"fixtureMove", "body":data["body"]})
                            .to_string()
                            .into(),
                    );
                }
                Event::Video { id, active: true } => {
                    server.allow_video(&id);
                    viewers.insert(id);
                }
                Event::Video { id, active: false } => {
                    viewers.remove(&id);
                }
                Event::Audio { id, active } => {
                    if active {
                        audio_viewers.insert(id.clone());
                    } else {
                        audio_viewers.remove(&id);
                    }
                    server.result(
                        &id,
                        json!({"type":"fixtureAudio", "active":active})
                            .to_string()
                            .into(),
                    );
                }
                Event::Closed {
                    id, reason, detail, ..
                } => {
                    eprintln!("fixture peer closed: {reason}: {detail}");
                    viewers.remove(&id);
                    audio_viewers.remove(&id);
                }
                Event::KeyFrame => {
                    key_at.get_or_insert(Instant::now() + key_delay);
                }
            }
        }
        if !audio_viewers.is_empty() && Instant::now() >= next_audio {
            next_audio = Instant::now() + Duration::from_millis(20);
            let timestamp = u64::try_from(start.elapsed().as_micros())?;
            let header = json!({
                "type":"audio","version":1,"instanceId":"fixture","generation":"1",
                "timestampUs":timestamp.to_string(),"codec":"opus","sampleRate":48000,"channels":2,
            })
            .to_string();
            let mut packet = (header.len() as u32).to_be_bytes().to_vec();
            packet.extend_from_slice(header.as_bytes());
            packet.extend_from_slice(&[0xf8, 0xff, 0xfe]);
            server.publish_audio(timestamp, packet.into());
        }
        if Instant::now() >= next_frame {
            next_frame = Instant::now() + Duration::from_millis(33);
            if !viewers.is_empty() {
                let key_frame = key_at.is_some_and(|at| Instant::now() >= at);
                if key_frame {
                    key_at = None;
                }
                let timestamp = start.elapsed().as_micros().to_string();
                let header = json!({
                    "type":"frame","version":1,"instanceId":"fixture","generation":"1",
                    "screenEpoch":"1","timestampUs":timestamp,"codec":"avc1.42c01e",
                    "sourceWidth":640,"sourceHeight":360,"width":640,"height":360,"keyFrame":key_frame,
                });
                let header = header.to_string();
                let mut packet = (header.len() as u32).to_be_bytes().to_vec();
                packet.extend_from_slice(header.as_bytes());
                packet.extend_from_slice(&[0, 0, 0, 1, if key_frame { 0x65 } else { 0x41 }]);
                if fragment_fixture {
                    packet.resize(if key_frame { 80 * 1024 } else { 2700 }, 0x55);
                }
                server.publish(packet.into());
            }
        }
    }
}
