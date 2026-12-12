use std::collections::VecDeque;
use std::time::{Duration, Instant};

use anyhow::{Context, Result, ensure};
use bytes::{BufMut, Bytes, BytesMut};
use moq_net::{Timestamp, datagram, frame, group, track};
use serde::{Deserialize, Serialize};

use crate::{Publication, VideoConfig};

pub const MAX_PACKET: usize = 256 * 1024;
const MAX_GROUP: usize = 512 * 1024;
const GROUP_LIFETIME: Duration = Duration::from_millis(1500);
const PENDING_FRAMES: usize = 16;
const PENDING_TIME: Duration = Duration::from_millis(350);
const CONSUMPTION_TIMEOUT: Duration = Duration::from_secs(3);
pub const DATAGRAM_LIMIT: usize = 1000;
const FRAGMENT_HEADER: usize = 17;
const FRAGMENT_DATA: usize = DATAGRAM_LIMIT - FRAGMENT_HEADER;
const FRAGMENTS_PER_BATCH: u16 = 12;
const BATCH_INTERVAL: Duration = Duration::from_millis(2);
const DATAGRAM_FRAME_AGE: Duration = Duration::from_millis(250);

#[derive(Clone)]
pub struct AccessUnit {
    pub bytes: Bytes,
    pub captured: Instant,
    header: Header,
    timestamp_us: u64,
}

#[derive(Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
struct Header {
    version: u32,
    generation: String,
    screen_epoch: String,
    timestamp_us: String,
    codec: String,
    width: u32,
    height: u32,
    key_frame: bool,
}

impl AccessUnit {
    pub fn key_frame(&self) -> bool {
        self.header.key_frame
    }

    pub fn timestamp_us(&self) -> u64 {
        self.timestamp_us
    }

    fn config(&self) -> VideoConfig {
        VideoConfig {
            codec: self.header.codec.clone(),
            width: self.header.width,
            height: self.header.height,
        }
    }

    pub fn parse(bytes: Bytes) -> Result<Self> {
        ensure!(
            bytes.len() <= MAX_PACKET && bytes.len() >= 5,
            "video packet bounds"
        );
        let len = u32::from_be_bytes(bytes[..4].try_into()?) as usize;
        ensure!(len <= 4096 && len + 4 < bytes.len(), "video header bounds");
        let header: Header = serde_json::from_slice(&bytes[4..4 + len])?;
        ensure!(header.version == 1, "video version");
        let timestamp_us = header.timestamp_us.parse()?;
        Ok(Self {
            bytes,
            captured: Instant::now(),
            header,
            timestamp_us,
        })
    }
}

#[derive(Default)]
pub struct VideoDatagrams {
    frame_id: u32,
    next: u16,
    pending: Option<AccessUnit>,
    next_batch: Option<tokio::time::Instant>,
    epoch: Option<(String, String)>,
}

impl VideoDatagrams {
    pub fn clear(&mut self) {
        self.pending = None;
        self.next_batch = None;
        self.epoch = None;
    }

    pub fn deadline(&self) -> Option<tokio::time::Instant> {
        self.next_batch
    }

    // A frame is assigned an ID before it can be expired; a fully missing frame
    // in the middle of the track must be visible as a gap at the receiver.
    pub fn start(&mut self, publication: &mut Publication, unit: AccessUnit) -> Result<bool> {
        self.frame_id = self
            .frame_id
            .checked_add(1)
            .context("video frame ID exhausted")?;
        let header = &unit.header;
        let same_epoch = self.epoch.as_ref().is_some_and(|(generation, epoch)| {
            *generation == header.generation && *epoch == header.screen_epoch
        });
        if unit.captured.elapsed() >= DATAGRAM_FRAME_AGE || (!same_epoch && !unit.key_frame()) {
            self.clear();
            return Ok(false);
        }
        if unit.key_frame() {
            self.epoch = Some((header.generation.clone(), header.screen_epoch.clone()));
            publication.configure_video(unit.config())?;
        }
        self.pending = Some(unit);
        self.next = 0;
        self.next_batch = Some(tokio::time::Instant::now());
        Ok(true)
    }

    // Limit the burst before the MoQ writer can run. Both SDKs retain at most
    // 64 datagrams / 64 KiB per track, while one IDR can exceed that entire ring.
    pub fn send_batch(&mut self, track: &mut datagram::Producer) -> Result<bool> {
        let unit = self
            .pending
            .as_ref()
            .context("no pending video datagrams")?;
        if unit.captured.elapsed() >= DATAGRAM_FRAME_AGE {
            self.clear();
            return Ok(false);
        }
        let total = unit.bytes.len().div_ceil(FRAGMENT_DATA) as u16;
        let end = total.min(self.next + FRAGMENTS_PER_BATCH);
        for index in self.next..end {
            let start = usize::from(index) * FRAGMENT_DATA;
            let data = &unit.bytes[start..unit.bytes.len().min(start + FRAGMENT_DATA)];
            let mut payload = BytesMut::with_capacity(FRAGMENT_HEADER + data.len());
            payload.put_u32(self.frame_id);
            payload.put_u16(index);
            payload.put_u16(total);
            payload.put_u8(u8::from(unit.key_frame()));
            payload.put_u64(unit.timestamp_us);
            payload.extend_from_slice(data);
            let object_key = (u64::from(self.frame_id) << 16) | u64::from(index);
            track.write(datagram::Datagram::new(
                Timestamp::unscaled(object_key),
                payload.freeze(),
            ))?;
        }
        self.next = end;
        if end == total {
            self.pending = None;
            self.next_batch = None;
        } else {
            self.next_batch = Some(tokio::time::Instant::now() + BATCH_INTERVAL);
        }
        Ok(true)
    }
}

struct Group {
    key: u64,
    opened: Instant,
    bytes: usize,
    producer: group::Producer,
}

/// Session-local groups and feedback. Access units are shared by reference, but a slow
/// subscription cannot keep another viewer's stream or frame credit blocked.
#[derive(Default)]
pub struct Video {
    current: Option<Group>,
    previous: Option<u64>,
    epoch: Option<(String, String)>,
    pending: VecDeque<(u64, Instant)>,
    last_sent: Option<u64>,
    consumed: Option<u64>,
    awaiting_progress: Option<Instant>,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct VideoProgress {
    last_sent: Option<u64>,
    consumed: Option<u64>,
    pending: usize,
    progress_wait_ms: Option<u64>,
}

impl Video {
    pub fn progress(&self) -> VideoProgress {
        VideoProgress {
            last_sent: self.last_sent,
            consumed: self.consumed,
            pending: self.pending.len(),
            progress_wait_ms: self
                .awaiting_progress
                .map(|at| at.elapsed().as_millis() as u64),
        }
    }

    pub fn on_frame(&mut self, publication: &mut Publication, unit: AccessUnit) -> Result<bool> {
        let now = Instant::now();
        if now.saturating_duration_since(unit.captured) >= PENDING_TIME
            || self.last_sent.is_some_and(|last| unit.timestamp_us <= last)
        {
            self.discard(&publication.video)?;
            return Ok(true);
        }
        let header = &unit.header;
        let changed = self.epoch.as_ref().is_none_or(|(generation, epoch)| {
            *generation != header.generation || *epoch != header.screen_epoch
        });
        if changed {
            self.discard(&publication.video)?;
            self.epoch = Some((header.generation.clone(), header.screen_epoch.clone()));
        }
        if self.pending.len() >= PENDING_FRAMES
            || self
                .pending
                .front()
                .is_some_and(|(_, at)| now.duration_since(*at) >= PENDING_TIME)
        {
            // Stop adding media while the already-sent GOP drains. Aborting it
            // here can reset a large IDR before it arrives, then repeat the same
            // failure for every replacement. Keep the existing three-second
            // progress deadline; resume with a fresh IDR once credit returns.
            self.cut()?;
            return Ok(false);
        }
        if self.current.as_ref().is_some_and(|group| {
            group.bytes + unit.bytes.len() > MAX_GROUP
                || now.duration_since(group.opened) >= GROUP_LIFETIME
        }) {
            self.cut()?;
        }
        if !header.key_frame && self.current.is_none() {
            return Ok(true);
        }
        let size = unit.bytes.len();
        let object = frame::Frame::new(Timestamp::from_micros(unit.timestamp_us)?, unit.bytes);
        if header.key_frame {
            self.cut()?;
            publication.configure_video(VideoConfig {
                codec: header.codec.clone(),
                width: header.width,
                height: header.height,
            })?;
            self.current = Some(Group {
                key: unit.timestamp_us,
                opened: now,
                bytes: size,
                producer: publication.video.append_group(object)?,
            });
            // Let track retention reclaim finished GOPs after their end reaches the reader.
            self.previous = None;
        } else {
            let group = self.current.as_mut().context("missing IDR")?;
            group.producer.write_frame(object)?;
            group.bytes += size;
        }
        self.last_sent = Some(unit.timestamp_us);
        self.pending.push_back((unit.timestamp_us, now));
        self.awaiting_progress.get_or_insert(now);
        Ok(false)
    }

    /// Finish a GOP at its normal boundary without discarding retained data.
    pub fn cut(&mut self) -> Result<()> {
        if let Some(group) = self.current.take() {
            group.producer.finish()?;
            self.previous = Some(group.key);
        }
        Ok(())
    }

    pub fn discard(&mut self, track: &track::Producer) -> Result<()> {
        if let Some(group) = self.current.take() {
            group.producer.abort();
            track.requests().drop_groups(group.key..group.key + 1)?;
        }
        if let Some(old) = self.previous.take() {
            track.requests().drop_groups(old..old + 1)?;
        }
        self.pending.clear();
        Ok(())
    }

    pub fn acknowledge(&mut self, timestamp_us: u64) -> Result<()> {
        // Credits are cumulative within this session, never shared with other viewers.
        ensure!(
            self.last_sent.is_some_and(|last| timestamp_us <= last),
            "video feedback ahead of live edge"
        );
        if self
            .consumed
            .is_some_and(|consumed| timestamp_us <= consumed)
        {
            return Ok(());
        }
        self.consumed = Some(timestamp_us);
        while self
            .pending
            .front()
            .is_some_and(|(id, _)| *id <= timestamp_us)
        {
            self.pending.pop_front();
        }
        self.awaiting_progress = if self.last_sent == Some(timestamp_us) {
            None
        } else {
            Some(Instant::now())
        };
        Ok(())
    }

    pub fn stalled(&self) -> bool {
        self.awaiting_progress
            .is_some_and(|start| start.elapsed() >= CONSUMPTION_TIMEOUT)
    }
}

#[cfg(test)]
#[path = "video_tests.rs"]
mod tests;
