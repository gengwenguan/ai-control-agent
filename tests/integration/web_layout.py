#!/usr/bin/env python3
"""Verify the production Web layout and touch lifecycle using local API fixtures."""
import json
import struct
import threading
import unittest
import zlib
from http.server import ThreadingHTTPServer

from playwright.sync_api import sync_playwright
import web_multitouch
import web_restart

Fixture = web_multitouch.Fixture


class Handler(web_multitouch.Handler):
    def respond(self, body, mime="application/json", code=200, headers=None):
        if self.path == "/api/v1/status":
            status = json.loads(body)
            status["controlConnected"] = Fixture.control_ready
            status["uiAvailable"] = Fixture.ui_ready
            status["capabilities"]["unlockToHome"] = Fixture.unlock_available
            status["deviceState"] = Fixture.device_state
            status["capture"].update(available=Fixture.capture_ready,
                                     sourceWidth=1080, sourceHeight=2400)
            body = json.dumps(status).encode()
        super().respond(body, mime, code, headers)

    def do_GET(self):
        if self.path == "/api/v1/screen/latest.jpg":
            self.instance = web_restart.Fixture.instance
            if Fixture.frame_error:
                self.respond(b'{"detail":"fixture capture unavailable"}', code=503)
                return
            def chunk(kind, data):
                return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))
            image = (b"\x89PNG\r\n\x1a\n" +
                     chunk(b"IHDR", struct.pack(">2I5B", 180, 400, 8, 2, 0, 0, 0)) +
                     chunk(b"IDAT", zlib.compress((b"\0" + bytes(Fixture.frame_color) * 180) * 400)) +
                     chunk(b"IEND", b""))
            frame = {"instanceId": self.instance, "frameId": "1", "screenEpoch": "1",
                     "source": {"width": 1080, "height": 2400},
                     "image": {"width": 180, "height": 400, "bytes": len(image)}}
            self.respond(image, "image/png", headers={"X-Frame-Metadata": json.dumps(frame)})
        else:
            super().do_GET()

    def do_POST(self):
        if self.path != "/api/v1/actions/unlock":
            return super().do_POST()
        self.instance = web_restart.Fixture.instance
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        Fixture.actions.append({"path": self.path, **body})
        Fixture.unlock_seen.set()
        assert Fixture.unlock_gate.wait(8), "Test did not release delayed unlock"
        Fixture.device_state = {**Fixture.device_state, "interactive": True}
        if Fixture.device_state["keyguardSecure"]:
            self.respond(json.dumps({
                "code": "secure_keyguard",
                "detail": "屏幕已唤醒，但需要在手机上完成密码、图案或生物识别验证",
                "deviceState": Fixture.device_state}).encode(), code=409)
        else:
            Fixture.device_state = {**Fixture.device_state, "keyguardLocked": False}
            self.respond(json.dumps({"status": "completed", "deviceState": Fixture.device_state}).encode())

    def drag(self, body):
        if body["phase"] == "end":
            Fixture.end_seen.set()
            assert Fixture.end_gate.wait(8), "Test did not release delayed END"
            if Fixture.deny_end:
                self.respond(b'{"detail":"fixture release rejected"}', code=503)
                return
        super().drag(body)


class WebLayoutTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        threading.Thread(target=cls.server.serve_forever, daemon=True).start()
        cls.playwright = sync_playwright().start()
        cls.browser = cls.playwright.chromium.launch(headless=True)

    @classmethod
    def tearDownClass(cls):
        cls.browser.close()
        cls.playwright.stop()
        cls.server.shutdown()
        cls.server.server_close()

    def setUp(self):
        Fixture.reset()
        Fixture.end_gate = threading.Event()
        Fixture.end_gate.set()
        Fixture.end_seen = threading.Event()
        Fixture.deny_end = False
        Fixture.control_ready = Fixture.capture_ready = True
        Fixture.ui_ready = True
        Fixture.frame_error = False
        Fixture.frame_color = (20, 70, 100)
        Fixture.device_state = {"interactive": True, "keyguardLocked": False, "keyguardSecure": False}
        Fixture.unlock_available = True
        Fixture.unlock_seen = threading.Event()
        Fixture.unlock_gate = threading.Event()
        Fixture.unlock_gate.set()
        web_restart.PHONE = True
        web_restart.Fixture.instance = "instance-a"
        web_restart.Fixture.max_touch_points = 10
        self.page = self.browser.new_page(viewport={"width": 390, "height": 844}, has_touch=True)
        self.errors = []
        self.page.on("pageerror", lambda error: self.errors.append(str(error)))
        self.page.goto(f"http://127.0.0.1:{self.server.server_port}/")
        self.page.wait_for_function("document.querySelector('#connection').dataset.ready === 'true'")
        self.cdp = self.page.context.new_cdp_session(self.page)

    def tearDown(self):
        Fixture.end_gate.set()
        Fixture.unlock_gate.set()
        self.page.close()
        self.assertEqual([], self.errors)

    def hold(self):
        rect = self.page.locator("#screenImage").bounding_box()
        self.cdp.send("Input.dispatchTouchEvent", {"type": "touchStart", "touchPoints": [
            {"id": 1, "x": rect["x"] + rect["width"] * .4, "y": rect["y"] + rect["height"] * .4},
            {"id": 2, "x": rect["x"] + rect["width"] * .6, "y": rect["y"] + rect["height"] * .4}]})
        self.page.wait_for_function("document.querySelector('#dragStatus').textContent === '按住中'")
        self.assertEqual(2, len(Fixture.pointers))

    def ended(self):
        self.page.wait_for_function("document.querySelector('#dragStatus').textContent === '未开始'")
        self.assertIsNone(Fixture.drag_id)
        self.assertEqual([], Fixture.pointers)
        self.cdp.send("Input.dispatchTouchEvent", {"type": "touchEnd", "touchPoints": []})

    def test_viewports_fit_full_content_and_focus_restores(self):
        for width, height in [(390, 844), (360, 800), (320, 568), (844, 390), (1440, 900)]:
            with self.subTest(width=width, height=height):
                self.page.set_viewport_size({"width": width, "height": height})
                self.page.wait_for_function("""() =>
                  Math.abs(parseFloat(document.documentElement.style.getPropertyValue('--viewport-height')) -
                    visualViewport.height) < 1 &&
                  Math.abs(document.querySelector('#screenShell').offsetHeight -
                    Math.min(document.querySelector('#screenStage').clientHeight,
                      document.querySelector('#screenStage').clientWidth / .45)) < 1""")
                # This matrix verifies the expanded tools; automatic mobile
                # landscape focus is covered by the video landscape matrix.
                if self.page.locator("#restoreControls").is_visible():
                    self.page.locator("#restoreControls").click()
                geometry = self.page.evaluate("""() => {
                  const r=document.querySelector('#screenShell').getBoundingClientRect();
                  const s=document.querySelector('#screenStage').getBoundingClientRect();
                  return {w:r.width,h:r.height,sw:s.width,sh:s.height,
                    overflow:document.documentElement.scrollHeight>innerHeight};
                }""")
                self.assertFalse(geometry["overflow"])
                self.assertAlmostEqual(.45, geometry["w"] / geometry["h"], places=3)
                self.assertAlmostEqual(min(geometry["sw"], geometry["sh"] * .45), geometry["w"], delta=1)
                self.assertFalse(self.page.locator("#screenMode").is_visible())
                for button in self.page.locator(".device-controls button").all():
                    rect = button.bounding_box()
                    self.assertGreaterEqual(rect["width"], 44)
                    self.assertGreaterEqual(rect["height"], 44)
                self.page.locator("#focusMode").click()
                self.assertTrue(self.page.locator("#restoreControls").is_visible())
                self.assertFalse(self.page.locator(".topbar").is_visible())
                focused = self.page.locator("#screenShell").bounding_box()
                self.assertGreaterEqual(focused["height"], geometry["h"])
                self.page.locator("#restoreControls").click()
                self.assertTrue(self.page.locator("#openPanel").is_visible())

    def test_panel_tabs_focus_scroll_and_input_isolation(self):
        self.page.locator("#openPanel").click()
        self.assertEqual("settingsTab", self.page.evaluate("document.activeElement.id"))
        self.page.keyboard.press("ArrowRight")
        self.assertTrue(self.page.locator("#statusPanel").is_visible())
        self.page.keyboard.press("End")
        self.assertTrue(self.page.locator("#helpPanel").is_visible())
        self.page.locator(".panel-body").evaluate("(e) => e.scrollTop = e.scrollHeight")
        self.assertEqual(0, self.page.evaluate("document.documentElement.scrollTop"))
        for _ in range(12):
            self.page.keyboard.press("Tab")
            self.assertTrue(self.page.evaluate("document.querySelector('#controlPanel').contains(document.activeElement)"))
        self.assertEqual([], Fixture.actions)
        self.page.keyboard.press("Escape")
        self.page.wait_for_function("document.activeElement.id === 'openPanel' && !document.querySelector('#controlPanel').open")
        self.assertEqual("openPanel", self.page.evaluate("document.activeElement.id"))
        self.page.locator("#connection").click()
        self.assertTrue(self.page.locator("#statusPanel").is_visible())
        self.page.mouse.click(4, 4)
        self.page.wait_for_function("document.activeElement.id === 'connection' && !document.querySelector('#controlPanel').open")
        self.assertEqual([], Fixture.actions)

    def test_panel_waits_for_confirmed_release(self):
        self.hold()
        Fixture.end_gate.clear()
        self.page.locator("#openPanel").click()
        self.assertTrue(Fixture.end_seen.wait(3))
        self.assertFalse(self.page.locator("#controlPanel").is_visible())
        self.assertTrue(self.page.locator("#openPanel").is_disabled())
        self.assertEqual(2, len(Fixture.pointers))
        Fixture.end_gate.set()
        self.page.wait_for_selector("#controlPanel[open]")
        self.ended()
        self.assertEqual(1, sum(a.get("phase") == "start" for a in Fixture.actions))
        self.assertEqual(1, sum(a.get("phase") == "end" for a in Fixture.actions))

    def test_failed_release_keeps_layout_and_can_retry(self):
        self.hold()
        Fixture.deny_end = True
        self.page.locator("#focusMode").click()
        self.page.wait_for_function("document.querySelector('#dragStatus').textContent === '松开未确认'")
        self.assertFalse(self.page.locator("#restoreControls").is_visible())
        self.assertFalse(self.page.locator("#controlPanel").is_visible())
        self.assertEqual(2, len(Fixture.pointers))
        Fixture.deny_end = False
        self.page.locator("#releaseDrag").click()
        self.ended()
        self.page.locator("#focusMode").click()
        self.assertTrue(self.page.locator("#restoreControls").is_visible())

    def test_focus_and_mode_change_release_before_layout(self):
        for selector in ["#focusMode", "#screenMode"]:
            with self.subTest(selector=selector):
                self.hold()
                Fixture.end_gate.clear()
                if selector == "#screenMode":
                    # Exercise a queued settings change racing an active touch.
                    self.page.locator(selector).dispatch_event("change")
                else:
                    self.page.locator(selector).click()
                self.assertTrue(Fixture.end_seen.wait(3))
                self.assertFalse(self.page.locator("#restoreControls").is_visible())
                Fixture.end_gate.set()
                self.ended()
                if selector == "#focusMode":
                    self.page.wait_for_selector("#restoreControls:visible")
                    self.page.locator("#restoreControls").click()

    def test_resize_discards_held_coordinates_and_escape_restores(self):
        self.page.locator("#focusMode").click()
        self.hold()
        self.page.set_viewport_size({"width": 844, "height": 390})
        self.ended()
        self.page.keyboard.press("Escape")
        self.assertFalse(self.page.locator("#restoreControls").is_visible())
        self.assertEqual(1, sum(a.get("phase") == "end" for a in Fixture.actions))

    def test_content_edges_map_to_remote_coordinates_and_black_bars_do_nothing(self):
        web_restart.select_setting(self.page, "#swipeMode", "swipe")
        rect = self.page.locator("#screenImage").bounding_box()
        for x in [.01, .99]:
            self.page.mouse.click(rect["x"] + rect["width"] * x, rect["y"] + rect["height"] * .5)
            self.page.wait_for_function("document.querySelector('#errorMessage').textContent === ''")
            self.page.wait_for_timeout(100)
            action = Fixture.actions[-1]
            self.assertTrue(action["path"].endswith("/tap"))
            self.assertAlmostEqual(x, action["point"]["x"], delta=.002)
            self.assertAlmostEqual(.5, action["point"]["y"], delta=.002)
        before = len(Fixture.actions)
        self.page.mouse.click(1, 300)
        self.assertEqual(before, len(Fixture.actions))

    def test_control_or_capture_failure_blocks_only_relevant_actions(self):
        Fixture.control_ready = False
        self.page.wait_for_function("document.querySelector('#screenShell').dataset.blocked === 'true'")
        self.assertTrue(self.page.locator('[data-global-action="HOME"]').is_disabled())
        self.page.locator("#screenImage").click()
        self.assertEqual([], Fixture.actions)
        self.assertTrue(self.page.locator("#screenNotice").is_visible())
        Fixture.control_ready = True
        Fixture.capture_ready = False
        self.page.wait_for_function("!document.querySelector('[data-global-action=HOME]').disabled")
        self.assertEqual("true", self.page.locator("#screenShell").get_attribute("data-blocked"))
        self.page.locator("#screenImage").click()
        self.assertEqual([], Fixture.actions)
        Fixture.capture_ready = True
        self.page.wait_for_function("document.querySelector('#connection').dataset.ready === 'true'")

    def test_frame_failure_releases_active_touch_and_recovers(self):
        self.hold()
        Fixture.frame_error = True
        self.ended()
        self.assertEqual("true", self.page.locator("#screenShell").get_attribute("data-blocked"))
        self.assertFalse(self.page.locator("#screenImage").is_visible())
        self.assertFalse(self.page.locator('[data-global-action="HOME"]').is_disabled())
        Fixture.frame_error = False
        self.page.wait_for_function("document.querySelector('#connection').dataset.ready === 'true'")

    def test_screen_off_click_wakes_without_frame_or_replaying_touch(self):
        Fixture.device_state["interactive"] = False
        Fixture.device_state["keyguardLocked"] = True
        Fixture.frame_error = True
        Fixture.unlock_gate.clear()
        self.page.reload()
        self.page.wait_for_function("document.querySelector('#screenShell').dataset.wake === 'true'")
        self.assertTrue(self.page.locator("#screenEmpty").is_visible())
        self.assertEqual("点按画面，唤醒并进入主屏", self.page.locator("#screenNotice").inner_text())
        self.assertEqual("pointer", self.page.locator("#screenShell").evaluate("e=>getComputedStyle(e).cursor"))
        self.page.locator("#screenShell").click(click_count=2)
        self.assertTrue(Fixture.unlock_seen.wait(3))
        self.assertEqual(["/api/v1/actions/unlock"], [a["path"] for a in Fixture.actions])
        Fixture.frame_error = False
        Fixture.unlock_gate.set()
        self.page.wait_for_function("document.querySelector('#screenShell').dataset.wake === 'false'")
        self.page.wait_for_function("document.querySelector('#connectionText').textContent === '可控制'")
        self.assertEqual(["/api/v1/actions/unlock"], [a["path"] for a in Fixture.actions])
        self.assertIsNone(Fixture.drag_id)

    def test_awake_black_picture_keeps_normal_tap(self):
        Fixture.frame_color = (0, 0, 0)
        self.page.reload()
        self.page.wait_for_selector("#screenImage:visible")
        web_restart.select_setting(self.page, "#swipeMode", "swipe")
        self.page.locator("#screenImage").click()
        self.page.wait_for_timeout(100)
        self.assertEqual(["/api/v1/actions/tap"], [a["path"] for a in Fixture.actions])
        self.assertEqual("false", self.page.locator("#screenShell").get_attribute("data-wake"))

    def test_secure_lock_keyboard_wakes_and_preserves_system_lock(self):
        Fixture.device_state = {"interactive": False, "keyguardLocked": True, "keyguardSecure": True}
        self.page.reload()
        self.page.wait_for_function("document.querySelector('#screenShell').dataset.wake === 'true'")
        self.assertEqual("点按画面唤醒；安全锁屏需在手机上解锁", self.page.locator("#screenNotice").inner_text())
        self.page.locator("#screenShell").focus()
        self.page.keyboard.press("Enter")
        self.page.wait_for_function("document.querySelector('#unlockStatus').dataset.error === 'true'")
        self.assertEqual("屏幕已唤醒，但需要在手机上完成密码、图案或生物识别验证",
                         self.page.locator("#errorMessage").inner_text())
        self.assertEqual(["/api/v1/actions/unlock"], [a["path"] for a in Fixture.actions])
        self.assertTrue(Fixture.device_state["interactive"] and Fixture.device_state["keyguardLocked"])
        self.assertEqual("true", self.page.locator("#screenShell").get_attribute("data-blocked"))

    def test_unknown_power_state_missing_capability_and_tv_do_not_wake(self):
        for phone, power, capable in (
                (True, None, True),
                (True, {"interactive": False, "keyguardLocked": True, "keyguardSecure": False}, False),
                (False, {"interactive": False, "keyguardLocked": True, "keyguardSecure": False}, True)):
            with self.subTest(phone=phone, power=power, capable=capable):
                web_restart.PHONE = phone
                Fixture.device_state = power
                Fixture.unlock_available = capable
                Fixture.capture_ready = False
                self.page.reload()
                self.page.wait_for_function("""document.querySelector('#serviceStatus').textContent === '已连接' &&
                    document.querySelector('#screenShell').dataset.blocked === 'true'""")
                self.page.locator("#screenShell").click()
                self.page.wait_for_timeout(100)
                self.assertEqual([], Fixture.actions)
                self.assertEqual("false", self.page.locator("#screenShell").get_attribute("data-wake"))

    def test_tv_dpad_survives_no_capture_and_panel_keys_stay_local(self):
        web_restart.PHONE = False
        Fixture.capture_ready = False
        Fixture.ui_ready = False
        self.page.reload()
        self.page.wait_for_selector("#tvControls:visible")
        self.assertFalse(self.page.locator("#screenImage").is_visible())
        self.page.locator('[data-focus-direction="RIGHT"]').click()
        self.page.wait_for_timeout(100)
        self.assertEqual("RIGHT", Fixture.actions[-1]["direction"])
        before = len(Fixture.actions)
        self.page.locator("#openTvNodes").click()
        self.assertTrue(self.page.locator("#tvNodes").is_visible())
        self.page.keyboard.press("ArrowRight")
        self.page.keyboard.press("Enter")
        self.assertEqual(before, len(Fixture.actions))
        self.page.keyboard.press("Escape")
        self.page.wait_for_function("document.activeElement.id === 'openTvNodes' && !document.querySelector('#controlPanel').open")
        self.page.locator("#screenShell").focus()
        self.page.keyboard.press("ArrowLeft")
        self.page.wait_for_timeout(100)
        self.assertEqual("LEFT", Fixture.actions[-1]["direction"])
        Fixture.control_ready = False
        self.page.wait_for_function("document.querySelector('[data-focus-direction=RIGHT]').disabled")
        before = len(Fixture.actions)
        self.page.keyboard.press("ArrowLeft")
        self.assertEqual(before, len(Fixture.actions))

    def test_browser_fullscreen_and_unsupported_fallback_keep_restore_entry(self):
        self.page.locator("#openPanel").click()
        self.page.locator("#browserFullscreen").click()
        self.page.wait_for_function("document.fullscreenElement !== null")
        self.assertTrue(self.page.locator("#restoreControls").is_visible())
        self.page.evaluate("() => document.exitFullscreen()")
        self.assertTrue(self.page.locator("#restoreControls").is_visible())
        self.page.locator("#restoreControls").click()
        self.page.evaluate("Object.defineProperty(document, 'fullscreenEnabled', {value: false})")
        self.page.locator("#openPanel").click()
        self.page.locator("#browserFullscreen").click()
        self.assertTrue(self.page.locator("#restoreControls").is_visible())
        self.assertIn("不支持全屏", self.page.locator("#modeNotice").inner_text())
        self.page.locator("#restoreControls").click()
        self.assertTrue(self.page.locator("#openPanel").is_visible())


if __name__ == "__main__":
    unittest.main(verbosity=2)
