#!/usr/bin/env python3
"""Exercise phone media volume controls with production Web assets over HTTP/WSS."""
import json
import threading
import unittest
from http.server import ThreadingHTTPServer

from playwright.sync_api import sync_playwright
import control_fixture
import web_multitouch
import web_restart

Fixture = web_multitouch.Fixture


class Handler(web_multitouch.Handler):
    def respond(self, body, mime="application/json", code=200, headers=None):
        if self.path == "/api/v1/status":
            status = json.loads(body)
            status["controlConnected"] = False  # Volume is independent of accessibility.
            if Fixture.volume is not None:
                status["mediaVolume"] = dict(Fixture.volume)
            body = json.dumps(status).encode()
            Fixture.status_seen.set()
            assert Fixture.status_gate.wait(8)
        super().respond(body, mime, code, headers)

    def do_POST(self):
        if self.path != "/api/v1/actions/volume":
            return super().do_POST()
        self.instance = web_restart.Fixture.instance
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        Fixture.actions.append({"path": self.path, **body})
        Fixture.http_actions.append(body)
        self.volume(body)

    def volume(self, body):
        Fixture.volume_seen.set()
        assert Fixture.volume_gate.wait(8)
        if Fixture.volume_error:
            return self.respond(json.dumps({"detail": Fixture.volume_error}).encode(), code=403)
        if not Fixture.no_change:
            step = {"UP": 1, "DOWN": -1}[body["direction"]]
            Fixture.volume["level"] = max(Fixture.volume["min"],
                                         min(Fixture.volume["max"], Fixture.volume["level"] + step))
        self.respond(json.dumps({"requestId": body["requestId"], "status": "completed",
                                 "mediaVolume": Fixture.volume}).encode())


class WebVolumeTest(unittest.TestCase):
    wss = False

    @classmethod
    def setUpClass(cls):
        cls.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        cls.tls = control_fixture.enable_tls(cls.server) if cls.wss else None
        threading.Thread(target=cls.server.serve_forever, daemon=True).start()
        cls.playwright = sync_playwright().start()
        cls.browser = cls.playwright.chromium.launch(headless=True)

    @classmethod
    def tearDownClass(cls):
        cls.browser.close()
        cls.playwright.stop()
        cls.server.shutdown()
        cls.server.server_close()
        if cls.tls:
            cls.tls.cleanup()

    def setUp(self):
        Fixture.reset()
        Fixture.volume = {"available": True, "level": 7, "min": 0, "max": 15, "reason": None}
        Fixture.volume_gate, Fixture.volume_seen = threading.Event(), threading.Event()
        Fixture.status_gate, Fixture.status_seen = threading.Event(), threading.Event()
        Fixture.volume_gate.set()
        Fixture.status_gate.set()
        Fixture.volume_error = ""
        Fixture.no_change = False
        web_restart.PHONE = True
        web_restart.Fixture.instance = "instance-a"
        web_multitouch.WSS = self.wss
        self.context = self.browser.new_context(viewport={"width": 390, "height": 844},
                                               ignore_https_errors=self.wss)
        self.page = self.context.new_page()
        self.errors = []
        self.page.on("pageerror", lambda error: self.errors.append(str(error)))
        self.open()

    def open(self):
        scheme = "https" if self.wss else "http"
        self.page.goto(f"{scheme}://127.0.0.1:{self.server.server_port}/")
        self.page.wait_for_selector("#screenImage:visible")
        self.page.locator("#openPanel").click()

    def tearDown(self):
        Fixture.volume_gate.set()
        Fixture.status_gate.set()
        self.context.close()
        self.assertEqual([], self.errors)

    def level(self, value):
        self.page.wait_for_function(
            "v => document.querySelector('#mediaVolumeValue').textContent === v", arg=f"{value} / 15")

    def click_sequence(self, values):
        self.page.evaluate("""values => {
          for (const value of values) document.querySelector(value === 'UP' ? '#volumeUp' : '#volumeDown').click();
        }""", values)

    def test_single_step_and_external_volume_refresh(self):
        self.level(7)
        self.assertTrue(self.page.locator("#audioToggle").is_disabled())
        self.page.locator("#volumeUp").click()
        self.level(8)
        self.page.locator("#volumeDown").click()
        self.level(7)
        self.assertEqual(["UP", "DOWN"], [a["direction"] for a in Fixture.actions])
        self.assertEqual(self.wss, Fixture.wss_actions == 2)
        self.assertEqual(0 if self.wss else 2, len(Fixture.http_actions))
        Fixture.volume["level"] = 3
        self.level(3)

    def test_rapid_alternating_clicks_preserve_order_at_limit(self):
        Fixture.volume["level"] = 14
        self.level(14)
        sequence = ["UP", "UP", "DOWN", "UP", "DOWN", "DOWN"]
        self.click_sequence(sequence)
        self.level(13)
        self.assertEqual(sequence, [a["direction"] for a in Fixture.actions])
        self.assertEqual(13, Fixture.volume["level"])
        self.assertEqual(6, len({a["requestId"] for a in Fixture.actions}))
        self.assertTrue(all(a["instanceId"] == "instance-a" for a in Fixture.actions))

    def test_boundaries_and_system_unchanged_level(self):
        Fixture.volume["level"] = 15
        self.level(15)
        self.assertTrue(self.page.locator("#volumeUp").is_disabled())
        Fixture.volume["level"] = 0
        self.level(0)
        self.assertTrue(self.page.locator("#volumeDown").is_disabled())
        Fixture.no_change = True
        self.page.locator("#volumeUp").click()
        self.assertTrue(Fixture.volume_seen.wait(3))
        self.page.wait_for_function("document.querySelector('#volumeDown').disabled === true")
        self.level(0)
        self.assertEqual(0, Fixture.volume["level"])

    def test_unsupported_and_fixed_volume_devices(self):
        Fixture.volume.update(available=False, reason="Fixed volume")
        self.page.wait_for_function("document.querySelector('#mediaVolumeStatus').textContent === 'Fixed volume'")
        self.assertTrue(self.page.locator("#volumeUp").is_disabled())
        self.assertTrue(self.page.locator("#volumeDown").is_disabled())
        for phone, volume in [(True, None), (False, Fixture.volume)]:
            web_restart.PHONE, Fixture.volume = phone, volume
            self.open()
            self.assertTrue(self.page.locator("#mediaVolumeRow").is_hidden())
        self.assertEqual([], Fixture.actions)

    def test_failure_discards_queued_clicks_without_retry(self):
        Fixture.volume_gate.clear()
        Fixture.volume_error = "Volume denied"
        self.click_sequence(["UP", "UP", "DOWN"])
        self.assertTrue(Fixture.volume_seen.wait(3))
        Fixture.volume_gate.set()
        self.page.wait_for_function("document.querySelector('#mediaVolumeStatus').textContent === 'Volume denied'")
        self.assertEqual(1, len(Fixture.actions))
        self.assertEqual(7, Fixture.volume["level"])
        Fixture.volume_error = ""
        self.page.locator("#volumeDown").click()
        self.level(6)
        self.assertEqual(2, len(Fixture.actions))

    def test_older_status_cannot_overwrite_adjusted_level(self):
        Fixture.status_seen.clear()
        Fixture.status_gate.clear()
        self.assertTrue(Fixture.status_seen.wait(4))
        self.page.locator("#volumeUp").click()
        self.level(8)
        Fixture.status_gate.set()
        self.page.wait_for_timeout(300)
        self.assertEqual("8 / 15", self.page.locator("#mediaVolumeValue").text_content())


class WebVolumeWssTest(WebVolumeTest):
    wss = True


if __name__ == "__main__":
    unittest.main()
