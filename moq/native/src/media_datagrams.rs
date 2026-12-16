//! Application-owned immutable frames; fragments are built only on a send turn.
//! The source may run under the QUIC lock. It never calls a session or JNI.
use std::collections::{BTreeMap, VecDeque};
use std::num::NonZeroU8;
use std::sync::{
    Arc,
    atomic::{AtomicBool, AtomicU64, Ordering},
};
use std::task::{Poll, ready};
use std::time::{Duration, Instant};

use anyhow::{Context, Result};
use bytes::{BufMut, Bytes, BytesMut};
use moq_net::{Timestamp, datagram, frame};

pub const DATAGRAM_LIMIT: usize = 1000;
const HEADER: usize = 17;
const FRAGMENT_DATA: usize = DATAGRAM_LIMIT - HEADER;
const VIDEO_AGE: Duration = Duration::from_millis(250);
const AUDIO_AGE: Duration = Duration::from_millis(120);
const VIDEO_FRAMES: usize = 16;
const VIDEO_BYTES: usize = 512 * 1024;
const AUDIO_FRAMES: usize = 8;

#[derive(Clone)]
pub struct AudioPacket {
    pub frame: frame::Frame,
    pub captured: Instant,
}

#[derive(Clone)]
struct Frame {
    id: u32,
    bytes: Bytes,
    captured: Instant,
    admitted: Instant,
    pts: u64,
    key: bool,
}

#[derive(Default)]
struct State {
    frames: VecDeque<Frame>,
    bytes: usize,
    id: u32,
    repair_floor: u32,
}

#[derive(Clone)]
pub struct MediaDatagrams {
    state: kio::Shared<State>,
    need_key: Arc<AtomicBool>,
    repair_enabled: Arc<AtomicBool>,
    repairs: Arc<AtomicU64>,
    video: bool,
    pub options: datagram::SourceOptions,
}

impl MediaDatagrams {
    pub fn new(video: bool) -> Self {
        Self::configured(video, false)
    }

    pub fn configured(video: bool, repair: bool) -> Self {
        Self {
            state: kio::Shared::default(),
            need_key: Arc::new(AtomicBool::new(false)),
            repair_enabled: Arc::new(AtomicBool::new(repair)),
            repairs: Default::default(),
            video,
            options: datagram::SourceOptions {
                fresh_rank: if video { 32 } else { 90 },
                repair: (video && repair).then_some(datagram::RepairOptions {
                    rank: 52,
                    max_retries: NonZeroU8::new(3).unwrap(),
                    max_age: Duration::from_millis(200),
                }),
            },
        }
    }

    fn age(&self) -> Duration {
        if self.video { VIDEO_AGE } else { AUDIO_AGE }
    }

    pub fn needs_key(&self) -> bool {
        self.need_key.load(Ordering::Relaxed)
    }

    pub fn allow_repair(&self, enabled: bool) {
        self.repair_enabled.store(enabled, Ordering::Relaxed);
    }
    pub fn repairs(&self) -> u64 {self.repairs.load(Ordering::Relaxed)}

    pub fn clear(&self) {
        let mut state = self.state.lock();
        state.frames.clear();
        state.bytes = 0;
        // IDs survive clear, mute and transport switches.
        self.need_key.store(false, Ordering::Relaxed);
    }

    /// Assign IDs even to expired/dropped frames so a missing AU remains visible.
    pub fn push(&self, bytes: Bytes, captured: Instant, pts: u64, key: bool) -> Result<bool> {
        let mut state = self.state.lock();
        state.id = state
            .id
            .checked_add(1)
            .context("media frame ID exhausted")?;
        let now = Instant::now();
        let max_frames = if self.video {
            VIDEO_FRAMES
        } else {
            AUDIO_FRAMES
        };
        let max_bytes = if self.video {
            VIDEO_BYTES
        } else {
            AUDIO_FRAMES * DATAGRAM_LIMIT
        };
        while state.frames.front().is_some_and(|frame| {
            now.saturating_duration_since(frame.captured) >= self.age()
                || state.frames.len() >= max_frames
                || state.bytes + bytes.len() > max_bytes
        }) {
            let old = state.frames.pop_front().unwrap();
            state.bytes -= old.bytes.len();
        }
        if now.saturating_duration_since(captured) >= self.age() || bytes.len() > max_bytes {
            if self.video {
                state.repair_floor = state.id;
                self.need_key.store(true, Ordering::Relaxed);
            }
            return Ok(false);
        }
        let id = state.id;
        if key {
            state.repair_floor = id;
        }
        state.bytes += bytes.len();
        state.frames.push_back(Frame {
            id,
            bytes,
            captured,
            admitted: now,
            pts,
            key,
        });
        if key {
            self.need_key.store(false, Ordering::Relaxed);
        }
        Ok(true)
    }

    pub fn audio(&self, packet: AudioPacket) -> Result<()> {
        if packet.frame.payload.len() <= DATAGRAM_LIMIT {
            self.push(
                packet.frame.payload,
                packet.captured,
                packet.frame.timestamp.value(),
                false,
            )?;
        }
        Ok(())
    }
}

impl datagram::SourceFactory for MediaDatagrams {
    fn subscribe(&self) -> Box<dyn datagram::Source> {
        // A new subscriber is live; pre-subscription frames are never replayed.
        let id = u64::from(self.state.read().id) + 1;
        Box::new(Reader {
            source: self.clone(),
            id,
            part: 0,
            need_key: self.video,
            retries: BTreeMap::new(),
        })
    }
}

#[derive(Clone)]
struct Reader {
    source: MediaDatagrams,
    id: u64,
    part: u16,
    need_key: bool,
    retries: BTreeMap<u64, u8>,
}

impl datagram::Source for Reader {
    fn clone_source(&self) -> Box<dyn datagram::Source> {
        Box::new(self.clone())
    }

    fn poll_datagram(
        &mut self,
        waiter: &kio::Waiter,
        max_size: usize,
        repair_hint: Option<u64>,
    ) -> Poll<moq_net::Result<Option<datagram::Datagram>>> {
        if let Some(id) = repair_hint {
            return Poll::Ready(Ok(self.repair_at(id, max_size, Instant::now())));
        }
        self.poll_at(waiter, max_size, Instant::now())
    }
}

impl Reader {
    fn repair_at(&mut self, id: u64, max: usize, now: Instant) -> Option<datagram::Datagram> {
        if !self.source.repair_enabled.load(Ordering::Relaxed) { return None; }
        let policy = self.source.options.repair?;
        let frame_id = u32::try_from(id >> 16).ok()?;
        let part = id as u16;
        if self.need_key || (u64::from(frame_id), part) >= (self.id, self.part) {
            return None;
        }
        let state = self.source.state.read();
        let oldest = state.repair_floor.max(state.frames.front()?.id);
        while self
            .retries
            .first_key_value()
            .is_some_and(|(&key, _)| key >> 16 < u64::from(oldest))
        {
            self.retries.pop_first();
        }
        if frame_id < oldest {
            return None;
        }
        let frame = state.frames.iter().find(|f| f.id == frame_id)?;
        if now.saturating_duration_since(frame.admitted) >= policy.max_age
            || now.saturating_duration_since(frame.captured) >= VIDEO_AGE
            || self.retries.get(&id).copied().unwrap_or(0) >= policy.max_retries.get()
        {
            return None;
        }
        let frame = frame.clone();
        drop(state);
        let datagram = Self::fragment(&frame, part, max)?;
        *self.retries.entry(id).or_default() += 1;
        self.source.repairs.fetch_add(1,Ordering::Relaxed);
        Some(datagram)
    }

    fn fragment(frame: &Frame, part: u16, max: usize) -> Option<datagram::Datagram> {
        let start = usize::from(part) * FRAGMENT_DATA;
        if start >= frame.bytes.len() {
            return None;
        }
        let end = frame.bytes.len().min(start + FRAGMENT_DATA);
        if HEADER + end - start > max {
            return None;
        }
        let total = frame.bytes.len().div_ceil(FRAGMENT_DATA) as u16;
        let mut payload = BytesMut::with_capacity(HEADER + end - start);
        payload.put_u32(frame.id);
        payload.put_u16(part);
        payload.put_u16(total);
        payload.put_u8(u8::from(frame.key));
        payload.put_u64(frame.pts);
        payload.extend_from_slice(&frame.bytes[start..end]);
        Some(datagram::Datagram::new(
            Timestamp::unscaled((u64::from(frame.id) << 16) | u64::from(part)),
            payload.freeze(),
        ))
    }
    fn poll_at(
        &mut self,
        waiter: &kio::Waiter,
        max_size: usize,
        now: Instant,
    ) -> Poll<moq_net::Result<Option<datagram::Datagram>>> {
        let age = self.source.age();
        let video = self.source.video;
        let mut selected = None;
        let state = ready!(self.source.state.poll(waiter, |state| {
            // Scans are bounded by 16 video / 8 audio frames. No mutation of the
            // shared queue on reads: a slow reader never advances a fast reader.
            let valid = |f: &&Frame| {
                u64::from(f.id) >= self.id && now.saturating_duration_since(f.captured) < age
            };
            let next = state.frames.iter().filter(valid).next();
            if video
                && (next.is_some_and(|f| u64::from(f.id) != self.id)
                    || (next.is_none() && u64::from(state.id) >= self.id))
            {
                self.need_key = true;
            }
            // A newer IDR is a safe boundary to shed every older queued GOP,
            // even if a previous frame has been only partly sent.
            let key = video
                .then(|| state.frames.iter().filter(valid).rfind(|f| f.key))
                .flatten();
            let next = if video {
                key.or(next.filter(|_| !self.need_key))
            } else {
                next
            };
            if let Some(frame) = next {
                selected = Some(frame.clone()); // Bytes clone, no fragment allocation.
                Poll::Ready(())
            } else {
                if self.need_key {
                    self.source.need_key.store(true, Ordering::Relaxed);
                }
                Poll::Pending
            }
        }));
        drop(state);
        let frame = selected.expect("ready frame");
        if u64::from(frame.id) != self.id {
            self.id = u64::from(frame.id);
            self.part = 0;
        }
        if !video {
            self.id += 1;
            if frame.bytes.len() > max_size {
                return Poll::Ready(Err(moq_net::StreamError::FrameTooLarge.into()));
            }
            return Poll::Ready(Ok(Some(datagram::Datagram::new(
                Timestamp::unscaled(frame.pts),
                frame.bytes,
            ))));
        }
        self.need_key = false;
        let Some(packet) = Self::fragment(&frame, self.part, max_size) else {
            return Poll::Ready(Err(moq_net::StreamError::FrameTooLarge.into()));
        };
        let total = frame.bytes.len().div_ceil(FRAGMENT_DATA) as u16;
        self.part += 1;
        if self.part == total {
            self.id += 1;
            self.part = 0;
        }
        Poll::Ready(Ok(Some(packet)))
    }
}

#[cfg(test)]
#[path = "media_datagrams_tests.rs"]
pub(crate) mod tests;
