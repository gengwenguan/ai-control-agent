#!/usr/bin/env python3
"""Run the real Web controls against a local restart/race fixture, never a device."""
import json
import argparse
from pathlib import Path
import struct
import threading
import zlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from playwright.sync_api import sync_playwright

ROOT = Path(__file__).resolve().parents[2]
PHONE = False


class Fixture:
    instance = "instance-a"
    actions = []
    status_instances = []
    drag_started = threading.Event()
    release_start = threading.Event()
    stale = False
    idle = False
    max_touch_points = 1
    max_touch_starts = None


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def respond(self, body, mime="application/json", code=200, headers=None):
        self.send_response(code)
        self.send_header("Content-Type", mime)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("X-Control-Instance-Id", self.instance)
        for key, value in (headers or {}).items():
            self.send_header(key, value)
        self.end_headers()
        try:
            self.wfile.write(body)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def do_GET(self):
        self.instance = Fixture.instance
        if self.path == "/":
            html = (ROOT / "app/src/main/assets/web/index.html").read_text()
            html = html.replace("/*__PHONE_APP_CSS__*/", (ROOT / "app/src/main/assets/web/app.css").read_text())
            html = html.replace("/*__PHONE_APP_JS__*/", (ROOT / "app/src/main/assets/web/app.js").read_text())
            self.respond(html.encode(), "text/html")
        elif self.path in ("/app.js", "/app.css", "/diagnostics.js"):
            path = ROOT / "app/src/main/assets/web" / self.path[1:]
            self.respond(path.read_bytes(), "application/javascript" if self.path.endswith(".js") else "text/css")
        elif self.path.endswith("/status"):
            Fixture.status_instances.append(self.instance)
            self.respond(json.dumps({
                "instanceId": self.instance, "controlBackend": "accessibility" if PHONE else "adb_shell",
                "controlConnected": True,
                "deviceType": "phone" if PHONE else "tv", "uiAvailable": True, "dragAvailable": True,
                "capabilities": {"focusNavigation": True, "coordinateGestures": True,
                                 "maxTouchPoints": Fixture.max_touch_points,
                                 "maxTouchStarts": Fixture.max_touch_starts},
                "capture": {"projectionActive": True, "active": True, "available": True,
                            "source": "accessibility" if PHONE else "adb_shell",
                            "screenEpoch": "1", "sourceWidth": 100,
                            "sourceHeight": 100,
                            "mode": "on_demand", "effectiveFrameIntervalMs": 0,
                            "frameAgeMs": 60_000 if Fixture.stale else 0,
                            "config": {"jpegQuality": 60, "frameIntervalMs": 200}},
            }).encode())
        elif self.path.endswith("/ui"):
            self.respond(json.dumps({"packageName": "test.app", "screen": {"width": 100, "height": 100},
                                     "nodes": [], "truncated": False}).encode())
        elif self.path.endswith("/latest.jpg"):
            etag = f'"frame-{self.instance}-1"'
            if self.headers.get("If-None-Match") == etag:
                self.respond(b"", "image/jpeg", 304, {"ETag": etag})
                return
            # A small lossless fixture needs no image library or external assets.
            color = bytes((20, 70, 100) if self.instance.endswith("a") else (40, 120, 70))
            def chunk(kind, data):
                return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))
            image = (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">2I5B", 100, 100, 8, 2, 0, 0, 0)) +
                     chunk(b"IDAT", zlib.compress((b"\0" + color * 100) * 100)) + chunk(b"IEND", b""))
            frame = {"instanceId": self.instance, "frameId": "1", "screenEpoch": "1",
                     "source": {"width": 100, "height": 100}, "image": {"width": 100, "height": 100, "bytes": len(image)}}
            self.respond(image, "image/png", headers={"ETag": etag, "X-Frame-Metadata": json.dumps(frame)})
        elif self.path.endswith("/drag"):
            self.respond(b'{"active":false}')
        else:
            self.respond(b"{}", code=404)

    def do_POST(self):
        self.instance = Fixture.instance
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        if "/actions/" in self.path:
            Fixture.actions.append({"path": self.path, **body})
            if body.get("phase") == "start":
                Fixture.drag_started.set()
                assert Fixture.release_start.wait(8), "Test did not release delayed start response"
                self.respond(json.dumps({"drag": {"point": body["point"]}}).encode())
            else:
                self.respond(b'{"status":"submitted"}')
        else:
            self.respond(json.dumps({"jpegQuality": 60, "frameIntervalMs": 200}).encode())


def select_setting(page, selector, value):
    if page.locator("#restoreControls").is_visible():
        page.locator("#restoreControls").click()
    page.locator("#openPanel").click()
    page.select_option(selector, value)
    page.locator("#closePanel").click()


def main():
    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    try:
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch(headless=True)
            page = browser.new_page(viewport={"width": 1000, "height": 900})
            errors = []
            page.on("pageerror", lambda error: errors.append(str(error)))
            page.goto(f"http://127.0.0.1:{server.server_port}/")
            # The viewer polls continuously, so wait for the rendered frame.
            page.wait_for_selector("#screenImage:visible")
            page.wait_for_function("document.querySelector('#frameStatus').textContent === '#1'")
            controls = page.locator("select,button,img").evaluate_all("(els)=>els.map(e=>e.id)")
            assert "swipeMode" in controls and "screenImage" in controls
            rect = page.locator("#screenImage").bounding_box()
            page.mouse.move(rect["x"] + rect["width"] / 2, rect["y"] + rect["height"] / 2)
            page.mouse.down()
            assert Fixture.drag_started.wait(3)
            assert Fixture.actions[0]["instanceId"] == "instance-a"
            Fixture.instance = "instance-b"
            page.wait_for_function("document.querySelector('#errorMessage').textContent.includes('已重启')")
            page.wait_for_function("document.querySelector('#dragStatus').textContent === '未开始'")
            Fixture.release_start.set()
            page.mouse.up()
            page.wait_for_selector("#screenImage:visible")
            page.wait_for_timeout(600)
            assert len(Fixture.actions) == 1, Fixture.actions
            select_setting(page, "#swipeMode", "swipe")
            page.locator("#screenImage").click()
            page.wait_for_timeout(300)
            assert len(Fixture.actions) == 2 and Fixture.actions[-1]["instanceId"] == "instance-b"
            assert Fixture.actions[-1]["path"].endswith("/tap")
            Fixture.idle = True
            if PHONE:
                page.wait_for_function("document.querySelector('#captureStatus').textContent === '按需采集'")
                assert page.locator("#screenImage").is_visible()
                assert not errors, errors
                browser.close()
                print("PASS Web phone: restart context discarded, new instance actions, on-demand capture remains available")
                return
            page.wait_for_function("document.querySelector('#captureStatus').textContent === '按需采集'")
            assert page.locator("#screenImage").is_visible()
            Fixture.stale = True
            page.wait_for_function("document.querySelector('#captureStatus').textContent === '按需采集'")
            assert page.locator("#screenImage").is_visible()
            assert not page.locator('[data-focus-direction="RIGHT"]').is_disabled()
            assert not errors, errors
            browser.close()
        print("PASS Web: restart clears drag/old frame, late response cannot release or replay, "
              "same frame ID works in new instance, new action carries instanceId, stale screenshot preserves DPAD")
        print("PASS Web: on-demand mode does not treat idle frame age as capture failure")
    finally:
        Fixture.release_start.set()
        server.shutdown()
        server.server_close()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--phone", action="store_true")
    PHONE = parser.parse_args().phone
    main()
