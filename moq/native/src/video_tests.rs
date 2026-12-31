use super::*;
use moq_net::datagram;
use std::sync::Arc;

fn unit(timestamp: u64, key: bool) -> Result<AccessUnit> {
    let header = serde_json::json!({
        "version": 1, "generation": "1", "screenEpoch": "1",
        "timestampUs": timestamp.to_string(), "codec": "avc1.42c01e",
        "width": 640, "height": 360, "keyFrame": key,
    })
    .to_string();
    let mut packet = (header.len() as u32).to_be_bytes().to_vec();
    packet.extend_from_slice(header.as_bytes());
    packet.extend_from_slice(&[0, 0, 0, 1, if key { 0x65 } else { 0x41 }]);
    AccessUnit::parse(packet.into())
}

#[tokio::test]
async fn enqueue_retains_one_au_without_eager_fragment_allocation() -> Result<()> {
    for (variant, size) in [("control", 1966), ("stress", 256 * 1024)] {
        let mut publication = Publication::new("allocation-fixture", None, false)?;
        let template = unit(1, true)?;
        publication.configure_video(template.config())?;
        let mut packet = template.bytes.to_vec();
        packet.resize(size, 0x65);
        let frame = AccessUnit::parse(packet.into())?;
        let mut writer = VideoDatagrams::new(MediaDatagrams::new(true));
        let demand = 1;
        let sizing = frame.bytes.len();
        let (result, observed) =
            crate::media_datagrams::tests::measure(|| writer.start(&mut publication, frame));
        assert!(result?);
        println!(
            "UT_ALLOCATION {}",
            serde_json::json!({
                "id": "allocation-26", "variant": variant,
                "test": "video::tests::enqueue_retains_one_au_without_eager_fragment_allocation",
                "demand": demand, "sizing": sizing, "metric": "bytes",
                "observed": observed, "status": "completed",
            })
        );
        assert!(observed < 1024, "enqueue copied/split an AU: {observed}");
    }
    Ok(())
}

#[tokio::test]
async fn datagrams_reassemble_the_largest_access_unit_on_demand() -> Result<()> {
    let mut publication = Publication::new("video-fixture", None, false)?;
    let broadcast = moq_net::broadcast::Producer::new(moq_net::broadcast::Info::default());
    let mut track = broadcast
        .create_datagrams("fixture", datagram::Info::default())
        .context("missing fixture track")?;
    let source = MediaDatagrams::new(true);
    track.set_source(Arc::new(source.clone()))?;
    let mut reader = track.consume();
    let mut writer = VideoDatagrams::new(source);
    assert!(!writer.start(&mut publication, unit(1_000_000, false)?)?);

    let key = unit(1_033_333, true)?;
    let mut original = key.bytes.to_vec();
    original.resize(MAX_PACKET, 0x8a);
    assert!(writer.start(
        &mut publication,
        AccessUnit::parse(original.clone().into())?
    )?);
    let mut rebuilt = Vec::new();
    let mut index = 0u16;
    // 256 KiB split into chunks of at most 983 bytes yields 267 fragments.
    while index < 267 {
        let packet = tokio::time::timeout(Duration::from_secs(1), reader.recv())
            .await??
            .context("missing fragment")?;
        let mut header = [0u8; 17];
        header[..4].copy_from_slice(&1u32.to_be_bytes());
        header[4..6].copy_from_slice(&index.to_be_bytes());
        header[6..8].copy_from_slice(&267u16.to_be_bytes());
        header[8] = 1;
        header[9..].copy_from_slice(&1_033_333u64.to_be_bytes());
        assert_eq!(&packet.payload[..17], &header);
        assert_eq!(packet.timestamp.value(), (1 << 16) | u64::from(index));
        assert!(packet.payload.len() <= 1000);
        rebuilt.extend_from_slice(&packet.payload[17..]);
        index += 1;
    }
    assert_eq!(index, 267);
    assert_eq!(rebuilt, original);
    Ok(())
}

#[tokio::test]
async fn datagrams_epoch_change_and_clear_require_a_new_key() -> Result<()> {
    let source = MediaDatagrams::new(true);
    let mut writer = VideoDatagrams::new(source.clone());
    let mut publication = Publication::new("epoch-fixture", None, false)?;
    assert!(writer.start(&mut publication, unit(1, true)?)?);
    let mut changed = unit(2, false)?;
    changed.header.screen_epoch = "2".into();
    assert!(!writer.start(&mut publication, changed)?);
    assert!(!writer.start(&mut publication, unit(3, false)?)?);
    assert!(writer.start(&mut publication, unit(4, true)?)?);
    writer.clear();
    assert!(!writer.start(&mut publication, unit(5, false)?)?);
    assert!(writer.start(&mut publication, unit(6, true)?)?);
    Ok(())
}

#[tokio::test]
async fn delayed_consumer_drains_intact_gop_before_a_new_idr() -> Result<()> {
    let mut publication = Publication::new("video-fixture", None, false)?;
    let mut reader = publication
        .video
        .subscribe(track::Subscription::default())
        .ordered();
    let mut video = Video::default();
    let key = unit(1_000_000, true)?;
    let delta = unit(1_033_333, false)?;
    assert!(!video.on_frame(&mut publication, key.clone())?);
    assert!(!video.on_frame(&mut publication, delta.clone())?);

    // The viewer has not consumed the GOP yet. Advance only its oldest
    // credit's age, without sleeping or expiring the fixture's cache.
    video.pending.front_mut().context("missing credit")?.1 =
        Instant::now() - Duration::from_millis(351);
    assert!(!video.on_frame(&mut publication, unit(1_400_000, false)?)?);
    assert!(!video.on_frame(&mut publication, unit(1_433_333, true)?)?);
    let mut group = reader.next_group().await?.context("missing delayed GOP")?;
    assert_eq!(
        group.read_frame().await?.context("missing IDR")?.payload,
        key.bytes
    );
    assert_eq!(
        group.read_frame().await?.context("missing delta")?.payload,
        delta.bytes
    );
    assert!(group.read_frame().await?.is_none());
    assert!(!video.stalled());

    video.acknowledge(1_033_333)?;
    assert!(video.on_frame(&mut publication, unit(1_466_666, false)?)?);
    let replacement = unit(1_500_000, true)?;
    assert!(!video.on_frame(&mut publication, replacement.clone())?);
    let mut group = reader.next_group().await?.context("missing replacement")?;
    assert_eq!(group.start, 1_500_000);
    assert_eq!(
        group
            .read_frame()
            .await?
            .context("missing replacement IDR")?
            .payload,
        replacement.bytes
    );
    Ok(())
}

#[test]
fn parses_screen_v1_cross_repo_golden_envelope() -> Result<()> {
    let header = r#"{"version":1,"generation":"1","screenEpoch":"7","timestampUs":"1033333","codec":"avc1.42c00a","width":32,"height":32,"keyFrame":true}"#;
    let mut raw = (header.len() as u32).to_be_bytes().to_vec();
    raw.extend_from_slice(header.as_bytes());
    raw.extend_from_slice(&[0x00, 0x00, 0x00, 0x01, 0x65, 0x88]);
    let parsed = AccessUnit::parse(Bytes::from(raw))?;
    assert!(parsed.key_frame());
    assert_eq!(parsed.timestamp_us(), 1_033_333);
    assert_eq!(parsed.header.screen_epoch, "7");
    assert_eq!(parsed.header.codec, "avc1.42c00a");
    assert_eq!((parsed.header.width, parsed.header.height), (32, 32));
    Ok(())
}

#[tokio::test]
async fn group_stays_open_past_2s_gop_and_cuts_after_lifetime() -> Result<()> {
    let mut publication = Publication::new("video-gop-fixture", None, false)?;
    let mut video = Video::default();
    assert!(!video.on_frame(&mut publication, unit(1_000_000, true)?)?);
    assert!(!video.on_frame(&mut publication, unit(1_033_333, false)?)?);

    // Simulate a GOP open for 2.5s (> 2s I-frame interval): must not cut mid-GOP.
    video.current.as_mut().context("missing GOP")?.opened =
        Instant::now() - Duration::from_millis(2500);
    assert!(!video.on_frame(&mut publication, unit(1_066_666, false)?)?);
    assert!(video.current.is_some());

    // Once open past GROUP_LIFETIME (4.5s), cut cleanly and ask for a new IDR.
    video.current.as_mut().context("missing GOP")?.opened =
        Instant::now() - Duration::from_millis(4600);
    assert!(video.on_frame(&mut publication, unit(1_100_000, false)?)?);
    assert!(video.current.is_none());
    Ok(())
}
