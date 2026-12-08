#!/usr/bin/env python3
"""Exercise real browser multi-touch against a local API fixture, never a device."""
import argparse
import json
import threading
import unittest
from http.server import ThreadingHTTPServer

from playwright.sync_api import sync_playwright
import web_restart
import control_fixture

WSS = False


class Fixture:
    actions = []
    pointers = []
    drag_id = None
    touch_starts = 0
    gate = threading.Event()
    start_seen = threading.Event()
    action_lock = threading.Lock()

    @classmethod
    def reset(cls):
        cls.actions = []
        cls.pointers = []
        cls.drag_id = None
        cls.touch_starts = 0
        cls.gate.set()
        cls.start_seen.clear()
        cls.wss_actions = 0
        cls.http_actions = []
        cls.outstanding = 0
        cls.max_outstanding = 0
        cls.move_delay = 0
        cls.supersede = False
        cls.superseded = 0
        cls.drop_reply = False


class Handler(web_restart.Handler):
    def do_GET(self):
        if WSS and self.path == "/api/v1/control":
            self.instance = web_restart.Fixture.instance
            control_fixture.serve_control(self, Fixture, self.instance)
        elif self.path == "/api/v1/drag":
            self.instance = web_restart.Fixture.instance
            self.respond(json.dumps({"active": Fixture.drag_id is not None,
                                     "drag": {"dragId": Fixture.drag_id}}).encode())
        else:
            super().do_GET()

    def do_POST(self):
        self.instance = web_restart.Fixture.instance
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        if self.path.startswith("/api/v1/actions/"):
            Fixture.http_actions.append({"path": self.path, **body})
        if self.path != "/api/v1/actions/drag":
            if "/actions/" in self.path:
                Fixture.actions.append({"path": self.path, **body})
            self.respond(b'{"status":"submitted"}')
            return
        assert body["instanceId"] == self.instance
        assert body["dragId"]
        Fixture.actions.append(body)
        with Fixture.action_lock:
            self.drag(body)

    def respond(self, body, mime="application/json", code=200, headers=None):
        if hasattr(self, "ws_reply"):
            self.ws_reply(body, code=code)
        else:
            super().respond(body, mime, code, headers)

    def drag(self, body):
        if body["phase"] == "start":
            Fixture.drag_id = body["dragId"]
            Fixture.start_seen.set()
            assert Fixture.gate.wait(8), "Test did not release delayed start"
        elif body["dragId"] != Fixture.drag_id:
            self.respond(b'{"code":"drag_not_active"}', code=409)
            return
        if body["phase"] == "end":
            Fixture.pointers = []
            Fixture.drag_id = None
            Fixture.touch_starts = 0
        else:
            pointers = body.get("pointers", [{"id": 0, "point": body.get("point")}])
            assert 1 <= len(pointers) <= web_restart.Fixture.max_touch_points
            assert len({p["id"] for p in pointers}) == len(pointers)
            assert all(0 <= p["point"][axis] <= 1 for p in pointers for axis in ("x", "y"))
            previous_ids = {p["id"] for p in Fixture.pointers}
            target_ids = {p["id"] for p in pointers}
            starts = (Fixture.touch_starts + len(target_ids - previous_ids)
                      if target_ids & previous_ids else len(target_ids))
            limit = web_restart.Fixture.max_touch_starts
            if limit is not None and starts > limit:
                self.respond(json.dumps({
                    "code": "touch_limit_reached",
                    "detail": "本次连续操作的按下次数已达上限，请全部松开后重试",
                    "drag": {"pointers": Fixture.pointers, "remainingTouchStarts": limit - Fixture.touch_starts},
                }).encode(), code=409)
                return
            Fixture.touch_starts = starts
            Fixture.pointers = pointers
        self.respond(json.dumps({"drag": {"pointers": Fixture.pointers,
                                         "point": Fixture.pointers[0]["point"] if Fixture.pointers else None}}).encode())


class WebMultitouchTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        web_restart.PHONE = True
        web_restart.Fixture.max_touch_points = 10
        web_restart.Fixture.max_touch_starts = 10
        cls.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        cls.tls = control_fixture.enable_tls(cls.server) if WSS else None
        threading.Thread(target=cls.server.serve_forever, daemon=True).start()
        cls.playwright = sync_playwright().start()
        cls.browser = cls.playwright.chromium.launch(headless=True)

    @classmethod
    def tearDownClass(cls):
        Fixture.gate.set()
        cls.browser.close()
        cls.playwright.stop()
        cls.server.shutdown()
        cls.server.server_close()
        if cls.tls:
            cls.tls.cleanup()

    def setUp(self):
        Fixture.reset()
        web_restart.Fixture.instance = "instance-a"
        web_restart.Fixture.max_touch_points = 10
        web_restart.Fixture.max_touch_starts = 10
        self.page = self.browser.new_page(viewport={"width": 1000, "height": 900}, has_touch=True,
                                          ignore_https_errors=WSS)
        self.errors = []
        self.page.on("pageerror", lambda error: self.errors.append(str(error)))
        self.page.expose_function("fixtureEmpty", lambda: Fixture.drag_id is None and not Fixture.pointers)
        self.page.expose_function("fixtureX", lambda: Fixture.pointers[0]["point"]["x"] if Fixture.pointers else None)
        self.page.goto(f"{'https' if WSS else 'http'}://127.0.0.1:{self.server.server_port}/")
        self.page.wait_for_selector("#screenImage:visible")
        self.page.wait_for_function("document.querySelector('#frameStatus').textContent === '#1'")
        self.rect = self.page.locator("#screenImage").bounding_box()
        self.cdp = self.page.context.new_cdp_session(self.page)

    def tearDown(self):
        Fixture.gate.set()
        self.page.close()
        self.assertEqual([], self.errors)

    def touch(self, kind, ids, offset=0):
        points = [{"id": id_, "x": self.rect["x"] + self.rect["width"] * (0.1 + id_ * 0.07) + offset,
                   "y": self.rect["y"] + self.rect["height"] * 0.5} for id_ in ids]
        self.cdp.send("Input.dispatchTouchEvent", {"type": kind, "touchPoints": points})

    def holding(self, count):
        self.page.wait_for_function("document.querySelector('#dragStatus').textContent === '按住中'")
        self.assertEqual(count, len(Fixture.pointers), Fixture.actions)
        self.assertIsNotNone(Fixture.drag_id)

    def ended(self):
        self.page.wait_for_function("document.querySelector('#dragStatus').textContent === '未开始'")
        self.page.wait_for_function("async () => await window.fixtureEmpty()")
        self.assertEqual([], Fixture.pointers)
        self.assertIsNone(Fixture.drag_id)

    def test_three_and_five_fingers_move_and_lift_independently(self):
        self.touch("touchStart", [1, 2, 3])
        self.holding(3)
        original = [p["id"] for p in Fixture.pointers]
        self.touch("touchMove", [1, 2, 3], 15)
        self.holding(3)
        moved = {p["id"]: p["point"] for p in Fixture.pointers}
        self.assertTrue(all(point["x"] > 0.1 for point in moved.values()))
        self.touch("touchEnd", [2], 15)
        self.holding(2)
        self.assertEqual([original[0], original[2]], [p["id"] for p in Fixture.pointers])
        self.assertFalse(any(a["phase"] == "end" for a in Fixture.actions))
        self.touch("touchStart", [1, 3, 4, 5, 6], 15)
        self.holding(5)
        self.assertEqual(original[0], Fixture.pointers[0]["id"])
        self.assertEqual(original[2], Fixture.pointers[1]["id"])
        self.touch("touchEnd", [])
        self.ended()
        self.assertEqual(1, sum(a["phase"] == "start" for a in Fixture.actions))
        self.assertEqual(1, sum(a["phase"] == "end" for a in Fixture.actions))

    def test_short_second_finger_press_survives_delayed_response(self):
        Fixture.gate.clear()
        self.touch("touchStart", [1])
        self.assertTrue(Fixture.start_seen.wait(3))
        self.touch("touchStart", [1, 2])
        self.touch("touchEnd", [2])
        Fixture.gate.set()
        self.holding(1)
        self.assertEqual([1, 2, 1], [len(a["pointers"]) for a in Fixture.actions])
        self.touch("touchEnd", [])
        self.ended()

    def test_motion_is_coalesced_without_losing_finger_edges(self):
        Fixture.gate.clear()
        self.touch("touchStart", [1])
        self.assertTrue(Fixture.start_seen.wait(3))
        for offset in range(1, 21):
            self.touch("touchMove", [1], offset)
        self.touch("touchStart", [1, 2], 20)
        self.touch("touchEnd", [2], 20)
        for offset in range(21, 41):
            self.touch("touchMove", [1], offset)
        Fixture.gate.set()
        self.holding(1)
        expected_x = 0.17 + 40 / self.rect["width"]
        # The fixture's source is 100 px wide. Movement within one source pixel
        # is intentionally coalesced, even when the browser moves by one pixel.
        expected_pixel = round(expected_x * 99)
        self.page.wait_for_function(
            "async pixel => Math.round((await window.fixtureX()) * 99) === pixel", arg=expected_pixel)
        self.assertLessEqual(len(Fixture.actions), 6, Fixture.actions)
        self.assertIn(2, [len(a["pointers"]) for a in Fixture.actions])
        self.assertEqual(expected_pixel, round(Fixture.pointers[0]["point"]["x"] * 99))
        self.touch("touchEnd", [])
        self.ended()

    def test_ten_fingers_and_backend_limit(self):
        self.touch("touchStart", list(range(1, 11)))
        self.holding(10)
        before = len(Fixture.actions)
        self.touch("touchStart", list(range(1, 12)))
        self.holding(10)
        self.assertEqual(before, len(Fixture.actions))
        self.assertIn("最多支持 10", self.page.locator("#errorMessage").inner_text())
        self.touch("touchEnd", [])
        self.ended()

    def test_touch_cancel_releases_all_fingers(self):
        self.touch("touchStart", [1, 2, 3])
        self.holding(3)
        self.touch("touchCancel", [])
        self.ended()
        self.assertEqual("end", Fixture.actions[-1]["phase"])

    def test_cumulative_limit_preserves_held_finger_and_resets_after_end(self):
        self.touch("touchStart", list(range(1, 11)))
        self.holding(10)
        original = Fixture.pointers[0]["id"]
        self.touch("touchEnd", list(range(2, 11)))
        self.holding(1)
        before = len(Fixture.actions)
        self.touch("touchStart", [1, 11])
        self.holding(1)
        self.assertEqual(before, len(Fixture.actions))
        self.assertEqual([original], [p["id"] for p in Fixture.pointers])
        self.assertEqual("本次连续操作的按下次数已达上限，请全部松开后重试",
                         self.page.locator("#errorMessage").inner_text())
        self.touch("touchMove", [1, 11], 10)
        self.holding(1)
        self.assertFalse(any(a["phase"] == "end" for a in Fixture.actions))
        self.touch("touchEnd", [])
        self.ended()
        self.touch("touchStart", list(range(2, 12)))
        self.holding(10)
        self.touch("touchEnd", [])
        self.ended()

    def test_server_limit_rejection_keeps_existing_touch_controllable(self):
        self.touch("touchStart", [1])
        self.holding(1)
        original = Fixture.pointers[0]["id"]
        # Simulate a caller using the cumulative allowance while this page holds.
        Fixture.touch_starts = 10
        self.touch("touchStart", [1, 2])
        self.holding(1)
        self.assertEqual([original], [p["id"] for p in Fixture.pointers])
        self.assertFalse(any(a["phase"] == "end" for a in Fixture.actions))
        previous_x = Fixture.pointers[0]["point"]["x"]
        self.touch("touchMove", [1, 2], 20)
        self.holding(1)
        self.assertGreater(Fixture.pointers[0]["point"]["x"], previous_x)
        self.touch("touchEnd", [])
        self.ended()

    def test_unlimited_backend_allows_repeated_replacement(self):
        web_restart.Fixture.max_touch_starts = None
        self.page.reload()
        self.page.wait_for_function("document.querySelector('#frameStatus').textContent === '#1'")
        self.rect = self.page.locator("#screenImage").bounding_box()
        self.touch("touchStart", [1])
        self.holding(1)
        original = Fixture.pointers[0]["id"]
        for _ in range(12):
            self.touch("touchStart", [1, 2])
            self.holding(2)
            self.touch("touchEnd", [2])
            self.holding(1)
            self.assertEqual(original, Fixture.pointers[0]["id"])
        self.assertEqual(13, Fixture.touch_starts)
        self.touch("touchEnd", [])
        self.ended()

    def test_escape_and_explicit_release_end_all_fingers(self):
        self.touch("touchStart", [1, 2, 3])
        self.holding(3)
        self.page.keyboard.press("Escape")
        self.ended()
        self.touch("touchEnd", [])
        self.touch("touchStart", [4, 5])
        self.holding(2)
        self.page.locator("#releaseDrag").click()
        self.ended()
        self.touch("touchEnd", [])

    def test_page_exit_releases_even_when_start_is_pending(self):
        Fixture.gate.clear()
        self.touch("touchStart", [1, 2, 3])
        self.assertTrue(Fixture.start_seen.wait(3))
        self.page.evaluate("window.dispatchEvent(new PageTransitionEvent('pagehide'))")
        Fixture.gate.set()
        self.ended()
        self.assertFalse(any(a["phase"] == "move" for a in Fixture.actions))
        self.touch("touchEnd", [])

    def test_old_single_point_backend_remains_compatible(self):
        web_restart.Fixture.max_touch_points = 1
        self.page.reload()
        self.page.wait_for_selector("#screenImage:visible")
        self.page.wait_for_function("document.querySelector('#frameStatus').textContent === '#1'")
        self.rect = self.page.locator("#screenImage").bounding_box()
        self.touch("touchStart", [1])
        self.holding(1)
        self.assertIn("point", Fixture.actions[0])
        self.assertNotIn("pointers", Fixture.actions[0])
        self.touch("touchMove", [1], 10)
        self.holding(1)
        self.touch("touchEnd", [])
        self.ended()
        web_restart.select_setting(self.page, "#swipeMode", "swipe")
        self.page.locator("#screenImage").click()
        self.page.wait_for_timeout(150)
        self.assertTrue(Fixture.actions[-1]["path"].endswith("/tap"))

    def test_wss_moves_send_while_previous_receipts_are_pending(self):
        if not WSS:
            self.skipTest("WSS fixture only")
        self.touch("touchStart", [1])
        self.holding(1)
        Fixture.move_delay = 0.08
        for offset in range(10, 61, 10):
            self.touch("touchMove", [1], offset)
            self.page.wait_for_timeout(20)
        self.touch("touchEnd", [])
        self.ended()
        self.assertGreater(Fixture.max_outstanding, 1)
        self.assertGreater(Fixture.wss_actions, 3)
        self.assertEqual([], Fixture.http_actions)
        self.assertTrue(all(a.get("durationMs") == 32 for a in Fixture.actions if a["phase"] == "move"))

    def test_wss_superseded_receipts_and_lost_start_never_replay_press(self):
        if not WSS:
            self.skipTest("WSS fixture only")
        self.touch("touchStart", [1])
        self.holding(1)
        Fixture.supersede = True
        for offset in range(10, 51, 10):
            self.touch("touchMove", [1], offset)
            self.page.wait_for_timeout(30)
        self.touch("touchEnd", [])
        self.ended()
        self.assertGreater(Fixture.superseded, 0)
        self.assertEqual([], Fixture.http_actions)
        before = len(Fixture.actions)
        Fixture.drop_reply = True
        self.touch("touchStart", [2])
        self.ended()
        after = Fixture.actions[before:]
        self.assertEqual(1, sum(a.get("phase") == "start" for a in after))
        self.assertFalse(any(a.get("phase") == "start" for a in Fixture.http_actions))
        self.touch("touchEnd", [])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--wss", action="store_true", help="Run the same cases through a local TLS control socket")
    WSS = parser.parse_args().wss
    unittest.main(argv=["web_multitouch.py"], verbosity=2)
