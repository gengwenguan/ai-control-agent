use super::*;

#[test]
fn relay_actions_accept_only_exact_supported_paths() {
    for path in [
        "/api/v1/actions/tap",
        "/api/v1/actions/swipe",
        "/api/v1/actions/global",
        "/api/v1/actions/drag",
    ] {
        assert!(supported_action(path));
    }
    for path in [
        "tap",
        "/actions/swipe",
        "/api/v1/actions/unlock",
        "/api/v1/actions/global/",
        "/api/v1/actions/tap?x=1",
        "/api/v1/actions/../global",
    ] {
        assert!(!supported_action(path), "{path}");
    }
}

#[tokio::test]
async fn hub_publishes_datagrams_on_demand_and_keeps_reliable_viewers_active() -> Result<()> {
    let control: ControlCatalog = serde_json::from_value(serde_json::json!({
        "controlSessionId":"peer","commandsNamespace":"room/control","commandsTrack":"commands",
        "resultsTrack":"results","videoFeedbackTrack":"","snapshotTrack":"screenshots"
    }))?;
    let mut publication = Publication::new("room/device", Some(control), true)?;
    assert!(publication.video_datagrams.is_some() && publication.audio_datagrams.is_some());
    assert!(
        publication.datagram_video.options.repair.is_none(),
        "Hub upstream repair is not enabled implicitly"
    );
    let video = publication.video.clone();
    let video_packets = publication.video_datagrams.as_ref().unwrap().clone();
    let audio_packets = publication.audio_datagrams.as_ref().unwrap().clone();
    let broadcast = moq_broadcast::Producer::new(Default::default());
    let mut commands = broadcast
        .create_track("commands", track::Info::default())
        .unwrap();
    let ordered = commands
        .subscribe(track::Subscription::default().with_ranges([
            track::Range::from(track::Start::Time(1)).with_order(track::Order::Ascending),
        ]))
        .ordered();
    let (state, events) = Shared::new();
    let shared = state.clone();
    let worker = tokio::spawn(async move {
        run_control(&mut publication, ordered, None, "peer", "phone", &shared).await
    });
    async fn video_event(events: &flume::Receiver<Event>, expected: bool) -> Result<()> {
        tokio::time::timeout(Duration::from_secs(2), async {
            loop {
                if let Event::Video { active, .. } = events.recv_async().await? {
                    assert_eq!(active, expected);
                    return Ok::<_, anyhow::Error>(());
                }
            }
        })
        .await?
    }
    let mut packets = video_packets.consume();
    video_event(&events, true).await?;
    state
        .peers
        .lock()
        .unwrap()
        .get("peer")
        .unwrap()
        .reply
        .try_send(Reply::AllowVideo)?;
    tokio::task::yield_now().await;
    let mut header = serde_json::to_vec(&serde_json::json!({
        "version":1,"generation":"1","screenEpoch":"1","timestampUs":"1000000",
        "codec":"avc1.42c00a","width":32,"height":32,"keyFrame":true,
    }))?;
    let mut bytes = (header.len() as u32).to_be_bytes().to_vec();
    bytes.append(&mut header);
    bytes.resize(3000, 0x55);
    state
        .video
        .send(AccessUnit::parse(bytes.into())?)
        .map_err(|_| anyhow::anyhow!("no capture subscriber"))?;
    let first = tokio::time::timeout(Duration::from_secs(2), packets.recv())
        .await??
        .context("missing fragment")?;
    assert_eq!(first.payload.len(), 1000);
    assert_eq!(&first.payload[4..9], &[0, 0, 0, 4, 1]);
    let reliable = video.subscribe(None);
    tokio::task::yield_now().await;
    drop(packets);
    tokio::task::yield_now().await;
    assert!(!worker.is_finished());
    while let Ok(event) = events.try_recv() {
        assert!(!matches!(event, Event::Video { active: false, .. }));
    }
    drop(reliable);
    video_event(&events, false).await?;
    let audio = audio_packets.consume();
    let wanted = tokio::time::timeout(Duration::from_secs(2), async {
        loop {
            if let Event::Audio { active, .. } = events.recv_async().await? {
                return Ok::<_, anyhow::Error>(active);
            }
        }
    })
    .await??;
    assert!(wanted);
    drop(audio);
    commands.write_frame(frame::Frame::new(
        Timestamp::unscaled(1),
        serde_json::json!({
            "type":"requestVideoKey","seq":1,"instanceId":"phone","controlSessionId":"peer"
        })
        .to_string(),
    ))?;
    tokio::task::yield_now().await;
    assert!(
        !worker.is_finished(),
        "idle key request should not close a Hub connection"
    );
    worker.abort();
    Ok(())
}
