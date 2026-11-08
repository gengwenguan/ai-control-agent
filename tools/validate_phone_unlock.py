#!/usr/bin/env python3
"""Validate phone unlock via HTTP; ADB only arranges sleep/lock test conditions.

Wakes and returns the test phone to HOME. Never changes lock credentials.
"""
import argparse
import json
import subprocess
import time
import urllib.error
import urllib.request
import uuid


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", required=True)
    parser.add_argument("--device", required=True)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--check-miui-permission", action="store_true",
                        help="Also deny/restore MIUI lockscreen-display permission on the test phone")
    args = parser.parse_args()
    base = args.base_url.rstrip("/") + "/api/v1/"

    def adb(*command):
        return subprocess.check_output([args.adb, "-s", args.device, *command], text=True)

    def api(path, body=None, expected=200):
        request = urllib.request.Request(base + path,
            data=None if body is None else json.dumps(body).encode(),
            headers={"Content-Type": "application/json"})
        try:
            response = urllib.request.urlopen(request, timeout=15)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            payload = json.load(response)
            assert response.status == expected, (path, response.status, payload)
            assert response.headers.get("Connection", "").lower() == "close"
            return payload

    def until(condition, seconds=5):
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            if condition():
                return
            time.sleep(0.15)
        raise AssertionError("Device condition timed out")

    def lock(lit=False):
        adb("shell", "input", "keyevent", "223")
        until(lambda: not api("status")["deviceState"]["interactive"])
        until(lambda: api("status")["deviceState"]["keyguardLocked"])
        if lit:
            adb("shell", "input", "keyevent", "224")
            until(lambda: api("status")["deviceState"]["interactive"])
            time.sleep(0.8)

    def unlock(request=None):
        started = time.monotonic()
        request = request or {"requestId": str(uuid.uuid4())}
        result = api("actions/unlock", request)
        assert result["status"] == "completed" and result["requestId"] == request["requestId"]
        state = result["deviceState"]
        assert state["interactive"] and not state["keyguardLocked"], result
        assert api("ui")["packageName"] == home
        # Check the system independently of the API's state/desktop reporting.
        power = adb("shell", "dumpsys", "power")
        assert "mWakefulness=Awake" in power
        window = adb("shell", "dumpsys", "window", "windows")
        assert any(home in line for line in window.splitlines() if "mCurrentFocus=" in line)
        print(f"PASS unlock to {home} in {time.monotonic() - started:.2f}s", flush=True)
        return result

    status = api("status")
    assert status["deviceType"] == "phone" and status["capabilities"]["unlockToHome"]
    assert not status["deviceState"]["keyguardSecure"], "Use a swipe-only test phone"
    if args.check_miui_permission:
        ops = adb("shell", "appops", "get", "site.gwghome.aicontrol")
        assert "Unknown(10020): ignore" not in ops and "Unknown(10020): deny" not in ops, \
            "Enable MIUI lockscreen display after installing the APK"
    resolved = adb("shell", "cmd", "package", "resolve-activity", "--brief",
                   "-a", "android.intent.action.MAIN", "-c", "android.intent.category.HOME")
    home = next(line.split("/")[0] for line in resolved.splitlines() if "/" in line)
    api("actions/unlock", {}, expected=400)

    for _ in range(3):
        lock()
        unlock()
    lock(lit=True)
    unlock()
    print("PASS three screen-off locks and an already-lit lock", flush=True)

    request = {"requestId": str(uuid.uuid4())}
    result = unlock(request)
    lock()
    # A completed ID is cached: it must not wake the phone again.
    assert api("actions/unlock", request) == result
    time.sleep(0.5)
    assert not api("status")["deviceState"]["interactive"]
    unlock()
    print("PASS already-home behavior and request deduplication", flush=True)

    api("actions/launch", {"requestId": str(uuid.uuid4()),
                           "packageName": "com.android.settings"}, expected=202)
    api("ui/wait", {"timeoutMs": 5000, "packageName": "com.android.settings"})
    unlock()
    print("PASS unlocked app returns to default home", flush=True)

    frame = api("screen/latest")
    drag_id = str(uuid.uuid4())
    api("actions/drag", {"requestId": str(uuid.uuid4()), "dragId": drag_id,
                        "phase": "start", "frameId": frame["frameId"],
                        "point": {"x": 0.01, "y": 0.01}})
    try:
        rejected = api("actions/unlock", {"requestId": str(uuid.uuid4())}, expected=409)
        assert rejected["code"] == "drag_in_progress"
    finally:
        api("actions/drag", {"requestId": str(uuid.uuid4()),
                            "dragId": drag_id, "phase": "end"})
    unlock()
    print("PASS active drag excludes unlock and release restores availability", flush=True)

    if args.check_miui_permission:
        try:
            adb("shell", "appops", "set", "site.gwghome.aicontrol", "10020", "ignore")
            lock()
            failure = api("actions/unlock", {"requestId": str(uuid.uuid4())}, expected=409)
            assert failure["code"] == "lockscreen_permission_required", failure
            assert api("status")["deviceState"]["keyguardLocked"]
        finally:
            adb("shell", "appops", "set", "site.gwghome.aicontrol", "10020", "allow")
        unlock()
        print("PASS explicit MIUI permission failure and recovery", flush=True)

    guide = urllib.request.urlopen(base + "guide", timeout=10).read().decode()
    assert "/api/v1/actions/unlock" in guide and '"unlockToHome": true' in guide
    assert api("status")["capture"]["projectionActive"]
    print("PASS live guide, capture and accessibility remain available", flush=True)


if __name__ == "__main__":
    main()
