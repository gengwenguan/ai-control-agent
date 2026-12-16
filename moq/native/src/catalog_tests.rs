use super::*;
use serde_json::{Value, json};

#[tokio::test]
async fn room_catalog_pairs_transports_before_capture_and_keeps_bindings_when_profile_arrives() {
    let mut publication = Publication::new(
        "remote/room/device",
        Some(ControlCatalog {
            control_session_id: "ctl".into(),
            commands_namespace: "remote/room/control/ctl".into(),
            commands_track: "commands".into(),
            results_track: "results".into(),
            video_feedback_track: "feedback".into(),
            drag_move_track: None,
            drag_move_action_anchor: false,
            media_switch: false,
            snapshot_track: None,
            actions: None,
            video_clock: None,
        }),
        true,
    )
    .unwrap();
    let broadcast = publication._route.broadcast().consume();
    let mut catalog = broadcast
        .track("catalog")
        .unwrap()
        .subscribe(None)
        .await
        .unwrap()
        .ordered();
    async fn next(reader: &mut track::Ordered) -> Value {
        let mut group = match tokio::time::timeout(Duration::from_secs(2), reader.next_item())
            .await
            .unwrap()
            .unwrap()
        {
            Some(track::Item::Group(group)) => group,
            _ => panic!("missing Catalog group"),
        };
        serde_json::from_slice(&group.read_frame().await.unwrap().unwrap().payload).unwrap()
    }
    let initial = next(&mut catalog).await;
    assert_eq!(
        initial["media"],
        json!([
            {"name":"video","sourceId":"screen","transport":"stream","primary":true},
            {"name":"video-datagram","sourceId":"screen","transport":"datagram","primary":true},
            {"name":"audio","sourceId":"device-audio","transport":"stream","primary":true},
            {"name":"audio-datagram","sourceId":"device-audio","transport":"datagram","primary":true}
        ])
    );
    assert!(initial["tracks"][0].get("codec").is_none());
    assert!(!publication.video.demand().wanted());
    publication
        .configure_video(VideoConfig {
            codec: "avc1.42c00a".into(),
            width: 1280,
            height: 720,
        })
        .unwrap();
    let updated = next(&mut catalog).await;
    assert_eq!(updated["media"], initial["media"]);
    assert_eq!(updated["tracks"][0]["codec"], "avc1.42c00a");
    assert_eq!(updated["tracks"][1]["width"], 1280);
}
