#!/usr/bin/env python3
"""Check TV ShellAgent without requiring an installed Phone Control App.

Default checks preserve the foreground page. Optional --exercise-package uses
an observed safe test app for input checks and returns HOME afterwards.
"""
import argparse
import json
import time
import urllib.error
import urllib.request
import uuid


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", required=True)
    parser.add_argument("--exercise-package", help="Safe installed test app; changes the foreground")
    parser.add_argument("--home-package", help="Expected launcher after optional input checks")
    args = parser.parse_args()
    base = args.base_url.rstrip("/")

    def api(path, body=None, expected=200):
        request = urllib.request.Request(base + "/api/v1/" + path,
            data=None if body is None else json.dumps(body, ensure_ascii=False).encode(),
            headers={"Content-Type": "application/json"})
        try:
            response = urllib.request.urlopen(request, timeout=12)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            assert response.headers.get("Connection", "").lower() == "close"
            value = json.load(response)
            assert response.status == expected, (path, response.status, value)
            return value

    def action(kind, expected=202, **body):
        return api("actions/" + kind, {"requestId": str(uuid.uuid4()), **body}, expected)

    def wait(**condition):
        return api("ui/wait", {"timeoutMs": 5000, **condition})["ui"]

    status = api("status")
    assert status["controlBackend"] == "adb_shell" and status["controlConnected"]
    assert status["deviceType"] == "tv" and status["capabilities"]["nativeKeyInjection"]
    assert status["capture"]["available"] and status["capture"]["mode"] == "on_demand"
    with urllib.request.urlopen(base + "/api/v1/guide", timeout=12) as response:
        guide = response.read().decode()
    assert '"controlBackend": "adb_shell"' in guide
    assert '"packageName": "site.gwghome.aicontrol"' in guide
    for path, expected in (("/", b"<!doctype html"), ("/app.css", b":root"),
                           ("/app.js", b"const "), ("/api/v1/openapi.yaml", b"openapi:")):
        with urllib.request.urlopen(base + path, timeout=12) as response:
            assert expected in response.read(), path
    catalog = api("apps")
    assert catalog["total"] > 0 and catalog["apps"]
    ui = api("ui")
    wait(packageName=ui["packageName"])
    before = api("screen/latest")["frameId"]
    with urllib.request.urlopen(base + "/api/v1/screen/latest.jpg", timeout=12) as image:
        assert image.read().startswith(b"\xff\xd8") and image.headers.get("X-Frame-Metadata")
    deadline = time.monotonic() + 4
    while api("screen/latest")["frameId"] == before and time.monotonic() < deadline:
        time.sleep(0.2)
    assert api("screen/latest")["frameId"] != before
    print("PASS shell status, project identity, assets, apps, UI/wait and on-demand capture", flush=True)
    if not args.exercise_package:
        return

    package = args.exercise_package
    assert any(app["packageName"] == package for app in catalog["apps"]), package
    action("launch", packageName=package)
    ui = wait(packageName=package)
    targets = [node for node in ui["nodes"] if node["focusable"] and node["enabled"]]
    assert targets, "Test app must expose a focusable control"
    target = next((node for node in targets if node["focused"]), targets[0])
    selector = ({"resourceId": target["resourceId"]} if target.get("resourceId")
                else {"text": target["text"]} if target.get("text")
                else {"className": target["className"]})
    selector["bounds"] = target["bounds"]
    action("node", expected=200, packageName=package, action="FOCUS", selector=selector)
    wait(packageName=package, node={**selector, "focused": True})
    request = {"requestId": str(uuid.uuid4()), "packageName": package, "direction": "DOWN"}
    first = api("actions/focus", request, 202)
    assert api("actions/focus", request, 202) == first
    print("PASS app launch, node focus; DPAD submitted and requestId replay returned cached result "
          "(page effect requires separate observation)", flush=True)

    def gesture(kind, **body):
        return action(kind, frameId=api("screen/latest")["frameId"], **body)

    gesture("tap", point={"x": 0.01, "y": 0.01})
    gesture("swipe", **{"from": {"x": 0.01, "y": 0.01},
                       "to": {"x": 0.02, "y": 0.01}, "durationMs": 200})
    drag_id = str(uuid.uuid4())

    def drag(phase, point=None, **extra):
        body = {"dragId": drag_id, "phase": phase, **extra}
        if point is not None:
            body.update(frameId=api("screen/latest")["frameId"], point=point)
        return action("drag", **body)

    drag("start", {"x": 0.01, "y": 0.01})
    assert api("drag")["active"]
    assert action("global", expected=409, action="HOME")["code"] == "drag_in_progress"
    drag("move", {"x": 0.02, "y": 0.01}, durationMs=200)
    with urllib.request.urlopen(base + "/api/v1/screen/latest.jpg", timeout=12) as image:
        assert image.read().startswith(b"\xff\xd8")
    drag("end")
    assert not api("drag")["active"]
    drag("start", {"x": 0.01, "y": 0.01})
    deadline = time.monotonic() + 34
    while api("drag")["active"] and time.monotonic() < deadline:
        time.sleep(0.5)
    assert not api("drag")["active"]
    print("PASS tap/swipe/drag, action exclusion, capture while held and idle release", flush=True)
    action("global", action="BACK")
    before = api("screen/latest")["frameId"]
    action("global", action="HOME")
    if args.home_package:
        wait(packageName=args.home_package)
    status = api("status")
    assert status["controlConnected"] and status["capture"]["available"]
    deadline = time.monotonic() + 4
    while api("screen/latest")["frameId"] == before and time.monotonic() < deadline:
        time.sleep(0.2)
    assert api("screen/latest")["frameId"] != before, "Capture stopped updating after HOME"
    print("PASS BACK/HOME; HTTP and capture survive", flush=True)


if __name__ == "__main__":
    main()
