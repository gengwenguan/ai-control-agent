use super::*;

#[test]
fn accepts_catalogs_without_a_drag_move_track() -> Result<()> {
    let control: ControlCatalog = serde_json::from_value(serde_json::json!({
        "controlSessionId": "peer",
        "commandsNamespace": "ai-control/fixture/control/peer",
        "commandsTrack": "commands",
        "resultsTrack": "results",
        "videoFeedbackTrack": "video-feedback",
    }))?;
    assert!(control.drag_move_track.is_none());
    assert!(!control.drag_move_action_anchor);
    Ok(())
}

fn fixture() -> Result<(
    moq_net::origin::Producer,
    moq_net::origin::Route,
    track::Producer,
)> {
    let origin = moq_tokio::origin::spawn();
    let route = origin.route("commands-fixture", Default::default())?;
    let commands = route
        .broadcast()
        .create_track(COMMANDS, track::Info::default().with_max_age(MAX_WAIT))
        .context("create commands track")?;
    Ok((origin, route, commands))
}

fn ping(group: u64, seq: u64) -> frame::Frame {
    frame::Frame::new(
        Timestamp::unscaled(group),
        serde_json::json!({
            "controlSessionId": "peer", "instanceId": "fixture", "seq": seq, "type": "ping",
        })
        .to_string(),
    )
}

fn ordered(commands: &track::Producer) -> track::Ordered {
    commands
        .subscribe(track::Subscription::default().with_ranges([
            track::Range::from(track::Start::Time(1)).with_order(track::Order::Ascending),
        ]))
        .ordered()
}

#[tokio::test]
async fn complete_startup_commands_advance_before_group_end_and_after_reset() -> Result<()> {
    let (origin, _route, mut commands) = fixture()?;
    let first = commands.append_group(ping(1, 1))?;
    let second = commands.append_group(ping(2, 2))?;
    let (sender, mut received) = mpsc::channel(8);
    let receiver =
        tokio::spawn(async move { receive_commands(&origin, "commands-fixture", sender).await });
    // Both groups precede subscription and remain open. Their messages
    // must be delivered without waiting for either writer to finish.
    for expected in 1..=2 {
        assert_eq!(
            tokio::time::timeout(Duration::from_millis(250), received.recv())
                .await?
                .context("receiver stopped")?
                .seq,
            expected
        );
    }
    first.abort();
    commands.write_frame(ping(3, 3))?;
    assert_eq!(
        tokio::time::timeout(Duration::from_millis(250), received.recv())
            .await?
            .context("reset closed commands")?
            .seq,
        3
    );
    assert!(!receiver.is_finished());
    second.finish()?;
    receiver.abort();
    Ok(())
}

#[tokio::test]
async fn group_end_does_not_cancel_the_next_partial_command() -> Result<()> {
    use std::future::{Future, poll_fn};
    use std::task::Poll;

    let (origin, _route, mut commands) = fixture()?;
    let first = commands.append_group(ping(1, 1))?;
    let payload = ping(2, 2).payload;
    let mut second = commands.append_frame(frame::Info {
        timestamp: Timestamp::unscaled(2),
        size: payload.len() as u64,
    })?;
    let (sender, mut received) = mpsc::channel(8);
    let receiver = receive_commands(&origin, "commands-fixture", sender);
    tokio::pin!(receiver);
    let command = tokio::select! {
        result = &mut receiver => bail!("receiver closed before command 1: {result:?}"),
        message = received.recv() => message.context("missing command 1")?,
    };
    assert_eq!(command.seq, 1);
    // The receiver delivers command 1, takes group 2, then parks on its
    // incomplete payload. Poll it explicitly so this ordering is deterministic.
    assert!(
        poll_fn(|cx| Poll::Ready(receiver.as_mut().poll(cx)))
            .await
            .is_pending()
    );
    tokio::task::yield_now().await;
    first.finish()?;
    tokio::task::yield_now().await;
    assert!(
        poll_fn(|cx| Poll::Ready(receiver.as_mut().poll(cx)))
            .await
            .is_pending()
    );
    second.write(payload)?;
    second.finish()?.finish()?;
    commands.write_frame(ping(3, 3))?;
    assert!(
        poll_fn(|cx| Poll::Ready(receiver.as_mut().poll(cx)))
            .await
            .is_pending(),
        "a preceding FIN discarded the pending command"
    );
    assert_eq!(received.try_recv().context("missing command 2")?.seq, 2);
    assert_eq!(received.try_recv().context("missing command 3")?.seq, 3);
    Ok(())
}

#[tokio::test]
async fn extra_object_closes_receiver_without_queuing_it() -> Result<()> {
    let (origin, _route, commands) = fixture()?;
    let mut group = commands.append_group(ping(1, 1))?;
    let (sender, mut received) = mpsc::channel(8);
    let receiver =
        tokio::spawn(async move { receive_commands(&origin, "commands-fixture", sender).await });
    assert_eq!(
        tokio::time::timeout(Duration::from_millis(250), received.recv())
            .await?
            .context("receiver stopped")?
            .seq,
        1
    );
    group.write_frame(ping(1, 2))?;
    let error = tokio::time::timeout(Duration::from_millis(250), receiver)
        .await??
        .err()
        .context("extra object accepted")?;
    assert!(matches!(
        error.downcast_ref::<CloseReason>(),
        Some(CloseReason::InvalidCommand)
    ));
    assert!(received.recv().await.is_none());
    Ok(())
}

#[tokio::test]
async fn never_read_an_action_past_a_missing_command_group() -> Result<()> {
    let (_origin, _route, mut commands) = fixture()?;
    let mut reader = ordered(&commands);
    commands.write_frame(ping(1, 1))?;
    commands.write_frame(ping(3, 3))?;
    let (command, group) = next_command(&mut reader, 1).await?;
    assert_eq!(command.seq, 1);
    check_command_end(group).await?;
    let error = next_command(&mut reader, 2)
        .await
        .err()
        .context("gap accepted")?;
    assert_eq!(format!("{error:#}"), "expected=2 group=3: CommandGap");
    Ok(())
}

#[tokio::test]
async fn duplicate_message_sequence_is_rejected() -> Result<()> {
    let (_origin, _route, mut commands) = fixture()?;
    let mut reader = ordered(&commands);
    commands.write_frame(ping(1, 1))?;
    commands.write_frame(ping(2, 1))?;
    let (_, group) = next_command(&mut reader, 1).await?;
    check_command_end(group).await?;
    let error = next_command(&mut reader, 2)
        .await
        .err()
        .context("duplicate accepted")?;
    assert!(matches!(
        error.downcast_ref::<CloseReason>(),
        Some(CloseReason::CommandGap)
    ));
    assert_eq!(format!("{error:#}"), "expected=2 group=2 seq=1: CommandGap");
    Ok(())
}

#[tokio::test]
async fn malformed_and_oversize_messages_are_rejected() -> Result<()> {
    for payload in [
        Bytes::from_static(b"{"),
        Bytes::from(vec![b' '; MAX_MESSAGE + 1]),
    ] {
        let (_origin, _route, mut commands) = fixture()?;
        let mut reader = ordered(&commands);
        commands.write_frame(frame::Frame::new(Timestamp::unscaled(1), payload))?;
        let error = next_command(&mut reader, 1)
            .await
            .err()
            .context("invalid message accepted")?;
        assert!(matches!(
            error.downcast_ref::<CloseReason>(),
            Some(CloseReason::InvalidCommand)
        ));
    }
    Ok(())
}

#[tokio::test]
async fn unfinished_group_checks_are_bounded() -> Result<()> {
    let (origin, _route, commands) = fixture()?;
    let groups = (1..=MAX_COMMAND_ENDS as u64 + 1)
        .map(|seq| commands.append_group(ping(seq, seq)))
        .collect::<Result<Vec<_>, _>>()?;
    let (sender, mut received) = mpsc::channel(MAX_COMMAND_ENDS + 1);
    let error = tokio::time::timeout(
        Duration::from_secs(1),
        receive_commands(&origin, "commands-fixture", sender),
    )
    .await?
    .err()
    .context("unfinished checks were unbounded")?;
    assert!(matches!(
        error.downcast_ref::<CloseReason>(),
        Some(CloseReason::InvalidCommand)
    ));
    for expected in 1..=MAX_COMMAND_ENDS as u64 {
        assert_eq!(
            received.recv().await.context("missing valid command")?.seq,
            expected
        );
    }
    assert!(received.recv().await.is_none());
    drop(groups);
    Ok(())
}

#[tokio::test]
async fn a_full_command_queue_waits_and_delivers_each_message_once() -> Result<()> {
    let (origin, _route, mut commands) = fixture()?;
    for seq in 1..=3 {
        commands.write_frame(ping(seq, seq))?;
    }
    let (sender, mut received) = mpsc::channel(1);
    let capacity = sender.clone();
    let receiver =
        tokio::spawn(async move { receive_commands(&origin, "commands-fixture", sender).await });
    tokio::time::timeout(Duration::from_millis(250), async {
        while capacity.capacity() != 0 {
            tokio::task::yield_now().await;
        }
    })
    .await?;
    tokio::task::yield_now().await;
    assert!(
        !receiver.is_finished(),
        "a full queue closed the command receiver"
    );
    for expected in 1..=3 {
        assert_eq!(
            tokio::time::timeout(Duration::from_millis(250), received.recv())
                .await?
                .context("receiver stopped under backpressure")?
                .seq,
            expected
        );
    }
    assert!(received.try_recv().is_err(), "a command was replayed");
    assert!(!receiver.is_finished());
    receiver.abort();
    Ok(())
}

#[test]
fn closing_preserves_error_chain_and_video_progress() -> Result<()> {
    let (reason, detail) = close_failure(
        Err(anyhow::Error::new(CloseReason::CommandGap).context("expected=2 group=3")),
        CloseReason::InvalidCommand,
    );
    let event = serde_json::to_value(Event::Closed {
        id: "peer".into(),
        reason,
        detail,
        video: Some(Video::default().progress()),
    })?;
    assert_eq!(
        event,
        serde_json::json!({
            "type": "closed", "id": "peer", "reason": "command_gap",
            "detail": "expected=2 group=3: CommandGap",
            "video": {"lastSent": null, "consumed": null, "pending": 0, "progressWaitMs": null},
        })
    );
    Ok(())
}
