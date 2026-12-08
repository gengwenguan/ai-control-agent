#!/usr/bin/env python3
"""Verify real HTTPS/WSS/WebCodecs video; optional input/rotation uses a test phone."""
import argparse
import json
from pathlib import Path
import subprocess
import time
import urllib.request
import uuid

from playwright.sync_api import sync_playwright


INSTRUMENT = """
window.videoProbe = {packets:0, decoded:0, draws:[], resets:0, sockets:[], last:null,
  acknowledgements:0, pauseAcks:false, heldAck:null, delayNextDraw:false,
  controlResults:[], controlPaths:{}};
const animate = window.requestAnimationFrame;
window.requestAnimationFrame = callback => {
  if (videoProbe.delayNextDraw && callback.toString().includes('drawVideo')) {
    videoProbe.delayNextDraw=false;
    return setTimeout(()=>callback(performance.now()), 500);
  }
  return animate.call(window, callback);
};
const Decoder = window.VideoDecoder;
if (Decoder) window.VideoDecoder = class extends Decoder {
  constructor(c) { super({...c, output:f=>{videoProbe.decoded++;c.output(f);}}); }
  reset() { videoProbe.resets++;return super.reset(); }
};
const Socket = window.WebSocket;
window.WebSocket = class extends Socket {
  constructor(...args) {
    super(...args);
    if (String(args[0]).endsWith('/api/v1/control')) {
      this.addEventListener('message', e=>{
        const message=JSON.parse(e.data);
        if(message.type==='result') videoProbe.controlResults.push({
          ...message,path:videoProbe.controlPaths[message.requestId]});
      });
    }
    if (!String(args[0]).endsWith('/api/v1/screen/video')) return;
    videoProbe.sockets.push(this);
    this.addEventListener('message', e=>{
      const n=new DataView(e.data).getUint32(0);
      videoProbe.last=JSON.parse(new TextDecoder().decode(new Uint8Array(e.data,4,n)));
      videoProbe.packets++;
    });
  }
  send(value) {
    if (this.url.endsWith('/api/v1/control') && typeof value==='string' && value.startsWith('{')) {
      const message=JSON.parse(value);
      videoProbe.controlPaths[message.body.requestId]=message.path;
    }
    if (typeof value === 'string' && value.startsWith('ack:')) {
      if (videoProbe.pauseAcks) {videoProbe.heldAck=value;return;}
      videoProbe.acknowledgements++;
    }
    return super.send(value);
  }
};
const draw = CanvasRenderingContext2D.prototype.drawImage;
CanvasRenderingContext2D.prototype.drawImage = function(...args) {
  if (args[0] instanceof VideoFrame) videoProbe.draws.push(performance.now());
  return draw.apply(this,args);
};
"""


def select_setting(page, selector, value):
    page.locator("#openPanel").click()
    page.select_option(selector, value)
    page.locator("#closePanel").click()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", required=True, help="Trusted HTTPS device origin, including port")
    parser.add_argument("--output", type=Path, required=True, help="Private directory outside the repository")
    parser.add_argument("--seconds", type=int, default=10, choices=range(3, 61), metavar="3..60")
    parser.add_argument("--input", action="store_true", help="Tap and scroll the currently displayed app")
    parser.add_argument("--rotate", action="store_true", help="Change device rotation, then restore settings")
    parser.add_argument("--adb-serial", help="Required with --rotate")
    args = parser.parse_args()
    if not args.base_url.startswith("https://"):
        parser.error("--base-url must use HTTPS")
    if args.rotate and not args.adb_serial:
        parser.error("--rotate requires --adb-serial")
    args.output.mkdir(parents=True, exist_ok=True)
    base = args.base_url.rstrip("/")

    def adb(*parts):
        return subprocess.check_output(["adb", "-s", args.adb_serial, "shell", *parts], text=True).strip()

    saved = {key: adb("settings", "get", "system", key)
             for key in ("accelerometer_rotation", "user_rotation")} if args.rotate else {}
    try:
        with sync_playwright() as p:
            browser = p.chromium.launch(headless=True)
            context = browser.new_context(viewport={"width": 1100, "height": 1000})
            context.add_init_script(INSTRUMENT)
            page = context.new_page()
            errors = []
            page.on("pageerror", lambda error: errors.append(str(error)))
            started = time.monotonic()
            page.goto(base + "/")
            page.wait_for_selector("#screenVideo:visible", timeout=15000)
            assert page.locator("#screenMode").input_value() == "video"
            first_frame_ms = round((time.monotonic() - started) * 1000)
            page.wait_for_timeout(args.seconds * 1000)
            probe = page.evaluate("({...videoProbe, sockets:undefined})")
            draws = probe.pop("draws")
            assert len(draws) > 1, "No continuous decoded pictures"
            assert probe["acknowledgements"] > 0, "No video acknowledgements"
            probe["draw_fps"] = round((len(draws) - 1) * 1000 / (draws[-1] - draws[0]), 1)
            result = {"first_frame_ms": first_frame_ms, "first_frame_origin": "navigation",
                      "default_video": True, "measurement_seconds": args.seconds, **probe}
            (args.output / "measurement.json").write_text(json.dumps(result, ensure_ascii=False, indent=2))
            page.screenshot(path=str(args.output / "video-browser.png"))
            status = context.request.get(base + "/api/v1/status").json()
            assert status["video"]["active"] and status["video"]["subscribers"] == 1
            rejected = context.request.get(base + "/api/v1/screen/video", headers={
                "Connection": "Upgrade", "Upgrade": "websocket", "Sec-WebSocket-Version": "13",
                "Sec-WebSocket-Key": "dGhlIHNhbXBsZSBub25jZQ==", "Origin": "https://other.example"})
            assert rejected.status == 403 and rejected.json()["code"] == "invalid_origin"
            result["foreign_origin_rejected"] = True
            jpeg = context.request.get(base + "/api/v1/screen/latest.jpg")
            assert jpeg.status == 200 and jpeg.body().startswith(b"\xff\xd8")
            metadata = json.loads(jpeg.headers["x-frame-metadata"])
            assert metadata["screenEpoch"] == probe["last"]["screenEpoch"]
            (args.output / "concurrent.jpg").write_bytes(jpeg.body())
            result["concurrent_jpeg_bytes"] = len(jpeg.body())

            if args.input:
                select_setting(page, "#swipeMode", "swipe")
                page.locator("#screenVideo").click(position={"x": 30, "y": 60})
                page.wait_for_function("""()=>videoProbe.controlResults.some(
                    r=>r.path.endsWith('/tap') && r.httpStatus===200)""")
                select_setting(page, "#swipeMode", "drag")
                bounds = page.locator("#screenVideo").bounding_box()
                x = bounds["x"] + bounds["width"] * .5
                y = bounds["y"] + min(bounds["height"] * .7, 500)
                page.mouse.move(x, y)
                page.mouse.down()
                page.wait_for_function("()=>document.querySelector('#dragStatus').textContent==='按住中'")
                page.mouse.move(x, y - 150, steps=8)
                page.mouse.up()
                page.wait_for_function("()=>document.querySelector('#dragStatus').textContent==='未开始'")
                page.wait_for_timeout(400)
                after = context.request.get(base + "/api/v1/screen/latest.jpg")
                assert after.body() != jpeg.body(), "Scroll did not change the captured screen"
                assert not context.request.get(base + "/api/v1/drag").json()["active"]
                result["tap_and_drag"] = True
                result["controlResults"] = page.evaluate("videoProbe.controlResults")

            if args.rotate:
                previous = page.evaluate("videoProbe.last")
                adb("settings", "put", "system", "accelerometer_rotation", "0")
                rotation = 1 if previous["sourceHeight"] > previous["sourceWidth"] else 0
                adb("settings", "put", "system", "user_rotation", str(rotation))
                page.wait_for_function(
                    """old=>videoProbe.last?.screenEpoch!==old &&
                      document.querySelector('#screenVideo').width===videoProbe.last.width &&
                      document.querySelector('#screenVideo').height===videoProbe.last.height &&
                      !document.querySelector('#screenVideo').hidden""",
                    arg=previous["screenEpoch"], timeout=15000)
                current = page.evaluate("videoProbe.last")
                assert current["generation"] != previous["generation"]
                assert current["sourceWidth"] == previous["sourceHeight"]
                old_action = context.request.post(base + "/api/v1/actions/tap", data={
                    "requestId": str(uuid.uuid4()), "instanceId": previous["instanceId"],
                    "screenEpoch": previous["screenEpoch"], "point": {"x": .5, "y": .5}})
                assert old_action.status == 409 and old_action.json()["code"] == "stale_screen"
                rotated_jpeg = context.request.get(base + "/api/v1/screen/latest.jpg")
                assert json.loads(rotated_jpeg.headers["x-frame-metadata"])["screenEpoch"] == current["screenEpoch"]
                (args.output / "rotated.jpg").write_bytes(rotated_jpeg.body())
                page.screenshot(path=str(args.output / "rotated-browser.png"))
                result["rotation_and_stale_epoch"] = True

            # Exercise the application's visibility handler deterministically in headless Chromium.
            page.evaluate("""Object.defineProperty(document,'hidden',{configurable:true,value:true});
                document.dispatchEvent(new Event('visibilitychange'));""")
            page.wait_for_function("async()=>!(await (await fetch('/api/v1/status')).json()).video.active")
            page.evaluate("""delete document.hidden;document.dispatchEvent(new Event('visibilitychange'));""")
            page.wait_for_selector("#screenVideo:visible")
            result["visibility_handler"] = True
            for cycle in range(3):
                select_setting(page, "#screenMode", "jpeg")
                page.wait_for_selector("#screenImage:visible")
                page.wait_for_function("async()=>!(await (await fetch('/api/v1/status')).json()).video.active")
                assert context.request.get(base + "/api/v1/status").json()["capture"]["mediaProjectionActive"]
                if cycle == 0:
                    page.reload()
                    page.wait_for_selector("#screenImage:visible")
                    assert page.locator("#screenMode").input_value() == "jpeg"
                select_setting(page, "#screenMode", "video")
                page.wait_for_selector("#screenVideo:visible")
                if cycle == 0:
                    page.reload()
                    page.wait_for_selector("#screenVideo:visible")
                    assert page.locator("#screenMode").input_value() == "video"
            result["mode_preference_persisted"] = True
            second = context.new_page()
            second.goto(base + "/")
            second.wait_for_selector("#screenVideo:visible")
            assert context.request.get(base + "/api/v1/status").json()["video"]["subscribers"] == 2
            # Withhold acknowledgements on one viewer without blocking its JS thread.
            fast_before = page.evaluate("videoProbe.packets")
            slow_before = second.evaluate("videoProbe.pauseAcks=true;videoProbe.packets")
            second.wait_for_timeout(650)
            slow_received = second.evaluate("videoProbe.packets") - slow_before
            assert slow_received <= 6, f"Unbounded unacknowledged video: {slow_received}"
            assert page.evaluate("videoProbe.packets") > fast_before, "Slow viewer blocked fast viewer"
            second.evaluate("""videoProbe.pauseAcks=false;
                if(videoProbe.heldAck) videoProbe.sockets.at(-1).send(videoProbe.heldAck);""")
            second.wait_for_function("old=>videoProbe.packets>old", arg=slow_before + slow_received)
            second.wait_for_selector("#screenVideo:visible")
            result["delayed_ack_recovery"] = True
            result["packets_during_ack_pause"] = slow_received
            reset_before = second.evaluate("videoProbe.resets")
            draws_before = second.evaluate("videoProbe.delayNextDraw=true;videoProbe.draws.length")
            second.wait_for_function("old=>videoProbe.resets>old", arg=reset_before, timeout=5000, polling=50)
            second.wait_for_function("old=>videoProbe.draws.length>old", arg=draws_before, timeout=5000, polling=50)
            assert second.locator("#screenMode").input_value() == "video"
            result["expired_draw_recovery"] = True
            second.evaluate("videoProbe.pauseAcks=true")
            failed_connections = second.evaluate("videoProbe.sockets.length")
            second.wait_for_function("()=>document.querySelector('#screenMode').value==='jpeg'", timeout=22000)
            second.wait_for_selector("#screenImage:visible")
            assert second.evaluate("videoProbe.sockets.length") == failed_connections + 3
            result["bounded_reconnects"] = 3
            socket_count = second.evaluate("videoProbe.sockets.length")
            second.wait_for_timeout(3000)
            assert second.locator("#screenMode").input_value() == "jpeg"
            assert second.evaluate("videoProbe.sockets.length") == socket_count
            result["fallback_does_not_retry"] = True
            assert context.request.get(base + "/api/v1/status").json()["video"]["subscribers"] == 1
            result["missing_ack_disconnect"] = True
            second.close()
            old_connections = page.evaluate("videoProbe.sockets.length")
            page.evaluate("videoProbe.sockets.at(-1).close()")
            page.wait_for_function("""old=>videoProbe.sockets.length>old &&
                document.querySelector('#screenMode').value==='video' &&
                !document.querySelector('#screenVideo').hidden""", arg=old_connections, timeout=15000)
            result["disconnect_recovery"] = True
            select_setting(page, "#screenMode", "jpeg")
            page.wait_for_selector("#screenImage:visible")
            page.wait_for_function("async()=>!(await (await fetch('/api/v1/status')).json()).video.active")
            assert not errors, errors
            result.update({"switch_cycles": 3, "two_viewers": True, "manual_jpeg_after_recovery": True, "errors": errors})
            browser.close()
    finally:
        for key, value in saved.items():
            if value == "null":
                adb("settings", "delete", "system", key)
            else:
                adb("settings", "put", "system", key, value)
    if args.rotate:
        with urllib.request.urlopen(base + "/api/v1/screen/latest.jpg", timeout=10) as restored:
            assert restored.status == 200 and restored.read().startswith(b"\xff\xd8")
        result["rotation_restore_jpeg"] = True
    (args.output / "summary.json").write_text(json.dumps(result, ensure_ascii=False, indent=2))
    print(json.dumps(result, ensure_ascii=False))


if __name__ == "__main__":
    main()
