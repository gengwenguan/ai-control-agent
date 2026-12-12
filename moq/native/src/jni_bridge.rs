use std::collections::HashMap;
use std::sync::{
    Arc, Mutex, OnceLock,
    atomic::{AtomicI64, Ordering},
};
use std::time::Duration;

use anyhow::{Context, Result};
use jni::{
    JNIEnv,
    objects::{JByteArray, JObject, JObjectArray, JString},
    sys::{jboolean, jint, jlong, jstring},
};

use crate::{
    Identity,
    bridge::{Bridge, HubConfig, MAX_JPEG},
};

// JNI calls from the polling, encoder and worker threads can overlap stop. A cloned
// handle stays valid until that call returns; the registry never exposes raw pointers.
static HANDLES: OnceLock<Mutex<HashMap<jlong, Arc<Bridge>>>> = OnceLock::new();
static NEXT: AtomicI64 = AtomicI64::new(1);

fn handles() -> &'static Mutex<HashMap<jlong, Arc<Bridge>>> {
    HANDLES.get_or_init(Mutex::default)
}

fn bridge(handle: jlong) -> Option<Arc<Bridge>> {
    handles().lock().unwrap().get(&handle).cloned()
}

fn register(env: &mut JNIEnv, result: Result<Bridge>) -> jlong {
    match result {
        Ok(bridge) => {
            let id = NEXT.fetch_add(1, Ordering::Relaxed);
            handles().lock().unwrap().insert(id, Arc::new(bridge));
            id
        }
        Err(error) => {
            let _ = env.throw_new("java/lang/IllegalStateException", error.to_string());
            0
        }
    }
}

fn string(env: &mut JNIEnv, string: &JString) -> Result<String> {
    Ok(env.get_string(string)?.into())
}

fn chain(env: &mut JNIEnv, chain: &JObjectArray) -> Result<Vec<Vec<u8>>> {
    let len = env.get_array_length(chain)?;
    anyhow::ensure!((1..=8).contains(&len), "invalid certificate chain");
    (0..len)
        .map(|index| {
            let cert = JByteArray::from(env.get_object_array_element(chain, index)?);
            Ok(env.convert_byte_array(cert)?)
        })
        .collect()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_site_gwghome_aicontrol_server_MoqNative_start(
    mut env: JNIEnv,
    _: JObject,
    domain: JString,
    id: JString,
    port: jint,
    certificates: JObjectArray,
    key: JByteArray,
) -> jlong {
    let result = (|| -> Result<Bridge> {
        let host = string(&mut env, &domain)?;
        let id = string(&mut env, &id)?;
        let certs = chain(&mut env, &certificates)?;
        let key = env.convert_byte_array(key)?;
        let identity = Arc::new(Identity::new(host, certs, key)?);
        Bridge::start(
            (std::net::Ipv6Addr::UNSPECIFIED, u16::try_from(port)?).into(),
            identity,
            id,
        )
    })();
    register(&mut env, result)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_site_gwghome_aicontrol_server_MoqNative_startHub(
    mut env: JNIEnv,
    _: JObject,
    address: JString,
    room: JString,
    token: JString,
    roots: JString,
    instance: JString,
    audio: jboolean,
) -> jlong {
    let result = (|| -> Result<Bridge> {
        let config = HubConfig::new(
            &string(&mut env, &address)?,
            string(&mut env, &room)?,
            string(&mut env, &token)?,
            string(&mut env, &roots)?.into(),
        )?;
        Bridge::start_hub(config, string(&mut env, &instance)?, audio != 0)
    })();
    register(&mut env, result)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_site_gwghome_aicontrol_server_MoqNative_updateTls(
    mut env: JNIEnv,
    _: JObject,
    handle: jlong,
    certificates: JObjectArray,
    key: JByteArray,
) -> jboolean {
    let update = || -> Result<bool> {
        let Some(server) = bridge(handle) else {
            return Ok(false);
        };
        server.identity.as_ref().context("no listener")?.update(
            chain(&mut env, &certificates)?,
            env.convert_byte_array(key)?,
        )?;
        Ok(true)
    };
    update().unwrap_or(false) as jboolean
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_site_gwghome_aicontrol_server_MoqNative_stop(
    _: JNIEnv,
    _: JObject,
    handle: jlong,
) {
    let server = handles().lock().unwrap().remove(&handle);
    if let Some(server) = server {
        server.stop();
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_site_gwghome_aicontrol_server_MoqNative_alive(
    _: JNIEnv,
    _: JObject,
    handle: jlong,
) -> jboolean {
    bridge(handle).is_some_and(|server| server.alive()) as jboolean
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_site_gwghome_aicontrol_server_MoqNative_issue(
    mut env: JNIEnv,
    _: JObject,
    handle: jlong,
    secret: JString,
    id: JString,
    audio: jboolean,
) -> jboolean {
    let mut issue = || -> Result<bool> {
        let Some(server) = bridge(handle) else {
            return Ok(false);
        };
        Ok(server.issue(
            string(&mut env, &secret)?,
            string(&mut env, &id)?,
            audio != 0,
        ))
    };
    issue().unwrap_or(false) as jboolean
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_site_gwghome_aicontrol_server_MoqNative_publishAudio(
    env: JNIEnv,
    _: JObject,
    handle: jlong,
    timestamp_us: jlong,
    packet: JByteArray,
) {
    if let (Some(server), Ok(timestamp), Ok(bytes)) = (
        bridge(handle),
        u64::try_from(timestamp_us),
        env.convert_byte_array(packet),
    ) {
        server.publish_audio(timestamp, bytes.into());
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_site_gwghome_aicontrol_server_MoqNative_pollEvent(
    env: JNIEnv,
    _: JObject,
    handle: jlong,
) -> jstring {
    let event = bridge(handle)
        .and_then(|server| server.events.recv_timeout(Duration::from_millis(250)).ok())
        .and_then(|event| serde_json::to_string(&event).ok())
        .and_then(|event| env.new_string(event).ok());
    event.map_or(std::ptr::null_mut(), JString::into_raw)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_site_gwghome_aicontrol_server_MoqNative_publish(
    env: JNIEnv,
    _: JObject,
    handle: jlong,
    packet: JByteArray,
) -> jboolean {
    bridge(handle).is_some_and(|server| {
        env.convert_byte_array(packet)
            .is_ok_and(|bytes| server.publish(bytes.into()))
    }) as jboolean
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_site_gwghome_aicontrol_server_MoqNative_result(
    mut env: JNIEnv,
    _: JObject,
    handle: jlong,
    peer: JString,
    data: JByteArray,
) -> jboolean {
    let send = || -> Result<bool> {
        let Some(server) = bridge(handle) else {
            return Ok(false);
        };
        Ok(server.result(
            &string(&mut env, &peer)?,
            env.convert_byte_array(data)?.into(),
        ))
    };
    send().unwrap_or(false) as jboolean
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_site_gwghome_aicontrol_server_MoqNative_snapshot(
    mut env: JNIEnv,
    _: JObject,
    handle: jlong,
    peer: JString,
    seq: jlong,
    metadata: JByteArray,
    jpeg: JByteArray,
) -> jboolean {
    let send = || -> Result<bool> {
        let Some(server) = bridge(handle) else {
            return Ok(false);
        };
        if env.get_array_length(&jpeg)? as usize > MAX_JPEG {
            return Ok(false);
        }
        Ok(server.snapshot(
            &string(&mut env, &peer)?,
            u64::try_from(seq)?,
            env.convert_byte_array(metadata)?.into(),
            env.convert_byte_array(jpeg)?.into(),
        ))
    };
    send().unwrap_or(false) as jboolean
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_site_gwghome_aicontrol_server_MoqNative_allowVideo(
    mut env: JNIEnv,
    _: JObject,
    handle: jlong,
    peer: JString,
) -> jboolean {
    let allows = string(&mut env, &peer)
        .ok()
        .and_then(|id| bridge(handle).map(|server| server.allow_video(&id)));
    allows.unwrap_or(false) as jboolean
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_site_gwghome_aicontrol_server_MoqNative_closePeer(
    mut env: JNIEnv,
    _: JObject,
    handle: jlong,
    peer: JString,
) {
    if let (Some(server), Ok(id)) = (bridge(handle), string(&mut env, &peer)) {
        server.close_peer(&id);
    }
}
