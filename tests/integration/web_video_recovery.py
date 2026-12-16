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
            status["moq"] = {"available": True, "protocolVersion": "moq-transport-22",
                             "url": "/api/v1/moq", "mediaDatagrams": True, "videoDatagramRepair": True,
                             "namespace": f'ai-control/{status["instanceId"]}/screen'}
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

MOQ_FIXTURE = """
export async function connectScreen({url, signal, mediaTransport}) {
  const fixture=window.moqFixture;
  fixture.attempts++;
  if(fixture.hang) return new Promise(()=>{});
  if(fixture.connectDelayMs) await new Promise(resolve=>setTimeout(resolve,fixture.connectDelayMs));
  signal.throwIfAborted();
  let ended,accept,results,selectMedia,key=true,stopped=false;
  const closed=new Promise(resolve=>ended=resolve);
  const session={
    mediaTransport,
    repair:new URL(url).searchParams.get("videoRepair"),
    closed, catalogs:()=>new Promise(()=>{}),
    readResults(fn) {
      results=fn;
      fn({type:'ready',version:1,instanceId:'instance-a',...(fixture.dragErrorsOnly && {dragErrorsOnly:true})});
      return new Promise(()=>{});
    },
    readVideo(fn, lost) {accept=fn;this.losePicture=lost;return new Promise(()=>{});},
    send(message) {fixture.messages.push(message);},
    sendMove(body) {
      if (!fixture.moveTrack) return false;
      fixture.messages.push({type:'datagram',path:'/api/v1/actions/drag',body});
      return true;
    },
    reply(message) {results({...message,instanceId:'instance-a'});},
    requestKey() {
      fixture.keys++;key=true;
      if(fixture.resumeOnKey) setTimeout(()=>{if(!stopped) fixture.pause=false;},fixture.keyDelayMs||0);
    },
    close() {if(stopped)return;stopped=true;this.stopped=true;clearInterval(timer);ended(new Error('closed'));},
    fail(reason='测试传输中断',retryable=true) {ended(Object.assign(new Error(reason),{retryable}));},
  };
  if(fixture.hotSwitch) session.switchMediaTransport=transport=>new Promise(resolve=>{
    fixture.switches.push(transport);
    selectMedia={transport,resolve};
  });
  fixture.sessions.push(session);
  signal.addEventListener('abort',()=>session.close(),{once:true});
  const timer=setInterval(()=>{
    if(!accept||stopped||fixture.pause)return;
    const target=selectMedia;
    if(target && !fixture.holdSwitch) {
      selectMedia=undefined;
      session.mediaTransport=target.transport;
      key=true;
    }
    const transport=session.mediaTransport;
    const timestamp=1000000000+Math.round(performance.now()*1000);
    const meta={type:'frame',version:1,instanceId:'instance-a',generation:'1',screenEpoch:'1',
      codec:'avc1.42001e',sourceWidth:100,sourceHeight:100,width:64,height:64,
      timestampUs:String(timestamp),keyFrame:key};
    const header=new TextEncoder().encode(JSON.stringify(meta));
    const packet=new Uint8Array(4+header.length+1);
    new DataView(packet.buffer).setUint32(0,header.length);
    packet.set(header,4);packet[packet.length-1]=1;
    const first=key;key=false;
    setTimeout(async()=>{
      if(stopped)return;
      await accept(packet,timestamp,first,transport);
      if(target && !selectMedia) target.resolve(true);
    },fixture.delayMs);
  },33);
  return session;
}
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

    def start_moq(self, connect_delay_ms=0, hang=False, wait_picture=True, drag_errors_only=False, move_track=False,
                  hot_switch=False):
        self.page.evaluate("""options=>window.moqFixture={attempts:0,sessions:[],messages:[],keys:0,
          pause:false,delayMs:0,connectDelayMs:options.delay,hang:options.hang,
          dragErrorsOnly:options.dragErrorsOnly,moveTrack:options.moveTrack,hotSwitch:options.hotSwitch,switches:[]}""",
                           {"delay": connect_delay_ms, "hang": hang, "dragErrorsOnly": drag_errors_only,
                            "moveTrack": move_track, "hotSwitch": hot_switch})
        self.page.route("**/moq.js", lambda route: route.fulfill(body=MOQ_FIXTURE,
                                                              content_type="application/javascript"))
        self.page.route("**/api/v1/moq/ticket", lambda route: route.fulfill(
            json={"ticket": "fixture-ticket", "instanceId": "instance-a"}))
        web_restart.select_setting(self.page, "#screenMode", "moq")
        if wait_picture:
            self.page.wait_for_function("""()=>moqFixture.sessions.length===1 &&
              !document.querySelector('#screenVideo').hidden && document.querySelector('#transportStatus').textContent.includes('MoQ')""")

    def test_moq_media_switch_reconnects_without_stream_feedback_in_datagram_mode(self):
        self.start_moq()
        pick = self.page.locator("#moqMediaTransport")
        self.assertEqual("stream", pick.input_value())
        self.assertEqual("当前使用 MoQ 可靠流", self.page.locator("#moqMediaStatus").text_content())
        web_restart.select_setting(self.page, "#moqMediaTransport", "datagram")
        self.page.wait_for_function("""()=>moqFixture.sessions.length===2 && moqFixture.sessions[0].stopped &&
          !document.querySelector('#screenVideo').hidden""")
        self.assertEqual("当前使用 MoQ Datagram", self.page.locator("#moqMediaStatus").text_content())
        self.assertEqual("datagram", self.page.evaluate("moqFixture.sessions[1].mediaTransport"))
        self.page.evaluate("""()=>{moqFixture.messages.length=0; moqFixture.pause=true;
          moqFixture.sessions[1].losePicture(true)}""")
        self.assertTrue(self.page.locator("#screenVideo").is_visible())
        self.assertEqual(1, self.page.evaluate("moqFixture.keys"))
        self.page.evaluate("()=>{videoFixture.draws.length=0; moqFixture.pause=false;}")
        self.page.wait_for_function("()=>videoFixture.draws.length>=3")
        self.assertEqual([], self.page.evaluate("moqFixture.messages.filter(x=>x.type==='videoConsumed')"))
        web_restart.select_setting(self.page, "#moqMediaTransport", "stream")
        self.page.wait_for_function("""()=>moqFixture.sessions.length===3 && moqFixture.sessions[1].stopped &&
          !document.querySelector('#screenVideo').hidden &&
          moqFixture.messages.some(x=>x.type==='videoConsumed')""")
        self.assertEqual("当前使用 MoQ 可靠流", self.page.locator("#moqMediaStatus").text_content())
        self.assertEqual("stream", self.page.evaluate("localStorage.getItem('phone-control-moq-media-transport')"))

    def test_datagram_repair_defaults_on_after_hot_switch_and_can_be_disabled(self):
        self.start_moq(hot_switch=True)
        web_restart.select_setting(self.page, "#moqMediaTransport", "datagram")
        self.page.wait_for_function("""()=>document.querySelector('#moqMediaStatus').textContent==='当前使用 MoQ Datagram'""")
        self.assertEqual(["1"], self.page.evaluate("moqFixture.sessions.map(s=>s.repair)"))
        self.page.locator("#openPanel").click()
        toggle = self.page.locator("#moqRepair")
        self.assertTrue(toggle.is_checked())
        for checked in (False, True):
            toggle.set_checked(checked)
            self.page.wait_for_function(
                """expected => moqFixture.sessions.at(-1).repair===expected &&
                    moqFixture.sessions.at(-2)?.stopped && !document.querySelector('#screenVideo').hidden""",
                arg="1" if checked else None)
        self.assertEqual(["1", None, "1"], self.page.evaluate("moqFixture.sessions.map(s=>s.repair)"))

    def test_moq_media_switch_keeps_picture_and_control_on_the_original_session(self):
        self.start_moq(hot_switch=True)
        self.page.evaluate("moqFixture.holdSwitch=true")
        web_restart.select_setting(self.page, "#moqMediaTransport", "datagram")
        self.assertEqual("正在切换，等待新画面…", self.page.locator("#moqMediaStatus").text_content())
        self.assertTrue(self.page.locator("#screenVideo").is_visible())
        self.page.evaluate("document.querySelector('[data-global-action=\"HOME\"]').click()")
        self.page.wait_for_function("()=>moqFixture.messages.some(m=>m.type==='action')")
        self.page.evaluate("moqFixture.holdSwitch=false")
        self.page.wait_for_function("""()=>document.querySelector('#moqMediaStatus').textContent==='当前使用 MoQ Datagram'
            && localStorage.getItem('phone-control-moq-media-transport')==='datagram'""")
        web_restart.select_setting(self.page, "#moqMediaTransport", "stream")
        self.page.wait_for_function("""()=>document.querySelector('#moqMediaStatus').textContent==='当前使用 MoQ 可靠流'
            && localStorage.getItem('phone-control-moq-media-transport')==='stream'""")
        self.assertEqual(["datagram", "stream"], self.page.evaluate("moqFixture.switches"))
        self.assertEqual(1, self.page.evaluate("moqFixture.attempts"))
        self.assertEqual(1, self.page.evaluate("moqFixture.messages.filter(m=>m.type==='action').length"))
        self.assertTrue(self.page.locator("#screenVideo").is_visible())

    def test_moq_datagram_fallback_can_select_reliable_stream_without_interrupting_wss(self):
        self.page.evaluate("localStorage.setItem('phone-control-moq-media-transport','datagram')")
        self.page.reload()
        self.recover(1)
        self.start_moq()
        self.assertEqual("datagram", self.page.evaluate("moqFixture.sessions[0].mediaTransport"))
        self.assertEqual("1", self.page.evaluate("moqFixture.sessions[0].repair"))
        self.page.evaluate("moqFixture.sessions[0].fail('Datagram 不可用',false)")
        self.recover(2)

        self.page.locator("#openPanel").click()
        pick = self.page.locator("#moqMediaTransport")
        pick.wait_for(state="visible", timeout=3000)
        self.assertEqual("datagram", pick.input_value())
        self.page.evaluate("window.fallbackSocket=videoFixture.sockets.at(-1); videoFixture.draws.length=0")
        pick.select_option("stream")
        self.page.locator("#closePanel").click()
        self.page.wait_for_function("()=>videoFixture.draws.length>=3")
        self.assertTrue(self.page.evaluate("""()=>videoFixture.sockets.length===2 &&
            videoFixture.sockets.at(-1)===fallbackSocket && fallbackSocket.readyState===WebSocket.OPEN"""))
        self.assertEqual(1, self.page.evaluate("moqFixture.attempts"))
        self.assertEqual("video", self.page.locator("#screenMode").input_value())
        self.assertEqual("stream", self.page.evaluate("localStorage.getItem('phone-control-moq-media-transport')"))

        web_restart.select_setting(self.page, "#screenMode", "moq")
        self.page.wait_for_function("""()=>moqFixture.sessions.length===2 &&
            !document.querySelector('#screenVideo').hidden &&
            document.querySelector('#transportStatus').textContent.includes('MoQ 可靠流')""")
        self.assertEqual("stream", self.page.evaluate("moqFixture.sessions[1].mediaTransport"))

    def touch_moq(self, kind, points):
        if not hasattr(self, "moq_touch_cdp"):
            self.moq_touch_cdp = self.context.new_cdp_session(self.page)
            self.moq_touch_rect = self.page.locator("#screenVideo").bounding_box()
        rect = self.moq_touch_rect
        self.moq_touch_cdp.send("Input.dispatchTouchEvent", {"type": kind, "touchPoints": [
            {"id": id_, "x": rect["x"] + rect["width"] * x, "y": rect["y"] + rect["height"] * .5}
            for id_, x in points]})

    def moq_drags(self):
        return self.page.evaluate("moqFixture.messages.filter(m=>m.path==='/api/v1/actions/drag').map(m=>m.body)")

    def test_moq_move_track_keeps_multitouch_edges_and_final_datagram_target_reliable(self):
        self.start_moq(drag_errors_only=True, move_track=True)
        self.touch_moq("touchStart", [(1, .3)])
        self.touch_moq("touchStart", [(1, .3), (2, .7)])
        self.touch_moq("touchMove", [(1, .35), (2, .75)])
        self.page.wait_for_function("()=>moqFixture.messages.some(m=>m.type==='datagram' && m.body.pointers.length===2)")
        self.touch_moq("touchEnd", [(2, .75)])
        self.touch_moq("touchMove", [(1, .55)])
        self.page.wait_for_function("()=>moqFixture.messages.some(m=>m.type==='datagram' && m.body.pointers[0].point.x>.5)")
        self.touch_moq("touchEnd", [])
        self.page.wait_for_function("document.querySelector('#dragStatus').textContent === '未开始'")
        reliable, datagrams = self.page.evaluate("""()=>['action','datagram'].map(type=>
          moqFixture.messages.filter(m=>m.type===type && m.path==='/api/v1/actions/drag').map(m=>m.body))""")
        self.assertEqual(["start", "move", "move", "move", "move", "end"], [body["phase"] for body in reliable])
        self.assertEqual([1, 2, 2, 1, 1], [len(body["pointers"]) for body in reliable[:-1]])
        self.assertTrue(all(body["boundary"] for body in reliable[1:-1]))
        self.assertTrue(all(body["phase"] == "move" and not body["boundary"] for body in datagrams))
        self.assertEqual(datagrams[-1]["pointers"], reliable[-2]["pointers"])
        self.assertEqual([reliable[2], reliable[4]], [body for body in reliable if body.get("beforeLift") is True])
        self.assertTrue(all("beforeLift" not in body for body in datagrams))
        self.assertEqual([], web_multitouch.Fixture.http_actions)

    def test_moq_drag_sends_all_phases_and_finger_edges_without_success_results(self):
        self.start_moq(drag_errors_only=True)
        self.touch_moq("touchStart", [(1, .3)])
        self.touch_moq("touchStart", [(1, .3), (2, .7)])
        self.touch_moq("touchEnd", [(2, .7)])
        self.touch_moq("touchMove", [(1, .55)])
        self.touch_moq("touchEnd", [])
        self.touch_moq("touchStart", [(3, .4)])
        self.touch_moq("touchEnd", [])
        self.page.wait_for_function("document.querySelector('#dragStatus').textContent === '未开始'")
        drags = self.moq_drags()
        self.assertTrue(all(body.get("dragErrorsOnly") is True for body in drags))
        self.assertTrue(all("beforeLift" not in body for body in drags))
        id1, id2 = drags[0]["dragId"], drags[-1]["dragId"]
        self.assertNotEqual(id1, id2)
        first = [body for body in drags if body["dragId"] == id1]
        self.assertEqual(["start", "move", "move", "move", "end"], [body["phase"] for body in first])
        self.assertEqual([1, 2, 1, 1], [len(body["pointers"]) for body in first[:-1]])
        self.assertTrue(first[1]["boundary"] and first[2]["boundary"])
        self.assertAlmostEqual(.55, first[-2]["pointers"][0]["point"]["x"], delta=.01)
        self.assertEqual(["start", "end"], [body["phase"] for body in drags if body["dragId"] == id2])
        self.assertEqual([], web_multitouch.Fixture.http_actions)

    def test_moq_drag_error_only_clears_the_matching_gesture(self):
        self.start_moq(drag_errors_only=True)
        self.touch_moq("touchStart", [(1, .3)])
        self.touch_moq("touchEnd", [])
        self.touch_moq("touchStart", [(2, .4)])
        old, current = self.moq_drags()[0], self.moq_drags()[-1]
        for body in (old, current):
            self.page.evaluate("""body=>moqFixture.sessions.at(-1).reply({type:'dragError',
              dragId:body.dragId, requestId:body.requestId, httpStatus:409,
              body:{code:'stale_screen',detail:'测试：屏幕已变化'}})""", body)
            self.assertEqual("按住中" if body == old else "未开始", self.page.locator("#dragStatus").text_content())
        self.assertIn("测试：屏幕已变化", self.page.locator("#errorMessage").text_content())
        self.touch_moq("touchEnd", [])
        self.assertEqual(["start", "end", "start"], [body["phase"] for body in self.moq_drags()])
        self.assertEqual([], web_multitouch.Fixture.http_actions)

    def test_moq_drag_disconnect_does_not_replay_or_send_http_release(self):
        self.start_moq(drag_errors_only=True)
        self.touch_moq("touchStart", [(1, .3)])
        self.page.evaluate("moqFixture.sessions.at(-1).fail()")
        self.page.wait_for_function("""()=>moqFixture.attempts===2 &&
          document.querySelector('#dragStatus').textContent==='未开始' &&
          !document.querySelector('#screenVideo').hidden""")
        self.touch_moq("touchEnd", [])
        self.assertEqual(["start"], [body["phase"] for body in self.moq_drags()])
        self.assertEqual([], web_multitouch.Fixture.http_actions)

    def test_moq_panel_waits_for_confirmed_release(self):
        self.start_moq(drag_errors_only=True, move_track=True)
        self.touch_moq("touchStart", [(1, .3)])
        self.page.locator("#openPanel").click()
        self.page.wait_for_function("()=>moqFixture.messages.some(m=>m.body?.phase==='end')")
        end = self.moq_drags()[-1]
        self.assertFalse(end.get("dragErrorsOnly"))
        self.assertFalse(self.page.locator("#controlPanel").is_visible())
        self.page.evaluate("""end=>moqFixture.sessions.at(-1).reply({type:'result',
          requestId:end.requestId, httpStatus:200, body:{}})""", end)
        self.page.wait_for_selector("#controlPanel[open]")
        self.touch_moq("touchEnd", [])
        self.assertEqual(["start", "end"], [body["phase"] for body in self.moq_drags()])

    def test_legacy_moq_drag_still_waits_for_results(self):
        self.start_moq()
        self.touch_moq("touchStart", [(1, .3)])
        self.touch_moq("touchEnd", [])
        start, = self.moq_drags()
        self.assertEqual("start", start["phase"])
        self.assertNotIn("dragErrorsOnly", start)
        self.page.evaluate("""start=>moqFixture.sessions.at(-1).reply({type:'result',
          requestId:start.requestId, httpStatus:200, body:{drag:{pointers:start.pointers}}})""", start)
        self.page.wait_for_function("()=>moqFixture.messages.some(m=>m.body?.phase==='end')")
        end = self.moq_drags()[-1]
        self.assertEqual("正在松开", self.page.locator("#dragStatus").text_content())
        self.page.evaluate("""end=>moqFixture.sessions.at(-1).reply({type:'result',
          requestId:end.requestId, httpStatus:200, body:{}})""", end)
        self.page.wait_for_function("document.querySelector('#dragStatus').textContent === '未开始'")

    def test_moq_slow_first_connection_keeps_existing_dial_budget(self):
        self.start_moq(connect_delay_ms=2600)
        self.assertEqual(1, self.page.evaluate("moqFixture.attempts"))
        self.assertEqual("moq", self.page.locator("#screenMode").input_value())

    def test_moq_first_connection_timeout_still_falls_back(self):
        started = self.page.evaluate("performance.now()")
        self.start_moq(hang=True, wait_picture=False)
        self.recover(2)
        elapsed = self.page.evaluate("performance.now()") - started
        self.assertGreater(elapsed, 3500)
        self.assertLess(elapsed, 4700)
        self.assertEqual(1, self.page.evaluate("moqFixture.attempts"))

    def test_moq_changed_path_delay_restores_on_key_without_reconnect(self):
        self.start_moq()
        self.page.wait_for_function("()=>videoFixture.draws.length>15")
        started = self.page.evaluate("moqFixture.delayMs=400;performance.now()")
        self.page.wait_for_function("""t=>moqFixture.keys>0 &&
          videoFixture.draws.at(-1).t>t+500 && !document.querySelector('#screenVideo').hidden""",
                                   arg=started, timeout=2000)
        self.page.wait_for_timeout(2300)
        self.assertEqual(1, self.page.evaluate("moqFixture.attempts"))
        self.assertEqual("moq", self.page.locator("#screenMode").input_value())
        self.assertLess(self.page.evaluate("performance.now()-videoFixture.draws.at(-1).t"), 250)

    def test_moq_reconnects_once_then_falls_back_without_replaying_actions(self):
        self.start_moq()
        self.page.evaluate("document.querySelector('[data-global-action=\"HOME\"]').click()")
        self.page.wait_for_function("()=>moqFixture.messages.some(m=>m.type==='action')")
        self.page.evaluate("moqFixture.sessions.at(-1).fail()")
        self.page.wait_for_function("()=>moqFixture.attempts===2 && !document.querySelector('#screenVideo').hidden")
        self.assertEqual("moq", self.page.locator("#screenMode").input_value())
        self.assertEqual(1, self.page.evaluate("moqFixture.messages.filter(m=>m.type==='action').length"))
        self.page.evaluate("moqFixture.sessions.at(-1).fail()")
        self.recover(2)
        self.assertEqual(2, self.page.evaluate("moqFixture.attempts"))
        self.assertEqual([], web_multitouch.Fixture.actions)
        self.assertEqual("moq", self.page.evaluate("localStorage.getItem('phone-control-screen-mode')"))

    def test_moq_video_pause_requests_key_before_reconnecting(self):
        self.start_moq()
        self.page.evaluate("moqFixture.pause=true;moqFixture.resumeOnKey=true")
        self.page.wait_for_function("()=>moqFixture.keys>0 && !document.querySelector('#screenVideo').hidden")
        self.assertEqual(1, self.page.evaluate("moqFixture.attempts"))
        self.assertEqual("moq", self.page.locator("#screenMode").input_value())

    def test_moq_keyframe_wait_starts_when_requested(self):
        self.start_moq()
        started = self.page.evaluate("""moqFixture.pause=true;moqFixture.resumeOnKey=true;
          moqFixture.keyDelayMs=1300;performance.now()""")
        self.page.wait_for_function("""t=>moqFixture.keys>0 && videoFixture.draws.at(-1).t>t+2000 &&
          !document.querySelector('#screenVideo').hidden""", arg=started, timeout=3500)
        elapsed = self.page.evaluate("performance.now()") - started
        self.assertGreater(elapsed, 2000)
        self.assertLess(elapsed, 3400)
        self.assertEqual(1, self.page.evaluate("moqFixture.attempts"))
        self.assertEqual("moq", self.page.locator("#screenMode").input_value())

    def test_moq_reconnect_uses_remaining_total_budget(self):
        self.start_moq()
        started = self.page.evaluate("moqFixture.pause=true;moqFixture.hang=true;performance.now()")
        self.recover(2)
        elapsed = self.page.evaluate("performance.now()") - started
        self.assertGreater(elapsed, 3500)
        self.assertLess(elapsed, 4700)
        self.assertEqual(2, self.page.evaluate("moqFixture.attempts"))

    def test_moq_manual_jpeg_cancels_reconnect(self):
        self.start_moq()
        self.page.evaluate("moqFixture.sessions.at(-1).fail()")
        web_restart.select_setting(self.page, "#screenMode", "jpeg")
        self.page.wait_for_selector("#screenImage:visible")
        self.page.wait_for_timeout(500)
        self.assertEqual(1, self.page.evaluate("moqFixture.attempts"))
        self.assertEqual("jpeg", self.page.locator("#screenMode").input_value())

    def test_moq_protocol_failure_skips_retry(self):
        self.start_moq()
        self.page.evaluate("moqFixture.sessions.at(-1).fail('协议格式错误',false)")
        self.recover(2)
        self.assertEqual(1, self.page.evaluate("moqFixture.attempts"))

    def test_moq_hidden_page_closes_without_reporting_failure(self):
        self.start_moq()
        self.page.evaluate("""Object.defineProperty(document,'hidden',{configurable:true,value:true});
          document.dispatchEvent(new Event('visibilitychange'));""")
        self.page.wait_for_timeout(500)
        self.assertEqual(1, self.page.evaluate("moqFixture.attempts"))
        self.assertEqual("moq", self.page.locator("#screenMode").input_value())
        self.page.evaluate("delete document.hidden;document.dispatchEvent(new Event('visibilitychange'))")
        self.page.wait_for_function("()=>moqFixture.attempts===2 && !document.querySelector('#screenVideo').hidden")
        self.assertEqual("moq", self.page.locator("#screenMode").input_value())

    def test_disconnect_recovers_without_changing_manual_preference(self):
        self.page.evaluate("videoFixture.sockets.at(-1).close()")
        self.page.wait_for_function("() => document.querySelector('#screenShell').dataset.blocked==='true'")
        self.assertEqual("video", self.page.locator("#screenMode").input_value())
        self.recover(2)
        self.assertEqual("true", self.page.locator("#connection").get_attribute("data-ready"))
        self.assertIsNone(self.page.evaluate("localStorage.getItem('phone-control-screen-mode')"))

    def test_moq_failure_falls_back_to_wss_and_keeps_preference(self):
        attempts = []
        self.page.route("**/moq.js", lambda route: (attempts.append(route.request.url), route.abort()))
        web_restart.select_setting(self.page, "#screenMode", "moq")
        self.recover(2)
        self.assertEqual(1, len(attempts))
        self.assertEqual("moq", self.page.evaluate("localStorage.getItem('phone-control-screen-mode')"))
        self.assertIn("WSS", self.page.locator("#modeNotice").inner_text())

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
