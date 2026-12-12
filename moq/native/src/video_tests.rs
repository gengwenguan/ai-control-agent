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
