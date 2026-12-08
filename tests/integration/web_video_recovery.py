#!/usr/bin/env python3
"""Verify production video recovery with deterministic browser transport/decoder fixtures."""
import json
import threading
import unittest
from http.server import ThreadingHTTPServer

from playwright.sync_api import sync_playwright
import control_fixture
import web_multitouch
import web_restart


class Handler(web_multitouch.Handler):
    def respond(self, body, mime="application/json", code=200, headers=None):
        if self.path == "/api/v1/status":
            status = json.loads(body)
            status["video"] = {"available": True, "active": True, "subscribers": 1}
            body = json.dumps(status).encode()
        super().respond(body, mime, code, headers)


VIDEO_FIXTURE = """
window.videoFixture={sockets:[],draws:[],resets:0,failNew:false,delayMs:0,supported:true};
const NativeSocket=window.WebSocket;
window.WebSocket=class {
  static CONNECTING=0;static OPEN=1;static CLOSING=2;static CLOSED=3;
  constructor(url,protocols) {
    if(!String(url).endsWith('/api/v1/screen/video')) return new NativeSocket(url,protocols);
    this.url=url;this.readyState=0;this.sequence=0;this.acknowledged=0;this.key=true;this.deliveryAt=0;
    videoFixture.sockets.push(this);
    setTimeout(()=>{
      if(this.readyState===3) return;
      if(videoFixture.failNew) {this.close();return;}
      this.readyState=1;this.onopen?.(new Event('open'));
      this.timer=setInterval(()=>this.frame(),33);
    },10);
  }
  frame() {
    if(this.readyState!==1 || this.sequence-this.acknowledged>=3) return;
    const sequence=++this.sequence;
    const meta={type:'frame',version:1,instanceId:'instance-a',sequence:String(sequence),
      generation:'1',screenEpoch:'1',codec:'avc1.42001e',
      sourceWidth:100,sourceHeight:100,width:64,height:64,
      timestampUs:String(1000000000+Math.round(performance.now()*1000)),
      keyFrame:this.key};
    this.key=false;
    const header=new TextEncoder().encode(JSON.stringify(meta));
    const packet=new Uint8Array(4+header.length+1);
    new DataView(packet.buffer).setUint32(0,header.length);
    packet.set(header,4);packet[packet.length-1]=1;
    const now=performance.now();
    this.deliveryAt=Math.max(now+videoFixture.delayMs,this.deliveryAt+1);
    setTimeout(()=>{
      if(this.readyState===1) this.onmessage?.(new MessageEvent('message',{data:packet.buffer}));
    },this.deliveryAt-now);
  }
  send(value) {
    if(this.readyState!==1) throw new Error('Socket closed');
    if(value==='key') this.key=true;
    else if(value.startsWith('ack:')) this.acknowledged=Number(value.slice(4));
  }
  close() {
    if(this.readyState===3) return;
    this.readyState=3;clearInterval(this.timer);
    queueMicrotask(()=>this.onclose?.(new CloseEvent('close',{code:1006})));
  }
};
window.VideoDecoder=class {
  static async isConfigSupported(config) {return {supported:videoFixture.supported,config};}
  constructor(callbacks) {this.callbacks=callbacks;this.state='unconfigured';this.epoch=0;this.decodeQueueSize=0;}
  configure() {if(this.state==='closed') throw new Error('Decoder closed');this.state='configured';}
  decode(chunk) {
    const epoch=this.epoch;this.decodeQueueSize++;
    setTimeout(()=>{
      if(epoch!==this.epoch || this.state!=='configured') return;
      this.decodeQueueSize--;
      const canvas=document.createElement('canvas');canvas.width=canvas.height=64;
      canvas.getContext('2d').fillRect(0,0,64,64);
      this.callbacks.output(new VideoFrame(canvas,{timestamp:chunk.timestamp}));
    },5);
  }
  reset() {this.epoch++;this.decodeQueueSize=0;this.state='unconfigured';videoFixture.resets++;}
  close() {this.epoch++;this.state='closed';}
};
const nativeDraw=CanvasRenderingContext2D.prototype.drawImage;
CanvasRenderingContext2D.prototype.drawImage=function(...args) {
  if(args[0] instanceof VideoFrame) videoFixture.draws.push({t:performance.now(),timestamp:args[0].timestamp});
  return nativeDraw.apply(this,args);
};
"""


class WebVideoRecoveryTest(unittest.TestCase):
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
        self.context.add_init_script(VIDEO_FIXTURE)
        self.page = self.context.new_page()
        self.errors = []
        self.page.on("pageerror", lambda error: self.errors.append(str(error)))
        self.page.goto(f"https://127.0.0.1:{self.server.server_port}/")
        self.page.wait_for_selector("#screenVideo:visible")

    def tearDown(self):
        self.context.close()
        self.assertEqual([], self.errors)

    def recover(self, count):
        self.page.wait_for_function("""count=>videoFixture.sockets.length===count &&
          !document.querySelector('#screenVideo').hidden &&
          document.querySelector('#screenMode').value==='video'""", arg=count)

    def test_disconnect_recovers_without_changing_manual_preference(self):
        self.page.evaluate("videoFixture.sockets.at(-1).close()")
        self.page.wait_for_function("() => document.querySelector('#screenShell').dataset.blocked==='true'")
        self.assertEqual("video", self.page.locator("#screenMode").input_value())
        self.recover(2)
        self.assertEqual("true", self.page.locator("#connection").get_attribute("data-ready"))
        self.assertIsNone(self.page.evaluate("localStorage.getItem('phone-control-screen-mode')"))

    def test_manual_jpeg_cancels_pending_reconnect(self):
        self.page.evaluate("videoFixture.sockets.at(-1).close()")
        web_restart.select_setting(self.page, "#screenMode", "jpeg")
        self.page.wait_for_selector("#screenImage:visible")
        self.page.wait_for_timeout(2500)
        self.assertEqual(1, self.page.evaluate("videoFixture.sockets.length"))
        self.assertEqual("jpeg", self.page.evaluate("localStorage.getItem('phone-control-screen-mode')"))
        self.page.reload()
        self.page.wait_for_selector("#screenImage:visible")
        self.assertEqual(0, self.page.evaluate("videoFixture.sockets.length"))

    def test_three_failed_reconnects_fall_back_and_stop(self):
        self.page.evaluate("videoFixture.failNew=true;videoFixture.sockets.at(-1).close()")
        self.page.wait_for_selector("#screenImage:visible", timeout=10000)
        self.assertEqual("jpeg", self.page.locator("#screenMode").input_value())
        self.assertEqual(4, self.page.evaluate("videoFixture.sockets.length"))
        self.page.wait_for_timeout(2500)
        self.assertEqual(4, self.page.evaluate("videoFixture.sockets.length"))

    def test_hidden_page_cancels_retry_and_resumes_on_return(self):
        self.page.evaluate("""videoFixture.sockets.at(-1).close();
          Object.defineProperty(document,'hidden',{configurable:true,value:true});
          document.dispatchEvent(new Event('visibilitychange'));""")
        self.page.wait_for_timeout(1500)
        self.assertEqual(1, self.page.evaluate("videoFixture.sockets.length"))
        self.page.evaluate("delete document.hidden;document.dispatchEvent(new Event('visibilitychange'))")
        self.recover(2)

    def test_late_media_is_discarded_and_fresh_keyframe_restores_picture(self):
        self.page.evaluate("videoFixture.delayMs=1500")
        self.page.wait_for_timeout(100)
        draws = self.page.evaluate("videoFixture.draws.length")
        self.page.wait_for_timeout(1300)
        self.assertEqual(draws, self.page.evaluate("videoFixture.draws.length"))
        self.assertTrue(self.page.locator("#screenVideo").is_hidden())
        self.assertEqual("video", self.page.locator("#screenMode").input_value())
        resumed_at = self.page.evaluate("videoFixture.delayMs=0;1000000000+Math.round(performance.now()*1000)")
        self.page.wait_for_selector("#screenVideo:visible")
        self.assertGreater(self.page.evaluate("videoFixture.draws.length"), draws)
        rendered = self.page.evaluate("count=>videoFixture.draws.slice(count)", draws)
        self.assertTrue(all(frame["timestamp"] >= resumed_at for frame in rendered), rendered)
        self.assertEqual(1, self.page.evaluate("videoFixture.sockets.length"))

    def test_recovery_releases_held_touch_without_replaying_start(self):
        cdp = self.context.new_cdp_session(self.page)
        rect = self.page.locator("#screenVideo").bounding_box()
        cdp.send("Input.dispatchTouchEvent", {"type": "touchStart", "touchPoints": [
            {"id": 1, "x": rect["x"] + rect["width"]*.5, "y": rect["y"] + rect["height"]*.5}]})
        self.page.wait_for_function("() => document.querySelector('#dragStatus').textContent==='按住中'")
        self.page.evaluate("videoFixture.sockets.at(-1).close()")
        self.recover(2)
        self.page.wait_for_function("() => document.querySelector('#dragStatus').textContent==='未开始'")
        cdp.send("Input.dispatchTouchEvent", {"type": "touchEnd", "touchPoints": []})
        starts = [action for action in web_multitouch.Fixture.actions if action.get("phase") == "start"]
        self.assertEqual(1, len(starts))
        self.assertIsNone(web_multitouch.Fixture.drag_id)

    def test_stable_picture_resets_retry_budget(self):
        self.page.evaluate("videoFixture.sockets.at(-1).close()")
        self.recover(2)
        self.page.evaluate("videoFixture.sockets.at(-1).close()")
        self.recover(3)
        self.page.wait_for_timeout(5500)
        self.page.evaluate("videoFixture.failNew=true;videoFixture.sockets.at(-1).close()")
        self.page.wait_for_selector("#screenImage:visible", timeout=10000)
        self.assertEqual(6, self.page.evaluate("videoFixture.sockets.length"))

    def test_unsupported_codec_does_not_repeat_retries(self):
        self.page.evaluate("videoFixture.supported=false;videoFixture.sockets.at(-1).close()")
        self.page.wait_for_selector("#screenImage:visible")
        self.page.wait_for_timeout(2500)
        self.assertEqual(2, self.page.evaluate("videoFixture.sockets.length"))
        self.assertEqual("jpeg", self.page.locator("#screenMode").input_value())


if __name__ == "__main__":
    unittest.main(verbosity=2)
