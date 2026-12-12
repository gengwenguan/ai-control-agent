use super::*;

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
async fn datagrams_reassemble_the_largest_access_unit_across_batches() -> Result<()> {
    let mut publication = Publication::new("video-fixture", None, false)?;
    let broadcast = moq_net::broadcast::Producer::new(moq_net::broadcast::Info::default());
    let mut track = broadcast
        .create_datagrams("fixture", datagram::Info::default())
        .context("missing fixture track")?;
    let mut reader = track.consume();
    let mut writer = VideoDatagrams::default();
    assert!(!writer.start(&mut publication, unit(1_000_000, false)?)?);
    assert!(writer.deadline().is_none());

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
    while writer.deadline().is_some() {
        assert!(writer.send_batch(&mut track)?);
        for _ in 0..(267 - index).min(12) {
            let packet = tokio::time::timeout(Duration::from_secs(1), reader.recv())
                .await??
                .context("missing fragment")?;
            let mut header = [0u8; 17];
            header[..4].copy_from_slice(&2u32.to_be_bytes());
            header[4..6].copy_from_slice(&index.to_be_bytes());
            header[6..8].copy_from_slice(&267u16.to_be_bytes());
            header[8] = 1;
            header[9..].copy_from_slice(&1_033_333u64.to_be_bytes());
            assert_eq!(&packet.payload[..17], &header);
            assert_eq!(packet.timestamp.value(), (2 << 16) | u64::from(index));
            assert!(packet.payload.len() <= 1000);
            rebuilt.extend_from_slice(&packet.payload[17..]);
            index += 1;
        }
    }
    assert_eq!(index, 267);
    assert_eq!(rebuilt, original);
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
