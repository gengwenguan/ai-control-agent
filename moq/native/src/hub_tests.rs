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
