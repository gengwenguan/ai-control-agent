//! Loopback-only fixed-origin benchmark. Never accepts gestures or encoder feedback.
use ai_control_moq::bridge::{Bridge, Event, HubConfig};
use anyhow::{Context, Result, ensure};
use serde_json::{Value, json};
use std::{
    fs,
    io::{Read, Write},
    path::{Path, PathBuf},
    process::{Command, Stdio},
    time::{Duration, Instant},
};

fn store(dir: &Path, key: &str, value: Value) -> Result<()> {
    let p = dir.join(format!("{key}.tmp"));
    fs::write(&p, serde_json::to_vec(&value)?)?;
    fs::rename(p, dir.join(key))?;
    Ok(())
}
fn hash(data: &[u8]) -> Result<String> {
    let mut proc = Command::new("shasum")
        .args(["-a", "256"])
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .spawn()?;
    proc.stdin.take().unwrap().write_all(data)?;
    let o = proc.wait_with_output()?;
    ensure!(o.status.success(), "hash failed");
    Ok(String::from_utf8(o.stdout)?[..64].to_owned())
}
fn main() -> Result<()> {
    let dir = PathBuf::from(
        std::env::args_os()
            .nth(1)
            .context("private fixture directory")?,
    );
    let config: Value = serde_json::from_slice(&fs::read(dir.join("publisher.private.json"))?)?;
    let port = config["devicePort"].as_u64().context("test port")?;
    let mut input = fs::File::open(dir.join("clip.bin"))?;
    let mut u4 = [0; 4];
    input.read_exact(&mut u4)?;
    let count = u32::from_be_bytes(u4);
    ensure!(count == 300, "expected fixed ten-second clip");
    let mut units = Vec::new();
    for _ in 0..count {
        let mut k = [0];
        input.read_exact(&mut k)?;
        input.read_exact(&mut u4)?;
        let size = u32::from_be_bytes(u4) as usize;
        ensure!(size < 256 * 1024 - 1024, "AU too large");
        let mut data = vec![0; size];
        input.read_exact(&mut data)?;
        units.push((k[0] == 1, data));
    }
    let hub = Bridge::start_hub(
        HubConfig::new(
            &format!("moqt://127.0.0.1:{port}/"),
            "cdn".into(),
            config["deviceToken"]
                .as_str()
                .context("device token")?
                .into(),
            dir.join("cert.pem"),
        )?,
        "fixed-cdn".into(),
        false,
    )?;
    let zero = Instant::now();
    let us = || zero.elapsed().as_micros() as u64;
    let mut wanted = false;
    let mut used = false;
    let mut play: Option<(String, u64, u64, u64, u64, u64, Vec<u8>)> = None;
    while !dir.join("stop").exists() && hub.alive() {
        if let Ok(ev) = hub.events.recv_timeout(Duration::from_millis(2)) {
            match ev {
                Event::Opened { id } => {
                    hub.result(
                        &id,
                        serde_json::to_vec(
                            &json!({"type":"ready","version":1,"instanceId":"fixed-cdn"}),
                        )?
                        .into(),
                    );
                }
                Event::ClockProbe { id, seq } => {
                    let t = us().to_string();
                    hub.result(&id,serde_json::to_vec(&json!({"type":"clock","instanceId":"fixed-cdn","id":seq.to_string(),"receiveTimeUs":t,"sendTimeUs":us().to_string()}))?.into());
                }
                Event::Video { id, active: true } => {
                    wanted = true;
                    used = false;
                    hub.allow_video(&id);
                    store(&dir, "ready", json!({"ready":true}))?;
                }
                Event::Video { active: false, .. } | Event::Closed { .. } => {
                    wanted = false;
                    used = false;
                    play = None;
                    let _ = fs::remove_file(dir.join("ready"));
                }
                _ => (), // Fixed source: key and rate requests cannot change the content or cadence.
            }
        }
        if wanted
            && !used
            && let Ok(v) = fs::read(dir.join("go"))
        {
            let c: Value = serde_json::from_slice(&v)?;
            let nonce = c["run"].as_str().context("run")?.to_owned();
            let n = c["count"].as_u64().context("count")?;
            ensure!((30..=4500).contains(&n), "count bounds");
            let base = us() + 900000;
            store(&dir, "base", json!({"run":nonce,"baseUs":base}))?;
            play = Some((
                nonce,
                base,
                n,
                0,
                0,
                0,
                Vec::with_capacity(9000 * n as usize),
            ));
            used = true;
        }
        if let Some((nonce, base, n, i, accepted, late, bytes)) = play.as_mut() {
            let pts = *base + *i * 1_000_000 / 30;
            if us() >= pts {
                *late = (*late).max(us() - pts);
                let (key, au) = &units[*i as usize % units.len()];
                let header = serde_json::to_vec(
                    &json!({"type":"frame","version":1,"sequence":(*i+1).to_string(),"instanceId":"fixed-cdn","generation":"1","screenEpoch":"1",
                    "timestampUs":pts.to_string(),"codec":"avc1.42c01f","width":720,"height":1280,"sourceWidth":720,"sourceHeight":1280,"keyFrame":key}),
                )?;
                let mut packet = Vec::with_capacity(4 + header.len() + au.len());
                packet.extend_from_slice(&(header.len() as u32).to_be_bytes());
                packet.extend_from_slice(&header);
                packet.extend_from_slice(au);
                bytes.extend_from_slice(au);
                *accepted += u64::from(hub.publish(packet.into()));
                *i += 1;
                if i == n {
                    store(
                        &dir,
                        "end",
                        json!({"run":nonce,"baseUs":base,"frames":i,"accepted":accepted,"maxLateUs":late,"sha256":hash(bytes)?}),
                    )?;
                    play = None;
                }
            }
        }
    }
    hub.stop();
    Ok(())
}
