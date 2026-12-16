use super::*;
use moq_net::datagram::{Source, SourceFactory};
use std::alloc::{GlobalAlloc, Layout, System};
use std::cell::Cell;
use std::sync::atomic::AtomicUsize;
use std::task::{Wake, Waker};

// Thread-local accounting excludes parallel tests and input preparation.
struct Allocator;
thread_local! {
    static MEASURE: Cell<bool> = const { Cell::new(false) };
    static ALLOCATED: Cell<usize> = const { Cell::new(0) };
}
fn allocated(size: usize) {
    if MEASURE.try_with(Cell::get).unwrap_or(false) {
        let _ = ALLOCATED.try_with(|n| n.set(n.get() + size));
    }
}
unsafe impl GlobalAlloc for Allocator {
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        allocated(layout.size());
        unsafe { System.alloc(layout) }
    }
    unsafe fn alloc_zeroed(&self, layout: Layout) -> *mut u8 {
        allocated(layout.size());
        unsafe { System.alloc_zeroed(layout) }
    }
    unsafe fn dealloc(&self, ptr: *mut u8, layout: Layout) {
        unsafe { System.dealloc(ptr, layout) }
    }
    unsafe fn realloc(&self, ptr: *mut u8, layout: Layout, size: usize) -> *mut u8 {
        allocated(size);
        unsafe { System.realloc(ptr, layout, size) }
    }
}
#[global_allocator]
static ALLOCATOR: Allocator = Allocator;

pub(crate) fn measure<T>(f: impl FnOnce() -> T) -> (T, usize) {
    ALLOCATED.set(0);
    MEASURE.set(true);
    let result = f();
    MEASURE.set(false);
    (result, ALLOCATED.get())
}

#[test]
fn audio_enqueue_shares_payload_and_bounds_queue_metadata() {
    for (variant, size) in [("control", 20), ("stress", 1000)] {
        let source = MediaDatagrams::new(false);
        let bytes = Bytes::from(vec![1; size]);
        let packet = AudioPacket {
            frame: frame::Frame::new(Timestamp::unscaled(1), bytes.clone()),
            captured: Instant::now(),
        };
        let sizing = packet.frame.payload.len();
        let (result, observed) = measure(|| source.audio(packet));
        result.unwrap();
        assert_eq!(source.state.read().frames[0].bytes.as_ptr(), bytes.as_ptr());
        println!(
            "UT_ALLOCATION {}",
            serde_json::json!({
                "id": "allocation-14", "variant": variant,
                "test": "media_datagrams::tests::audio_enqueue_shares_payload_and_bounds_queue_metadata",
                "demand": 1, "sizing": sizing, "metric": "bytes",
                "observed": observed, "status": "completed",
            })
        );
        assert!(observed < 1024, "audio enqueue copied payload: {observed}");
    }
}

#[tokio::test]
async fn publication_installs_sources_without_reserving_frame_budgets() -> Result<()> {
    for (variant, audio) in [("control", false), ("stress", true)] {
        let control = crate::ControlCatalog {
            control_session_id: "fixture".into(),
            commands_namespace: "fixture/commands".into(),
            commands_track: "commands".into(),
            results_track: "results".into(),
            video_feedback_track: "feedback".into(),
            drag_move_track: None,
            drag_move_action_anchor: false,
            media_switch: true,
            snapshot_track: None,
            actions: None,
            video_clock: None,
        };
        let demand = 1 + usize::from(audio);
        let sizing = VIDEO_FRAMES + usize::from(audio) * AUDIO_FRAMES;
        let publication = crate::Publication::new("fixture", Some(control), audio)?;
        let observed = publication.datagram_video.state.read().frames.capacity()
            + publication.datagram_audio.state.read().frames.capacity();
        println!(
            "UT_ALLOCATION {}",
            serde_json::json!({
                "id": "allocation-24", "variant": variant,
                "test": "media_datagrams::tests::publication_installs_sources_without_reserving_frame_budgets",
                "demand": demand, "sizing": sizing, "metric": "capacity",
                "observed": observed, "status": "completed",
            })
        );
        assert_eq!(
            observed, 0,
            "empty publications must not reserve frame budgets"
        );
        let mut reader = publication.video_datagrams.as_ref().unwrap().consume();
        push(&publication.datagram_video, Instant::now(), 1, true, 2000);
        assert_eq!(
            id(&reader.recv().await?.context("source not installed")?),
            1
        );
        assert_eq!(publication.audio_datagrams.is_some(), audio);
    }
    Ok(())
}
fn reader(source: &MediaDatagrams) -> Reader {
    Reader {
        source: source.clone(),
        id: 1,
        part: 0,
        need_key: source.video,
        retries: Default::default(),
    }
}
fn take(reader: &mut Reader, now: Instant) -> datagram::Datagram {
    match reader.poll_at(&kio::Waiter::noop(), 1000, now) {
        Poll::Ready(Ok(Some(packet))) => packet,
        other => panic!("missing packet: {other:?}"),
    }
}
fn push(source: &MediaDatagrams, now: Instant, pts: u64, key: bool, size: usize) {
    assert!(
        source
            .push(vec![pts as u8; size].into(), now, pts, key)
            .unwrap()
    );
}
fn id(packet: &datagram::Datagram) -> u32 {
    u32::from_be_bytes(packet.payload[..4].try_into().unwrap())
}

#[test]
fn ingestion_shares_frames_and_poll_allocates_only_one_fragment() {
    let now = Instant::now();
    for (variant, size) in [("control", 2 * 983), ("stress", 256 * 1024)] {
        let source = MediaDatagrams::new(true);
        let mut consumer = reader(&source);
        let bytes = Bytes::from(vec![0x65; size]);
        let owned = bytes.clone(); // Initialize shared Bytes metadata outside accounting.
        let pointer = owned.as_ptr();
        let (result, ingested) = measure(|| source.push(owned, now, 1, true));
        assert!(result.unwrap());
        assert_eq!(source.state.read().frames[0].bytes.as_ptr(), pointer);
        assert!(ingested < 1024, "ingestion copied an AU: {ingested}");
        let (packet, sent) = measure(|| take(&mut consumer, now));
        assert_eq!(packet.payload.len(), 1000);
        assert!(
            sent <= 1100,
            "callback allocated more than one fragment: {sent}"
        );
        println!("ingestion {variant}: AU={size}, allocated={ingested}, callback={sent}");
    }
}

#[test]
fn idle_between_frames_preserves_the_decoder_chain() {
    let now = Instant::now();
    let source = MediaDatagrams::new(true);
    let mut consumer = reader(&source);
    push(&source, now, 1, true, 20);
    assert_eq!(id(&take(&mut consumer, now)), 1);
    assert!(
        consumer
            .poll_at(&kio::Waiter::noop(), 1000, now)
            .is_pending()
    );
    assert!(!source.needs_key());
    push(&source, now, 2, false, 20);
    assert_eq!(id(&take(&mut consumer, now)), 2);
}

#[test]
fn expiry_mid_frame_discards_dependent_frames_and_resumes_at_idr() {
    let now = Instant::now();
    let source = MediaDatagrams::new(true);
    let mut consumer = reader(&source);
    push(&source, now, 1, true, 3000);
    assert_eq!(id(&take(&mut consumer, now)), 1);
    push(&source, now + Duration::from_millis(100), 2, false, 20);
    let expired = now + Duration::from_millis(250);
    assert!(
        consumer
            .poll_at(&kio::Waiter::noop(), 1000, expired)
            .is_pending()
    );
    assert!(source.needs_key());
    push(&source, expired, 3, true, 20);
    assert_eq!(id(&take(&mut consumer, expired)), 3);
    assert!(!source.needs_key());
}

#[test]
fn expired_whole_frame_still_leaves_a_gap() {
    let now = Instant::now();
    let source = MediaDatagrams::new(true);
    let mut consumer = reader(&source);
    push(&source, now, 1, true, 20);
    take(&mut consumer, now);
    assert!(
        !source
            .push(
                Bytes::from_static(b"expired"),
                now - Duration::from_secs(1),
                2,
                false
            )
            .unwrap()
    );
    push(&source, now, 3, false, 20);
    assert!(
        consumer
            .poll_at(&kio::Waiter::noop(), 1000, now)
            .is_pending()
    );
    push(&source, now, 4, true, 20);
    assert_eq!(id(&take(&mut consumer, now)), 4);
}

#[test]
fn newest_key_sheds_older_gops_and_reader_clones_are_independent() {
    let now = Instant::now();
    let source = MediaDatagrams::new(true);
    let mut slow = reader(&source);
    push(&source, now, 1, true, 2000);
    take(&mut slow, now);
    let mut fast = slow.clone_source();
    push(&source, now, 2, false, 20);
    push(&source, now, 3, true, 2000);
    let a = fast.poll_datagram(&kio::Waiter::noop(), 1000, None);
    let Poll::Ready(Ok(Some(a))) = a else {
        panic!("no key")
    };
    assert_eq!(id(&a), 3);
    assert_eq!(a.payload, take(&mut slow, now).payload);
    let b = take(&mut slow, now);
    assert_eq!(u16::from_be_bytes(b.payload[4..6].try_into().unwrap()), 1);
}

#[test]
fn bounded_queue_evicts_without_breaking_the_fast_reader() {
    let now = Instant::now();
    let source = MediaDatagrams::new(true);
    let mut slow = reader(&source);
    let mut fast = reader(&source);
    for i in 1..=40 {
        push(&source, now, i, i == 1, 20);
        assert_eq!(id(&take(&mut fast, now)), i as u32);
        assert!(source.state.read().frames.len() <= 16);
    }
    assert!(slow.poll_at(&kio::Waiter::noop(), 1000, now).is_pending());
    push(&source, now, 41, true, 20);
    assert_eq!(id(&take(&mut slow, now)), 41);
    assert_eq!(id(&take(&mut fast, now)), 41);
    for i in 42..=46 {
        push(&source, now, i, true, 256 * 1024);
        assert!(source.state.read().bytes <= 512 * 1024);
    }
    assert_eq!(id(&take(&mut slow, now)), 46);
}

#[test]
fn clear_drops_partial_frames_without_reusing_ids() {
    let now = Instant::now();
    let source = MediaDatagrams::new(true);
    let mut consumer = reader(&source);
    push(&source, now, 1, true, 2000);
    take(&mut consumer, now);
    source.clear();
    push(&source, now, 2, false, 20);
    assert!(
        consumer
            .poll_at(&kio::Waiter::noop(), 1000, now)
            .is_pending()
    );
    push(&source, now, 3, true, 20);
    assert_eq!(take(&mut consumer, now).timestamp.value(), 3 << 16);
}

#[test]
fn audio_expires_without_key_dependencies_and_mute_clears() {
    let now = Instant::now();
    let source = MediaDatagrams::new(false);
    let mut consumer = reader(&source);
    push(&source, now, 1, false, 20);
    push(&source, now + Duration::from_millis(50), 2, false, 20);
    let packet = take(&mut consumer, now + Duration::from_millis(120));
    assert_eq!(packet.timestamp.value(), 2);
    assert_eq!(packet.payload, Bytes::from(vec![2; 20]));
    for i in 3..=30 {
        push(&source, now, i, false, 1000);
    }
    assert_eq!(source.state.read().frames.len(), 8);
    source.clear();
    assert!(
        consumer
            .poll_at(&kio::Waiter::noop(), 1000, now)
            .is_pending()
    );
    push(&source, now, 31, false, 20);
    assert_eq!(take(&mut consumer, now).timestamp.value(), 31);
    assert!(!source.needs_key());
}

#[test]
fn audio_arrival_age_and_path_budget_are_enforced() {
    let source = MediaDatagrams::new(false);
    source
        .audio(AudioPacket {
            frame: frame::Frame::new(Timestamp::unscaled(1), Bytes::from_static(b"old")),
            captured: Instant::now() - Duration::from_millis(121),
        })
        .unwrap();
    assert!(source.state.read().frames.is_empty());
    let mut consumer = reader(&source);
    push(&source, Instant::now(), 2, false, 1000);
    assert!(matches!(
        consumer.poll_datagram(&kio::Waiter::noop(), 999, None),
        Poll::Ready(Err(_))
    ));
}

#[derive(Default)]
struct Wakes(AtomicUsize);
impl Wake for Wakes {
    fn wake(self: Arc<Self>) {
        self.0.fetch_add(1, Ordering::Relaxed);
    }
}

#[tokio::test]
async fn producer_wakes_live_readers_and_finish_cancels_pending_data() -> Result<()> {
    let source = MediaDatagrams::new(true);
    push(&source, Instant::now(), 1, true, 20);
    let mut live = source.subscribe();
    let wakes = Arc::new(Wakes::default());
    let waiter = kio::Waiter::new(Waker::from(wakes.clone()));
    assert!(live.poll_datagram(&waiter, 1000, None).is_pending()); // No old replay.
    push(&source, Instant::now(), 2, true, 20);
    assert!(wakes.0.load(Ordering::Relaxed) > 0);
    let Poll::Ready(Ok(Some(packet))) = live.poll_datagram(&waiter, 1000, None) else {
        panic!("not woken")
    };
    assert_eq!(id(&packet), 2);

    let broadcast = moq_net::broadcast::Producer::new(moq_net::broadcast::Info::default());
    let mut track = broadcast
        .create_datagrams("fixture", datagram::Info::default())
        .context("track")?;
    track.set_source(Arc::new(source.clone()))?;
    let mut consumer = track.consume();
    push(&source, Instant::now(), 3, true, 2000);
    assert!(consumer.recv().await?.is_some());
    track.finish();
    assert!(consumer.recv().await?.is_none());
    Ok(())
}

#[test]
fn video_rejects_small_path_budget_without_emitting_malformed_fragments() {
    let source = MediaDatagrams::new(true);
    let mut consumer = reader(&source);
    push(&source, Instant::now(), 1, true, 2000);
    assert!(matches!(
        consumer.poll_datagram(&kio::Waiter::noop(), 999, None),
        Poll::Ready(Err(_))
    ));
}

#[test]
fn repair_is_byte_identical_per_fragment_and_has_two_independent_limits() {
    let video = MediaDatagrams::configured(true, true);
    let mut reader = reader(&video);
    for key in [true, false] {
        push(&video, Instant::now(), if key { 1 } else { 2 }, key, 2000);
        let born = video.state.read().frames.back().unwrap().admitted;
        let a = take(&mut reader, born);
        let b = take(&mut reader, born);
        video.allow_repair(false);
        let count=video.repairs();
        assert!(reader.repair_at(a.timestamp.value(),1000,born).is_none());
        assert_eq!(video.repairs(),count);
        video.allow_repair(true);
        assert!(
            reader
                .repair_at(b.timestamp.value() + 1, 1000, born)
                .is_none(),
            "unsent fragment"
        );
        assert!(
            reader.repair_at(a.timestamp.value(), 999, born).is_none(),
            "small paths do not spend a retry"
        );
        for _ in 0..3 {
            assert_eq!(
                reader.repair_at(a.timestamp.value(), 1000, born).unwrap(),
                a
            );
        }
        assert!(reader.repair_at(a.timestamp.value(), 1000, born).is_none());
        assert_eq!(video.repairs(),count+3);
        assert_eq!(
            reader
                .repair_at(b.timestamp.value(), 1000, born + Duration::from_millis(199))
                .unwrap(),
            b
        );
        assert!(
            reader
                .repair_at(b.timestamp.value(), 1000, born + Duration::from_millis(200))
                .is_none()
        );
        assert_eq!(
            take(&mut reader, born).timestamp.value(),
            b.timestamp.value() + 1
        );
    }
}

#[test]
fn a_new_gop_or_clear_invalidates_repairs_before_the_next_fresh_poll() {
    let video = MediaDatagrams::configured(true, true);
    let mut r = reader(&video);
    push(&video, Instant::now(), 1, true, 20);
    let old = take(&mut r, Instant::now()).timestamp.value();
    push(&video, Instant::now(), 2, true, 20);
    assert!(r.repair_at(old, 1000, Instant::now()).is_none());
    let current = take(&mut r, Instant::now()).timestamp.value();
    video.clear();
    assert!(r.repair_at(current, 1000, Instant::now()).is_none());
    assert!(MediaDatagrams::new(true).options.repair.is_none());
    let audio = MediaDatagrams::configured(false, true);
    assert!(audio.options.repair.is_none());
    assert!(audio.options.fresh_rank > video.options.repair.unwrap().rank);
}

#[test]
fn rebuilding_one_fragment_uses_the_same_memory_for_large_and_small_frames() {
    let mut measurements = Vec::new();
    for (variant, size) in [("control", 2 * FRAGMENT_DATA), ("stress", 256 * 1024)] {
        let source = MediaDatagrams::configured(true, true);
        let mut reader = reader(&source);
        push(&source, Instant::now(), 1, true, size);
        let now = source.state.read().frames.back().unwrap().admitted;
        let (fresh, a) = measure(|| take(&mut reader, now));
        let (repair, b) = measure(|| {
            reader
                .repair_at(fresh.timestamp.value(), 1000, now)
                .unwrap()
        });
        assert_eq!(fresh, repair);
        assert_eq!(reader.retries.len(), 1);
        assert!(a <= 1100 && b < 1600);
        measurements.push((a, b));
        for (id, value) in [("allocation-16", b), ("allocation-17", a)] {
            println!(
                "UT_ALLOCATION {}",
                serde_json::json!({"id":id,"variant":variant,
                "test":"media_datagrams::tests::rebuilding_one_fragment_uses_the_same_memory_for_large_and_small_frames",
                "demand":1,"sizing":size,"metric":"bytes","observed":value,"status":"completed"})
            );
        }
    }
    assert_eq!(measurements[0], measurements[1]);
}
