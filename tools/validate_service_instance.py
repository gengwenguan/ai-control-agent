#!/usr/bin/env python3
"""Read runtime health and verify stale-instance actions are rejected without input."""
import argparse
import json
import time
import urllib.error
import urllib.request
import uuid


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", required=True)
    parser.add_argument("--old-instance", help="Also test an observed instance from before service restart")
    args = parser.parse_args()
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    def api(path, body=None, code=200):
        request = urllib.request.Request(args.base_url.rstrip("/") + "/api/v1/" + path,
                                         data=None if body is None else json.dumps(body).encode(),
                                         headers={"Content-Type": "application/json"})
        try:
            response = opener.open(request, timeout=12)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            assert response.status == code, (path, response.status)
            value = json.load(response)
            return value, dict(response.headers)

    status, headers = api("status")
    current = status["instanceId"]
    assert headers["X-Control-Instance-Id"] == current
    assert status["controlConnected"] and status["capture"]["projectionActive"]
    assert isinstance(status["capture"]["frameAgeMs"], int)
    assert status["capture"]["lastSuccessAt"] and status["capture"]["lastError"] is None
    frame, headers = api("screen/latest")
    assert frame["instanceId"] == current and headers["X-Control-Instance-Id"] == current
    with opener.open(args.base_url.rstrip("/") + "/api/v1/screen/latest.jpg", timeout=12) as image:
        etag = image.headers["ETag"]
        assert current in etag and image.headers["X-Control-Instance-Id"] == current
        assert image.read().startswith(b"\xff\xd8")
    wrong = args.old_instance or str(uuid.uuid4())
    assert wrong != current, "Service did not restart"
    actions = ["tap", "swipe", "drag", "global", "focus", "node", "text", "launch", "unlock", "volume"]
    for action in actions:
        result, headers = api("actions/" + action, {"requestId": str(uuid.uuid4()),
                                                   "instanceId": wrong}, code=409)
        assert result["code"] == "service_restarted" and headers["X-Control-Instance-Id"] == current
    # Backward compatibility: missing instanceId still reaches ordinary validation.
    result, _ = api("actions/tap", {"requestId": str(uuid.uuid4())}, code=400)
    assert result["code"] != "service_restarted"
    time.sleep(1)
    latest, _ = api("screen/latest")
    assert latest["instanceId"] == current and latest["frameId"] != frame["frameId"]
    print(json.dumps({"ok": True, "instanceId": current, "rejected_actions": len(actions),
                      "frame_age_ms": status["capture"]["frameAgeMs"],
                      "checks": ["runtime and frame instance match", "ETag includes instance",
                                 "old instance rejected before action validation", "legacy client accepted",
                                 "continuous capture"]}, ensure_ascii=False))


if __name__ == "__main__":
    main()
