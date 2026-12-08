#!/usr/bin/env python3
"""Verify control WSS on an authorized, awake test phone; outputs stay outside the repo."""
import argparse
import json
from pathlib import Path
import time
import uuid

from playwright.sync_api import sync_playwright


DRAG_PATH = "/api/v1/actions/drag"


class Connection:
    def __init__(self, page):
        self.page = page
        self.key = str(uuid.uuid4())
        page.evaluate("""key=>{
            window.controlChecks ??= {};
            const c={messages:[],closed:false};
            controlChecks[key]=c;
            c.socket=new WebSocket(`wss://${location.host}/api/v1/control`);
            c.socket.onmessage=e=>c.messages.push(JSON.parse(e.data));
            c.heartbeat=setInterval(()=>{
                if(c.socket.readyState===WebSocket.OPEN) c.socket.send("ping");
            },2000);
            c.socket.onclose=()=>{c.closed=true;clearInterval(c.heartbeat);};
        }""", self.key)
        page.wait_for_function("key=>controlChecks[key].messages.some(m=>m.type==='ready')", arg=self.key)
        self.instance = page.evaluate(
            "key=>controlChecks[key].messages.find(m=>m.type==='ready').instanceId", self.key)

    def send(self, body, path=DRAG_PATH):
        body = {"requestId": str(uuid.uuid4()), "instanceId": self.instance, **body}
        self.batch([{"path": path, "body": body}])
        return body

    def batch(self, messages):
        self.page.evaluate("""({key,messages})=>{
            for(const message of messages) controlChecks[key].socket.send(JSON.stringify(message));
        }""", {"key": self.key, "messages": messages})

    def result(self, body):
        args = {"key": self.key, "id": body["requestId"]}
        self.page.wait_for_function(
            "a=>controlChecks[a.key].messages.some(m=>m.requestId===a.id)", arg=args, timeout=10000)
        return self.page.evaluate(
            "a=>controlChecks[a.key].messages.find(m=>m.requestId===a.id)", args)

    def close(self):
        self.page.evaluate("key=>controlChecks[key].socket.close()", self.key)
        self.page.wait_for_function("key=>controlChecks[key].closed", arg=self.key, timeout=5000)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", required=True, help="Trusted HTTPS origin including port")
    parser.add_argument("--http-url", required=True, help="HTTP origin, for shared request-cache checks")
    parser.add_argument("--output", type=Path, required=True, help="Private directory outside the repository")
    parser.add_argument("--grant-capture", action="store_true", help="Approve the test phone's capture dialog")
    parser.add_argument("--adb-serial", help="Required with --grant-capture")
    args = parser.parse_args()
    if not args.base_url.startswith("https://") or not args.http_url.startswith("http://"):
        parser.error("Use a trusted HTTPS base and an HTTP API origin")
    if args.grant_capture and not args.adb_serial:
        parser.error("--grant-capture requires --adb-serial")
    args.output.mkdir(parents=True, exist_ok=True)
    checks = []
    base = args.base_url.rstrip("/")
    http = args.http_url.rstrip("/")

    def record(name, **details):
        checks.append({"check": name, **details})
        (args.output / "summary.json").write_text(
            json.dumps({"ok": False, "checks": checks}, ensure_ascii=False, indent=2))
        print("PASS " + name, flush=True)

    with sync_playwright() as p:
        browser = p.chromium.launch(headless=True)
        context = browser.new_context()
        page = context.new_page()
        page.goto(base + "/")
        status = context.request.get(base + "/api/v1/status").json()
        assert status["controlConnected"] and status["deviceState"]["interactive"]
        assert not status["deviceState"]["keyguardLocked"]
        headers = {"Connection": "Upgrade", "Upgrade": "websocket", "Sec-WebSocket-Version": "13",
                   "Sec-WebSocket-Key": "dGhlIHNhbXBsZSBub25jZQ=="}
        rejected = context.request.get(base + "/api/v1/control",
                                       headers={**headers, "Origin": "https://other.example"})
        assert rejected.status == 403 and rejected.json()["code"] == "invalid_origin"
        rejected = context.request.get(http + "/api/v1/control",
                                       headers={**headers, "Origin": http})
        assert rejected.status == 400 and rejected.json()["code"] == "wss_required"
        record("foreign Origin and plain WS rejected")
        first = Connection(page)
        home = first.send({"action": "HOME"}, "/api/v1/actions/global")
        assert first.result(home)["httpStatus"] == 200
        record("trusted control WSS works independently of video",
               media_projection_active=status["capture"]["mediaProjectionActive"])

        if args.grant_capture and not status["capture"]["mediaProjectionActive"]:
            from types import SimpleNamespace
            from validate_phone_setup import Phone
            phone = Phone(SimpleNamespace(adb="adb", device=args.adb_serial,
                                         output=args.output, base_url=http))
            phone.app()
            phone.expand_optional()
            phone.click("授权系统屏幕捕获（可选）")
            phone.system_button(True)
            assert phone.status()["capture"]["mediaProjectionActive"]
        jpeg = context.request.get(base + "/api/v1/screen/latest.jpg")
        assert jpeg.status == 200
        frame = json.loads(jpeg.headers["x-frame-metadata"])
        epoch = frame["screenEpoch"]

        def drag(connection, drag_id, phase, ids=(0,), y=.6, **extra):
            body = {"dragId": drag_id, "phase": phase, **extra}
            if phase != "end":
                body.update(screenEpoch=epoch, pointers=[
                    {"id": i, "point": {"x": .25 + (i % 3) * .15, "y": y}} for i in ids])
                if phase == "move":
                    body.setdefault("durationMs", 60)
            return connection.send(body)

        def passed(connection, body):
            result = connection.result(body)
            assert result["httpStatus"] == 200, result
            return result["body"]

        def released(stable=False):
            # START cancellation may be acknowledged before Android finishes releasing it.
            deadline = time.monotonic() + 7
            inactive_since = None
            samples = []
            while time.monotonic() < deadline:
                state = context.request.get(base + "/api/v1/drag").json()
                now = time.monotonic()
                samples.append({"time": now, **state})
                if state["active"]:
                    inactive_since = None
                else:
                    inactive_since = inactive_since or now
                    if not stable or now - inactive_since >= .5:
                        return
                page.wait_for_timeout(25)
            (args.output / "release-failure.json").write_text(json.dumps(samples, ensure_ascii=False, indent=2))
            raise AssertionError("Touch did not settle after disconnect")

        try:
            drag_id = str(uuid.uuid4())
            start = drag(first, drag_id, "start")
            passed(first, start)
            slow = drag(first, drag_id, "move", y=.58, durationMs=500)
            page.wait_for_function("async()=>(await (await fetch('/api/v1/drag')).json()).drag?.phase==='moving'")
            pending = [drag(first, drag_id, "move", y=.55 - index * .005) for index in range(10)]
            final = drag(first, drag_id, "move", y=.48, boundary=True)
            end = drag(first, drag_id, "end")
            passed(first, slow)
            results = [first.result(body) for body in pending]
            assert all(result["httpStatus"] in (200, 202) for result in results), results
            replaced = [result for result in results if result["body"]["status"] == "superseded"]
            assert replaced, "No queued move was merged"
            assert passed(first, final)["drag"]["point"]["y"] < .49
            passed(first, end)
            received = page.evaluate("key=>controlChecks[key].messages", first.key)
            assert all(sum(m.get("requestId") == body["requestId"] for m in received) == 1
                       for body in [slow, *pending, final, end])
            released()
            record("queued moves merged with one receipt per request and final boundary preserved",
                   superseded=len(replaced), moves=len(pending))
            # Cached results survive a changed body/expired frame and never create a new touch.
            retry = {**start, "screenEpoch": "0"}
            cached = context.request.post(http + DRAG_PATH, data=retry)
            assert cached.status == 200 and cached.json() == first.result(start)["body"]
            assert not context.request.get(base + "/api/v1/drag").json()["active"]
            replay = first.send(retry)
            assert first.result(replay)["body"] == cached.json()
            second = Connection(page)
            passed(second, second.send(retry))
            second.close()
            record("HTTP and WSS retries return cached START without replay or ownership")

            drag_id = str(uuid.uuid4())
            passed(first, drag(first, drag_id, "start"))
            passed(first, drag(first, drag_id, "move", ids=(0, 1), boundary=True))
            passed(first, drag(first, drag_id, "move", ids=(0,), boundary=True))
            passed(first, drag(first, drag_id, "move", ids=(0, 2), boundary=True))
            for pointer_id in range(3, 10):
                passed(first, drag(first, drag_id, "move", ids=(0,), boundary=True))
                passed(first, drag(first, drag_id, "move", ids=(0, pointer_id), boundary=True))
            passed(first, drag(first, drag_id, "move", ids=(0,), boundary=True))
            rejected = first.result(drag(first, drag_id, "move", ids=(0, 10), boundary=True))
            assert rejected["httpStatus"] == 409 and rejected["body"]["code"] == "touch_limit_reached"
            assert [v["id"] for v in rejected["body"]["drag"]["pointers"]] == [0]
            passed(first, drag(first, drag_id, "move", y=.57, boundary=True))
            passed(first, drag(first, drag_id, "end"))
            released()
            record("finger changes preserve cumulative touch limit and existing touch after rejection")

            drag_id = str(uuid.uuid4())
            start = drag(first, drag_id, "start")
            passed(first, start)
            second = Connection(page)
            passed(second, second.send(start))
            rejected = second.result(drag(second, drag_id, "move", y=.55))
            assert rejected["httpStatus"] == 409 and rejected["body"]["code"] == "drag_not_owned"
            second.close()
            assert context.request.get(base + "/api/v1/drag").json()["drag"]["dragId"] == drag_id
            first.close()
            released()
            record("another viewer cannot move or release the owner's touch")

            first = Connection(page)
            drag_id = str(uuid.uuid4())
            passed(first, drag(first, drag_id, "start"))
            active = drag(first, drag_id, "move", y=.4, durationMs=800)
            page.wait_for_function("async()=>(await (await fetch('/api/v1/drag')).json()).drag?.phase==='moving'")
            queued = drag(first, drag_id, "move", y=.3)
            first.close()
            released()
            a = context.request.post(http + DRAG_PATH, data=active)
            b = context.request.post(http + DRAG_PATH, data=queued)
            assert a.status == 503 and a.json()["code"] == "action_interrupted"
            assert b.status == 503 and b.json()["code"] == "control_disconnected"
            record("disconnect cancels active and queued moves, caches cancellation and releases touch")

            first = Connection(page)
            drag_id = str(uuid.uuid4())
            start = drag(first, drag_id, "start")
            first.close()
            released(stable=True)
            state = context.request.get(base + "/api/v1/drag").json()
            assert not state["active"], state
            cached = context.request.post(http + DRAG_PATH, data=start)
            assert cached.status in (200, 503), cached.json()
            assert not context.request.get(base + "/api/v1/drag").json()["active"]
            record("disconnect during START cannot leave a late held touch")

            first = Connection(page)
            drag_id = str(uuid.uuid4())
            passed(first, drag(first, drag_id, "start"))
            drag(first, drag_id, "move", y=.5, durationMs=1000)
            page.wait_for_function("async()=>(await (await fetch('/api/v1/drag')).json()).drag?.phase==='moving'")
            burst = [{"path": DRAG_PATH, "body": {
                "requestId": str(uuid.uuid4()), "instanceId": first.instance, "screenEpoch": epoch,
                "dragId": drag_id, "phase": "move", "durationMs": 60,
                "pointers": [{"id": 0, "point": {"x": .25, "y": .45}}]}} for _ in range(65)]
            first.batch(burst)
            page.wait_for_function("key=>controlChecks[key].closed", arg=first.key, timeout=5000)
            released()
            cached = context.request.post(http + DRAG_PATH, data=burst[0]["body"])
            assert cached.status == 503 and cached.json()["code"] == "control_disconnected"
            record("queue overflow closes connection and releases touch without replaying queued moves")
        finally:
            active = context.request.get(base + "/api/v1/drag").json()
            if active["active"]:
                context.request.post(http + DRAG_PATH, data={
                    "requestId": str(uuid.uuid4()), "dragId": active["drag"]["dragId"], "phase": "end"})
            browser.close()
    (args.output / "summary.json").write_text(
        json.dumps({"ok": True, "checks": checks}, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
