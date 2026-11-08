#!/usr/bin/env python3
"""Exercise UI reads/waits against the test phone's system Settings search.

Run after installing the APK, connecting accessibility, and starting capture:
    python3 tools/validate_ui_api.py --base-url http://127.0.0.1:19080

Uses only the Python standard library. Opens Settings, tests its exposed search
input, clears the synthetic text, and returns to the Settings main page.
"""

import argparse
import concurrent.futures
import json
import time
import urllib.error
import urllib.request
import uuid


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", required=True, help="Explicit target URL, e.g. http://127.0.0.1:19080 via adb forward")
    args = parser.parse_args()
    base = args.base_url.rstrip("/")
    package = "com.android.settings"
    marker = "页面条件验证 中文🙂 " + uuid.uuid4().hex[:8]

    def api(path, body=None):
        request = urllib.request.Request(
            base + path,
            data=None if body is None else json.dumps(body, ensure_ascii=False).encode("utf-8"),
            headers={"Content-Type": "application/json"},
        )
        started = time.monotonic()
        try:
            response = urllib.request.urlopen(request, timeout=12)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            payload = json.load(response)
            assert response.headers.get("Connection", "").lower() == "close"
            return response.status, payload, (time.monotonic() - started) * 1000

    def expect(path, body=None, status=200):
        actual, payload, elapsed = api(path, body)
        assert actual == status, (path, actual, payload)
        return payload, elapsed

    def action(kind, **body):
        return expect("/api/v1/actions/" + kind, {"requestId": str(uuid.uuid4()), **body},
                      status=202 if kind == "launch" else 200)[0]

    def wait(**condition):
        return expect("/api/v1/ui/wait", {"timeoutMs": 5000, **condition})[0]

    def tap(ui, node):
        frame, _ = expect("/api/v1/screen/latest")
        assert frame["source"]["width"] == ui["screen"]["width"]
        assert frame["source"]["height"] == ui["screen"]["height"]
        bounds = node["bounds"]
        action("tap", frameId=frame["frameId"], space="normalized", point={
            "x": (bounds["left"] + bounds["right"]) / 2 / (ui["screen"]["width"] - 1),
            "y": (bounds["top"] + bounds["bottom"]) / 2 / (ui["screen"]["height"] - 1),
        })

    status, _ = expect("/api/v1/status")
    assert status["uiAvailable"] and status["capture"]["projectionActive"], status
    action("launch", packageName=package)
    ui = wait(packageName=package)["ui"]
    ui, read_ms = expect("/api/v1/ui")
    assert ui["packageName"] == package and not ui["truncated"]
    ids = {node["id"] for node in ui["nodes"]}
    assert len(ids) == len(ui["nodes"]) <= 500
    assert all(node["parentId"] is None or node["parentId"] in ids for node in ui["nodes"])
    assert any(node["resourceId"] for node in ui["nodes"])
    next_ui, _ = expect("/api/v1/ui")
    assert next_ui["snapshotId"] != ui["snapshotId"]
    print(f"PASS snapshot: {len(ui['nodes'])} nodes, {read_ms:.0f} ms")

    invalid = [
        {}, {"timeoutMs": 100}, {"node": {}}, {"node": {"present": False}},
        {"node": "搜索"}, {"node": {"editable": "true"}},
        {"node": {"text": 123}}, {"node": {"text": None}},
        {"packageName": 123}, {"packageName": ""},
        {"focusedEditable": "false"}, {"focusedEditable": None},
        {"packageName": package, "timeoutMs": -1},
        {"packageName": package, "timeoutMs": 30001},
        {"packageName": package, "timeoutMs": 1.5},
        {"packageName": package, "timeoutMs": "100"},
        {"packageName": package, "timeoutMs": None},
    ]
    for condition in invalid:
        expect("/api/v1/ui/wait", condition, status=400)
    expect("/api/v1/ui/wait", {"packageName": package, "timeoutMs": 0.0})
    timeout, wall_ms = expect("/api/v1/ui/wait", {
        "packageName": package, "node": {"text": marker}, "timeoutMs": 700,
    }, status=408)
    assert timeout["matched"] is False and 650 <= timeout["elapsedMs"] < 4000
    assert timeout["ui"]["packageName"] == package
    expect("/api/v1/ui/wait", {
        "packageName": "com.nonexistent.app", "node": {"text": marker, "present": False},
        "timeoutMs": 0,
    }, status=408)
    print(f"PASS validation: {len(invalid)} invalid requests; timeout {wall_ms:.0f} ms")

    # The MIUI Settings search exposes a cancel control. Leave a resumed search
    # first so the next focus wait must remain pending until the tap.
    cancel = next((node for node in ui["nodes"]
                   if node["text"] == "取消" and node["clickable"]), None)
    if cancel is not None:
        tap(ui, cancel)
        wait(packageName=package, node={"text": "取消", "clickable": True, "present": False})
    ui = wait(packageName=package, focusedEditable=False,
              node={"resourceId": "miui:id/header_view", "enabled": True, "clickable": True})["ui"]
    search = next(node for node in ui["nodes"] if node["contentDescription"] == "搜索")

    with concurrent.futures.ThreadPoolExecutor(max_workers=3) as pool:
        focus = pool.submit(wait, packageName=package, focusedEditable=True)
        time.sleep(0.15)
        assert not focus.done()
        _, concurrent_read_ms = expect("/api/v1/screen/latest")
        tap(ui, search)
        focused = focus.result()
        assert focused["matched"]
        ui = focused["ui"]
        input_node = next(node for node in ui["nodes"]
                          if node["editable"] and node["enabled"] and node["focused"])
        assert input_node["text"] == ""
        print(f"PASS delayed focus: {focused['elapsedMs']} ms; concurrent frame {concurrent_read_ms:.0f} ms")

        try:
            # Two waits must both see the Unicode update; writing must not queue
            # behind either wait. Also tests a conjunction on the same node.
            selector = {
                "text": marker, "textContains": "中文🙂", "editable": True,
                "enabled": True, "focused": True, "resourceId": input_node["resourceId"],
                "className": input_node["className"],
            }
            text_waits = [pool.submit(wait, packageName=package, node=selector) for _ in range(2)]
            time.sleep(0.15)
            assert all(not future.done() for future in text_waits)
            action("text", packageName=package, text=marker)
            results = [future.result() for future in text_waits]
            assert all(result["matched"] for result in results)
            immediate = wait(packageName=package, node=selector, focusedEditable=True, timeoutMs=0)
            assert immediate["matched"]
            expect("/api/v1/ui/wait", {
                "packageName": package, "node": {"text": marker, "editable": False},
                "timeoutMs": 0,
            }, status=408)
            absent = pool.submit(wait, packageName=package, node={"text": marker, "present": False})
            time.sleep(0.15)
            assert not absent.done()
            action("text", packageName=package, text="")
            gone = absent.result()
            assert gone["matched"] and not gone["ui"]["truncated"]
            print("PASS Unicode text, same-node selectors, immediate match, shared waits, delayed absence")
        finally:
            # Never submit a search or modify a setting.
            action("text", packageName=package, text="")

    ui, _ = expect("/api/v1/ui")
    cancel = next(node for node in ui["nodes"] if node["text"] == "取消" and node["clickable"])
    tap(ui, cancel)
    wait(packageName=package, focusedEditable=False,
         node={"text": "取消", "clickable": True, "present": False})
    print("PASS cleanup: search cleared and closed")


if __name__ == "__main__":
    main()
