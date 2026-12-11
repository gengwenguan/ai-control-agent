#!/usr/bin/env python3
"""Verify the production Web diagnostic queue against an independent HTTPS endpoint."""
import json
import threading
import unittest
from http.server import ThreadingHTTPServer

from playwright.sync_api import sync_playwright
import control_fixture
import web_restart


class Handler(web_restart.Handler):
    records = {}
    requests = []
    lock = threading.Lock()

    def respond(self, body, mime="application/json", code=200, headers=None):
        if self.path == "/api/v1/status":
            status = json.loads(body)
            status["diagnostics"] = {"web": "/api/v1/diagnostics/web"}
            status["app"] = {"versionName": "test", "versionCode": 1}
            body = json.dumps(status).encode()
        super().respond(body, mime, code, headers)

    def do_POST(self):
        if self.path != "/api/v1/diagnostics/web":
            return super().do_POST()
        self.instance = web_restart.Fixture.instance
        raw = self.rfile.read(int(self.headers["Content-Length"]))
        assert len(raw) <= 16 * 1024
        batch = json.loads(raw)
        with self.lock:
            self.records.setdefault(batch["batchId"], batch)
            self.requests.append(batch["batchId"])
        self.respond(json.dumps({"accepted": True, "batchId": batch["batchId"]}).encode())


class WebDiagnosticsTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        web_restart.PHONE = True
        cls.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        cls.tls = control_fixture.enable_tls(cls.server)
        threading.Thread(target=cls.server.serve_forever, daemon=True).start()
        cls.playwright = sync_playwright().start()
        cls.browser = cls.playwright.chromium.launch(headless=True)

    @classmethod
    def tearDownClass(cls):
        cls.browser.close()
        cls.playwright.stop()
        cls.server.shutdown()
        cls.server.server_close()
        cls.tls.cleanup()

    def setUp(self):
        Handler.records = {}
        Handler.requests = []
        self.context = self.browser.new_context(ignore_https_errors=True)
        # Keep the real screenshot app running while testing diagnostics independently.
        self.context.add_init_script("localStorage.setItem('phone-control-screen-mode','jpeg')")
        self.page = self.context.new_page()
        self.errors = []
        self.page.on("pageerror", lambda error: self.errors.append(str(error)))
        self.page.clock.install()
        self.page.goto(f"https://127.0.0.1:{self.server.server_port}/")
        self.page.wait_for_selector("#screenImage:visible")
        self.page.evaluate("""webDiagnostics.configure({
          instanceId:'fixture',app:{versionName:'test',versionCode:1},
          diagnostics:{web:'/api/v1/diagnostics/web'}
        })""")
        self.page.wait_for_function("document.querySelector('#diagnosticStatus').textContent.startsWith('已上传')")
        Handler.records = {}
        Handler.requests = []

    def tearDown(self):
        self.context.close()
        self.assertEqual([], self.errors)

    def cache(self):
        return self.page.evaluate("""Object.keys(localStorage)
          .filter(k=>k.startsWith('phone-control-diagnostic-'))
          .map(k=>JSON.parse(localStorage.getItem(k)))""")

    def test_periodic_summary_and_immediate_error_are_filtered(self):
        self.page.evaluate("""webDiagnostics.record('moq',{
          peerId:'peer',seq:9,reason:'failed https://example.invalid/?token=secret',
          token:'secret',text:'private-input',image:'private-image'
        });webDiagnostics.count('received',30);webDiagnostics.count('drawn',28)""")
        self.page.clock.run_for(30000)
        self.page.wait_for_function("document.querySelector('#diagnosticStatus').textContent.startsWith('已上传')")
        self.assertTrue(Handler.records)
        batch = next(iter(Handler.records.values()))
        self.assertEqual(30, batch["summary"]["received"])
        self.assertEqual(28, batch["summary"]["drawn"])
        event = next(event for event in batch["events"] if event["kind"] == "moq")
        self.assertEqual("failed [url]", event["reason"])
        self.assertFalse({"token", "text", "image"} & event.keys())
        Handler.records = {}
        self.page.evaluate("webDiagnostics.record('moq',{phase:'failed',code:65},true)")
        self.page.clock.run_for(2200)
        self.page.wait_for_function("!Object.keys(localStorage).some(k=>k.startsWith('phone-control-diagnostic-'))")
        self.assertTrue(any(e.get("code") == 65 for b in Handler.records.values() for e in b["events"]))

    def test_failed_post_survives_reload_and_online_retries(self):
        self.page.route("**/api/v1/diagnostics/web", lambda route: route.abort())
        self.page.evaluate("webDiagnostics.record('moq',{phase:'failed'},true)")
        self.page.clock.run_for(2200)
        self.page.wait_for_function("document.querySelector('#diagnosticStatus').textContent==='待补传，已缓存'")
        batch_ids = {batch["batchId"] for batch in self.cache()}
        self.assertTrue(batch_ids)
        self.page.reload()
        self.page.wait_for_selector("#screenImage:visible")
        self.page.unroute("**/api/v1/diagnostics/web")
        self.page.evaluate("""webDiagnostics.configure({diagnostics:{web:'/api/v1/diagnostics/web'}});
          dispatchEvent(new Event('online'))""")
        self.page.wait_for_function("!Object.keys(localStorage).some(k=>k.startsWith('phone-control-diagnostic-'))")
        self.assertTrue(batch_ids <= Handler.records.keys())

    def test_urgent_failure_preserves_state_before_player_cleanup(self):
        self.page.evaluate("""window.failureState={
            lastFrameAgeMs:2100,decodeQueueSize:3,pendingActions:2};
          webDiagnostics.configure({diagnostics:{web:'/api/v1/diagnostics/web'}},()=>failureState);
          webDiagnostics.record('recovery',{phase:'restart',reason:'fixture stall'},true);
          failureState={lastFrameAgeMs:0,decodeQueueSize:0,pendingActions:0}""")
        self.page.clock.run_for(2200)
        self.page.wait_for_function("!Object.keys(localStorage).some(k=>k.startsWith('phone-control-diagnostic-'))")
        failed = next(e for b in Handler.records.values() for e in b["events"] if e["kind"] == "recovery")
        self.assertEqual(2100, failed["lastFrameAgeMs"])
        self.assertEqual(3, failed["decodeQueueSize"])
        self.assertEqual(2, failed["pendingActions"])
        summary = next(b["summary"] for b in Handler.records.values()
                       if any(e["kind"] == "recovery" for e in b["events"]))
        self.assertEqual(0, summary["lastFrameAgeMs"])

    def test_beacon_stays_cached_until_receipt_and_deduplicates(self):
        self.page.evaluate("webDiagnostics.record('moq',{peerId:'peer'});dispatchEvent(new Event('pagehide'))")
        cached = self.cache()
        self.assertTrue(cached)
        ids = {batch["batchId"] for batch in cached}
        self.page.wait_for_timeout(200)
        self.assertTrue(ids <= Handler.records.keys())
        self.page.evaluate("webDiagnostics.flush()")
        self.page.wait_for_function("!Object.keys(localStorage).some(k=>k.startsWith('phone-control-diagnostic-'))")
        self.assertEqual(ids, Handler.records.keys())
        self.assertTrue(all(Handler.requests.count(batch_id) == 2 for batch_id in ids))

    def test_offline_cache_has_batch_and_byte_limits(self):
        self.context.set_offline(True)
        self.page.evaluate("""async()=>{
          for(let i=0;i<20;i++){
            webDiagnostics.record('error',{reason:'x'.repeat(256)});
            await webDiagnostics.flush();
          }
        }""")
        cached = self.cache()
        self.assertGreater(len(cached), 0)
        self.assertLessEqual(len(cached), 12)
        self.assertLessEqual(sum(len(json.dumps(batch, ensure_ascii=False).encode()) for batch in cached), 128 * 1024)
        self.context.set_offline(False)
        self.page.evaluate("dispatchEvent(new Event('online'))")
        self.page.wait_for_function("!Object.keys(localStorage).some(k=>k.startsWith('phone-control-diagnostic-'))")


if __name__ == "__main__":
    unittest.main(verbosity=2)
