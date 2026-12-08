#!/usr/bin/env python3
"""Check the production viewer's live metrics against independent timed media fixtures."""
import threading
import unittest
from http.server import ThreadingHTTPServer

from playwright.sync_api import sync_playwright
import control_fixture
import web_multitouch
import web_restart
from web_video_recovery import Handler, VIDEO_FIXTURE


# Device clock is exactly browser monotonic time + 1,000,000 ms. Status adds
# 120 ms of server work; the known symmetric transport is 8 ms each way.
# JPEG is sampled 40 ms before requesting, then takes 20 ms to arrive.
METRICS_FIXTURE = """
window.metricsFixture={clock:true,timestamp:true,serverMs:120,oneWayMs:8,offsetMs:0,
  statusFail:false,jpegPause:false,jpegSequence:0};
const metricsNativeFetch=window.fetch;
window.fetch=async (path,options={})=>{
  const start=performance.now(), status=String(path).endsWith('/api/v1/status'),
    jpeg=String(path).endsWith('/api/v1/screen/latest.jpg');
  if(status && metricsFixture.statusFail) return new Response('{}',{status:503});
  if(jpeg && metricsFixture.jpegPause) return new Response(null,{status:304});
  if(jpeg) {
    options={...options,headers:new Headers(options.headers)};
    options.headers.delete('If-None-Match');
  }
  const response=await metricsNativeFetch(path,options);
  if(status) {
    const body=await response.json();
    await new Promise(resolve=>setTimeout(resolve,metricsFixture.serverMs+2*metricsFixture.oneWayMs));
    const end=performance.now();
    if(metricsFixture.clock) body.clock={
      receiveTimeUs:String(1000000000+Math.round((start+metricsFixture.oneWayMs+metricsFixture.offsetMs)*1000)),
      sendTimeUs:String(1000000000+Math.round((end-metricsFixture.oneWayMs+metricsFixture.offsetMs)*1000))};
    return new Response(JSON.stringify(body),{status:response.status,headers:response.headers});
  }
  if(jpeg && response.ok) {
    const blob=await response.blob(),headers=new Headers(response.headers);
    const meta=JSON.parse(headers.get('X-Frame-Metadata'));
    if(metricsFixture.timestamp) meta.sampledAtMonotonicUs=String(1000000000+Math.round((start-40+metricsFixture.offsetMs)*1000));
    headers.set('X-Frame-Metadata',JSON.stringify(meta));
    headers.set('ETag',String(++metricsFixture.jpegSequence));
    await new Promise(resolve=>setTimeout(resolve,20));
    return new Response(blob,{status:response.status,headers});
  }
  return response;
};
"""

# Keep action traffic on the actual TLS fixture. Only clock replies use a known
# browser-relative time domain matching the synthetic video/JPEG media.
WSS_CLOCK_FIXTURE = """
window.clockFixture={sockets:[],samples:[],serverMs:120,oneWayMs:2,drop:false,
  active:0,maxActive:0,busyProbes:0,actionIds:new Set()};
const ClockNativeSocket=window.WebSocket;
window.WebSocket=class extends EventTarget {
  static CONNECTING=0;static OPEN=1;static CLOSING=2;static CLOSED=3;
  constructor(url,protocols) {
    super();
    if(!String(url).endsWith('/api/v1/control')) return new ClockNativeSocket(url,protocols);
    this.socket=new ClockNativeSocket(url,protocols);clockFixture.sockets.push(this);
    for(const name of ['open','close','error','message']) this.socket.addEventListener(name,event=>{
      if(name!=='message') {this.dispatchEvent(new Event(name));return;}
      const body=JSON.parse(event.data);
      if(body.type==='ready') body.clockSync=true;
      if(body.type==='result') clockFixture.actionIds.delete(body.requestId);
      this.dispatchEvent(new MessageEvent('message',{data:JSON.stringify(body)}));
    });
  }
  get readyState(){return this.socket.readyState;}
  get bufferedAmount(){return this.socket.bufferedAmount;}
  send(value) {
    if(!value.startsWith('clock:')) {
      if(value!=='ping') clockFixture.actionIds.add(JSON.parse(value).body.requestId);
      this.socket.send(value);return;
    }
    const id=value.slice(6),start=performance.now(),offset=metricsFixture.offsetMs;
    clockFixture.samples.push({id,at:start});
    if(clockFixture.actionIds.size) clockFixture.busyProbes++;
    if(clockFixture.drop) return;
    clockFixture.active++;clockFixture.maxActive=Math.max(clockFixture.maxActive,clockFixture.active);
    setTimeout(()=>{
      const end=performance.now();clockFixture.active--;
      this.dispatchEvent(new MessageEvent('message',{data:JSON.stringify({
        type:'clock',id,instanceId:'instance-a',
        receiveTimeUs:String(1000000000+Math.round((start+clockFixture.oneWayMs+offset)*1000)),
        sendTimeUs:String(1000000000+Math.round((end-clockFixture.oneWayMs+offset)*1000))})}));
    },clockFixture.serverMs+2*clockFixture.oneWayMs);
  }
  close(){this.socket.close();}
};
"""


class WebLiveMetricsTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        web_restart.PHONE = True
        web_multitouch.WSS = True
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
        web_multitouch.Fixture.reset()
        web_restart.Fixture.instance = "instance-a"
        web_restart.Fixture.max_touch_points = 10
        self.context = self.browser.new_context(viewport={"width": 390, "height": 844},
                                               has_touch=True, ignore_https_errors=True)
        self.context.add_init_script(VIDEO_FIXTURE.replace("4+header.length+1", "4+header.length+4096"))
        self.context.add_init_script(METRICS_FIXTURE)
        if getattr(self, "wss_clock", False):
            self.context.add_init_script(WSS_CLOCK_FIXTURE)
        self.page = self.context.new_page()
        self.errors = []
        self.page.on("pageerror", lambda error: self.errors.append(str(error)))
        self.page.goto(f"https://127.0.0.1:{self.server.server_port}/")
        self.page.wait_for_selector("#screenVideo:visible")
        self.page.wait_for_function("()=>document.querySelector('#liveLatency').textContent.includes('ms')")

    def tearDown(self):
        self.context.close()
        self.assertEqual([], self.errors)

    def value(self, selector):
        return self.page.locator(selector).evaluate("el=>parseFloat(el.textContent.replace('≈',''))")

    def jpeg(self):
        web_restart.select_setting(self.page, "#screenMode", "jpeg")
        self.page.wait_for_selector("#screenImage:visible")

    def test_clock_excludes_server_processing_and_video_delay_tracks_transport(self):
        self.page.wait_for_timeout(3300)
        baseline = self.value("#liveLatency")
        self.assertTrue(0 <= baseline < 60, baseline)
        error = self.page.locator("#clockStatus").inner_text()
        self.assertRegex(error, r"约 ±(?:8|9|10) ms")
        self.page.evaluate("videoFixture.delayMs=100")
        self.page.wait_for_timeout(3300)
        delayed = self.value("#liveLatency")
        self.assertTrue(75 <= delayed - baseline <= 125, (baseline, delayed))
        self.assertTrue(20 < self.value("#liveFrameRate") < 32)
        self.assertGreater(self.value("#liveBitrate"), 500)

    def test_jpeg_uses_capture_time_not_request_time_and_excludes_protocol_bytes(self):
        self.jpeg()
        self.page.wait_for_timeout(3300)
        self.assertTrue(55 < self.value("#liveLatency") < 110)
        local = self.value("#frameLatencyStatus")
        self.assertGreater(self.value("#liveLatency") - local, 25)
        self.assertTrue(3 < self.value("#liveFrameRate") < 6)
        self.assertTrue(5 < self.value("#liveBitrate") < 20)

    def test_missing_clock_or_timestamp_never_reports_local_time_as_end_to_end(self):
        self.jpeg()
        self.page.evaluate("metricsFixture.clock=false")
        self.page.wait_for_function("()=>document.querySelector('#clockStatus').textContent==='等待校准'")
        self.assertEqual("—", self.page.locator("#liveLatency").inner_text())
        self.page.evaluate("metricsFixture.clock=true;metricsFixture.timestamp=false")
        self.page.wait_for_function("()=>document.querySelector('#clockStatus').textContent.includes('±')")
        self.page.wait_for_timeout(700)
        self.assertEqual("—", self.page.locator("#liveLatency").inner_text())
        self.assertGreater(self.value("#liveFrameRate"), 0)

    def test_dropped_video_contributes_bytes_but_not_displayed_frames(self):
        self.page.wait_for_timeout(3300)
        self.page.evaluate("videoFixture.delayMs=1500")
        self.page.wait_for_selector("#screenVideo", state="hidden")
        self.page.wait_for_timeout(900)
        self.assertEqual("—", self.page.locator("#liveLatency").inner_text())
        self.assertEqual(0, self.value("#liveFrameRate"))
        self.assertGreater(self.value("#liveBitrate"), 0)

    def test_jpeg_304_stops_rates_and_clears_latency(self):
        self.jpeg()
        self.page.wait_for_timeout(800)
        self.page.evaluate("metricsFixture.jpegPause=true")
        self.page.wait_for_timeout(3800)
        self.assertEqual("—", self.page.locator("#liveLatency").inner_text())
        self.assertEqual(0, self.value("#liveFrameRate"))
        self.assertEqual(0, self.value("#liveBitrate"))

    def test_hidden_disconnect_and_instance_change_clear_old_samples(self):
        self.page.evaluate("""Object.defineProperty(document,'hidden',{configurable:true,value:true});
          document.dispatchEvent(new Event('visibilitychange'));""")
        self.assertEqual("—", self.page.locator("#liveLatency").inner_text())
        self.assertEqual(0, self.value("#liveBitrate"))
        self.page.evaluate("delete document.hidden;document.dispatchEvent(new Event('visibilitychange'))")
        self.page.wait_for_selector("#screenVideo:visible")
        self.page.wait_for_function("()=>document.querySelector('#liveLatency').textContent.includes('ms')")
        self.page.evaluate("metricsFixture.statusFail=true;videoFixture.sockets.at(-1).close()")
        self.assertEqual("—", self.page.locator("#liveLatency").inner_text())
        self.jpeg()
        self.page.evaluate("metricsFixture.jpegPause=true;metricsFixture.statusFail=false")
        web_restart.Fixture.instance = "instance-b"
        self.page.wait_for_function("()=>document.querySelector('#errorMessage').textContent.includes('已重启')")
        self.assertEqual("—", self.page.locator("#liveLatency").inner_text())
        self.assertEqual(0, self.value("#liveBitrate"))

    def test_overlay_fits_small_landscape_focus_and_passes_pointer_input(self):
        for width, height in ((320, 568), (844, 390), (390, 844)):
            self.page.set_viewport_size({"width": width, "height": height})
            self.page.wait_for_timeout(80)
            rect = self.page.locator(".live-metrics").bounding_box()
            shell = self.page.locator("#screenShell").bounding_box()
            self.assertGreater(rect["width"], 0)
            self.assertLessEqual(rect["x"] + rect["width"], shell["x"] + shell["width"])
            self.assertLessEqual(rect["y"] + rect["height"], shell["y"] + shell["height"])
        self.page.locator("#focusMode").click()
        self.assertTrue(self.page.locator(".live-metrics").is_visible())
        self.assertEqual("none", self.page.locator(".live-metrics").evaluate("el=>getComputedStyle(el).pointerEvents"))
        alpha = self.page.locator(".live-metrics").evaluate("el=>getComputedStyle(el).backgroundColor")
        self.assertIn("0.18", alpha)
        rect = self.page.locator("#liveLatency").bounding_box()
        self.page.mouse.click(rect["x"] + 3, rect["y"] + 3)
        self.page.wait_for_function("()=>document.querySelector('#dragStatus').textContent==='未开始'")
        self.assertEqual(1, sum(a.get("phase") == "start" for a in web_multitouch.Fixture.actions))
        self.assertIsNone(web_multitouch.Fixture.drag_id)


class WebClockSyncTest(unittest.TestCase):
    wss_clock = True
    setUpClass = classmethod(WebLiveMetricsTest.setUpClass.__func__)
    tearDownClass = classmethod(WebLiveMetricsTest.tearDownClass.__func__)
    setUp = WebLiveMetricsTest.setUp
    tearDown = WebLiveMetricsTest.tearDown
    value = WebLiveMetricsTest.value
    jpeg = WebLiveMetricsTest.jpeg

    def synced(self):
        self.page.wait_for_function("()=>document.querySelector('#clockStatus').textContent.startsWith('WSS')")

    def test_serial_burst_excludes_worker_time_and_uses_heartbeat(self):
        self.synced()
        self.page.wait_for_function("()=>clockFixture.samples.length>=4")
        self.assertEqual(1, self.page.evaluate("clockFixture.maxActive"))
        self.assertRegex(self.page.locator("#clockStatus").inner_text(), r"WSS · 约 ±(?:2|3) ms")
        self.assertLess(self.value("#liveLatency"), 60)
        samples = self.page.evaluate("clockFixture.samples")
        self.assertEqual(4, len(samples))
        self.assertEqual(4, len({sample["id"] for sample in samples}))
        self.page.wait_for_function("()=>clockFixture.samples.length>=5")
        self.assertEqual(0, self.page.evaluate("clockFixture.busyProbes"))

    def test_missing_http_clock_preserves_wss_calibration(self):
        self.synced()
        self.page.evaluate("metricsFixture.clock=false")
        self.page.wait_for_timeout(2600)
        self.assertTrue(self.page.locator("#clockStatus").inner_text().startswith("WSS"))
        self.assertLess(self.value("#liveLatency"), 60)

    def test_clock_discontinuity_replaces_old_bounds(self):
        self.synced()
        self.jpeg()
        self.page.wait_for_timeout(700)
        self.page.evaluate("metricsFixture.offsetMs=1000")
        self.page.wait_for_timeout(3600)
        self.assertTrue(55 < self.value("#liveLatency") < 110)
        self.assertTrue(self.page.locator("#clockStatus").inner_text().startswith("WSS"))

    def test_hidden_cancels_burst_and_ignores_late_reply(self):
        self.synced()
        count = self.page.evaluate("clockFixture.samples.length")
        self.page.evaluate("""Object.defineProperty(document,'hidden',{configurable:true,value:true});
          document.dispatchEvent(new Event('visibilitychange'));""")
        self.page.wait_for_timeout(2400)
        self.assertEqual(count, self.page.evaluate("clockFixture.samples.length"))
        self.assertEqual("等待校准", self.page.locator("#clockStatus").inner_text())
        self.assertEqual("—", self.page.locator("#liveLatency").inner_text())
        self.page.evaluate("delete document.hidden;document.dispatchEvent(new Event('visibilitychange'))")
        self.synced()

    def test_timeout_late_reply_and_disconnect_fall_back_without_replaying_actions(self):
        self.synced()
        self.page.wait_for_function("()=>clockFixture.samples.length>=4")
        self.page.evaluate("clockFixture.serverMs=3000")
        self.page.wait_for_timeout(4200)
        self.assertEqual(1, self.page.evaluate("clockFixture.sockets.length"))
        self.page.evaluate("clockFixture.sockets[0].close()")
        self.page.wait_for_timeout(100)
        self.assertTrue(self.page.locator("#clockStatus").inner_text().startswith("HTTP"))
        self.assertEqual([], web_multitouch.Fixture.actions)

    def test_busy_drag_skips_probes_and_preserves_actions(self):
        self.synced()
        web_multitouch.Fixture.move_delay = 3
        rect = self.page.locator("#screenShell").bounding_box()
        x, y = rect["x"] + rect["width"] / 2, rect["y"] + rect["height"] / 2
        self.page.mouse.move(x, y)
        self.page.mouse.down()
        self.page.wait_for_timeout(100)
        self.page.mouse.move(x + 10, y + 20)
        self.page.wait_for_function("()=>clockFixture.actionIds.size>0")
        probes = self.page.evaluate("clockFixture.samples.length")
        self.page.wait_for_timeout(2300)
        self.assertEqual(probes, self.page.evaluate("clockFixture.samples.length"))
        self.page.mouse.up()
        self.page.wait_for_function("()=>document.querySelector('#dragStatus').textContent==='未开始'")
        self.assertEqual(0, self.page.evaluate("clockFixture.busyProbes"))
        self.assertEqual(1, sum(a.get("phase") == "start" for a in web_multitouch.Fixture.actions))
        self.assertIsNone(web_multitouch.Fixture.drag_id)
        self.assertEqual([], web_multitouch.Fixture.http_actions)


if __name__ == "__main__":
    unittest.main(verbosity=2)
