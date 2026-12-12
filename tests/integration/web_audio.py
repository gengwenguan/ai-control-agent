#!/usr/bin/env python3
"""Exercise production audio ACKs, bounded playback and media lifecycles over TLS."""
import json
import threading
import unittest
from http.server import ThreadingHTTPServer

from playwright.sync_api import sync_playwright
import control_fixture
import web_multitouch
import web_restart
from web_video_recovery import Handler as VideoHandler, VIDEO_FIXTURE


class Handler(VideoHandler):
    def respond(self, body, mime="application/json", code=200, headers=None):
        if self.path == "/api/v1/status":
            status = json.loads(body)
            status["audio"] = {"available": True, "reason": None}
            body = json.dumps(status).encode()
        super().respond(body, mime, code, headers)


AUDIO_FIXTURE = """
window.audioFixture={sockets:[],decoders:[],supported:true,roundUs:-1,
  decoded:0,scheduled:0,active:0,maxActive:0,maxLead:0,delayMs:0};
const AudioNativeSocket=window.WebSocket;
window.WebSocket=class {
  static CONNECTING=0;static OPEN=1;static CLOSING=2;static CLOSED=3;
  constructor(url,protocols) {
    if(!String(url).endsWith('/api/v1/screen/audio')) return new AudioNativeSocket(url,protocols);
    this.readyState=0;this.sequence=0;this.acknowledged=0;
    audioFixture.sockets.push(this);
    setTimeout(()=>{
      if(this.readyState===3) return;
      this.readyState=1;this.onopen?.(new Event('open'));
      if(!audioFixture.manual) this.timer=setInterval(()=>this.packet(),20);
    },10);
  }
  packet(timestampUs=1000000000+Math.round(performance.now()*1000)) {
    if(this.readyState!==1 || this.sequence-this.acknowledged>=3) return;
    const header=new TextEncoder().encode(JSON.stringify({type:'audio',version:1,
      sequence:String(++this.sequence),instanceId:'instance-a',generation:'1',
      timestampUs:String(timestampUs),
      codec:'opus',sampleRate:48000,channels:2}));
    const bytes=new Uint8Array(4+header.length+1);
    new DataView(bytes.buffer).setUint32(0,header.length);
    bytes.set(header,4);bytes[bytes.length-1]=1;
    this.onmessage?.(new MessageEvent('message',{data:bytes.buffer}));
  }
  send(value) {if(value.startsWith('ack:')) this.acknowledged=Number(value.slice(4));}
  close() {
    if(this.readyState===3) return;
    this.readyState=3;clearInterval(this.timer);
    queueMicrotask(()=>this.onclose?.(new CloseEvent('close',{code:1006})));
  }
};
window.AudioDecoder=class {
  static async isConfigSupported(config){return {supported:audioFixture.supported,config};}
  constructor(callbacks) {
    this.callbacks=callbacks;this.state='unconfigured';this.decodeQueueSize=0;
    audioFixture.decoders.push(this);
  }
  configure(){this.state='configured';}
  decode(chunk) {
    this.decodeQueueSize++;
    setTimeout(()=>{
      if(this.state==='closed') return;
      this.decodeQueueSize--;audioFixture.decoded++;
      const pcm=new Float32Array(1920);
      for(let i=0;i<960;i++) pcm[i]=pcm[i+960]=0.1*Math.sin(i*2*Math.PI*440/48000);
      this.callbacks.output(new AudioData({format:'f32-planar',sampleRate:48000,
        numberOfFrames:960,numberOfChannels:2,timestamp:chunk.timestamp+audioFixture.roundUs,data:pcm}));
    },audioFixture.delayMs);
  }
  close(){this.state='closed';}
};
const audioNativeStart=AudioBufferSourceNode.prototype.start;
const audioNativeStop=AudioBufferSourceNode.prototype.stop;
function releaseAudioSource(source) {
  if(source.fixtureActive) {source.fixtureActive=false;audioFixture.active--;}
}
AudioBufferSourceNode.prototype.start=function(when,...args) {
  audioFixture.scheduled++;audioFixture.active++;this.fixtureActive=true;
  audioFixture.maxActive=Math.max(audioFixture.maxActive,audioFixture.active);
  audioFixture.maxLead=Math.max(audioFixture.maxLead,(when-this.context.currentTime)*1000);
  this.addEventListener('ended',()=>releaseAudioSource(this),{once:true});
  return audioNativeStart.call(this,when,...args);
};
AudioBufferSourceNode.prototype.stop=function(...args) {
  releaseAudioSource(this);
  return audioNativeStop.apply(this,args);
};
"""


class WebAudioTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        web_restart.PHONE = True
        web_multitouch.WSS = True
        cls.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        cls.tls = control_fixture.enable_tls(cls.server)
        threading.Thread(target=cls.server.serve_forever, daemon=True).start()
        cls.playwright = sync_playwright().start()
        cls.browser = cls.playwright.chromium.launch(
            headless=True, args=["--autoplay-policy=no-user-gesture-required"])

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
        self.context = self.browser.new_context(viewport={"width": 390, "height": 844},
                                               ignore_https_errors=True)
        self.page = self.context.new_page()
        self.errors = []
        self.page.on("pageerror", lambda error: self.errors.append(str(error)))

    def open_video(self, audio_setup="", *, wait_for_picture=True):
        self.page.add_init_script(VIDEO_FIXTURE + AUDIO_FIXTURE + audio_setup)
        self.page.goto(f"https://127.0.0.1:{self.server.server_port}/")
        if wait_for_picture:
            self.page.wait_for_selector("#screenVideo:visible")

    def tearDown(self):
        self.context.close()
        self.assertEqual([], self.errors)

    def enable(self):
        self.page.locator("#audioToggle").click()
        self.page.wait_for_function("() => audioFixture.sockets.at(-1)?.acknowledged>15")

    def test_autoplay_and_rounded_decoder_pts_keep_ack_and_playback_bounded(self):
        self.open_video()
        self.page.wait_for_function("() => audioFixture.sockets[0].acknowledged>220", timeout=10000)
        self.assertGreater(self.page.evaluate("audioFixture.scheduled"), 100)
        self.assertLessEqual(self.page.evaluate("audioFixture.maxActive"), 16)
        self.assertLessEqual(self.page.evaluate("audioFixture.maxLead"), 250)
        self.assertTrue(self.page.locator("#screenVideo").is_visible())

    def test_short_buffer_keeps_playout_continuous_when_a_packet_arrives_late(self):
        self.open_video("audioFixture.manual=true;")
        self.page.wait_for_function("() => audioFixture.sockets[0]?.readyState===1")
        self.page.evaluate("audioFixture.sockets[0].packet()")
        self.page.wait_for_function("() => audioFixture.decoders.length===1")
        self.page.evaluate("""() => {
          const socket=audioFixture.sockets[0];
          const pts=1000000000+Math.round(performance.now()*1000)-60000;
          const start=AudioBufferSourceNode.prototype.start;
          audioFixture.timeline=[];
          AudioBufferSourceNode.prototype.start=function(when,...args) {
            audioFixture.timeline.push({when,end:when+this.buffer.duration});
            if(audioFixture.timeline.length===1) setTimeout(()=>{
              socket.packet(pts+20000);
              socket.packet(pts+40000);
            },42);
            return start.call(this,when,...args);
          };
          socket.packet(pts);
        }""")
        self.page.wait_for_function("() => audioFixture.timeline.length===3")
        first, second, third = self.page.evaluate("audioFixture.timeline")
        self.assertAlmostEqual(first["end"], second["when"], delta=0.0001)
        self.assertAlmostEqual(second["end"], third["when"], delta=0.0001)

    def test_mute_releases_decoder_and_socket_then_reopens(self):
        self.open_video()
        self.page.wait_for_function("() => audioFixture.scheduled>15")
        self.page.locator("#openPanel").click()
        self.page.locator("#audioToggle").click()
        self.page.wait_for_function("() => audioFixture.active===0")
        self.assertEqual("closed", self.page.evaluate("audioFixture.decoders[0].state"))
        self.assertEqual(3, self.page.evaluate("audioFixture.sockets[0].readyState"))
        self.enable()
        self.assertEqual(2, self.page.evaluate("audioFixture.sockets.length"))

    def test_hidden_and_jpeg_stop_audio_and_video_return_restores_it(self):
        self.open_video()
        self.page.locator("#openPanel").click()
        self.page.wait_for_function("() => audioFixture.sockets[0].acknowledged>15")
        self.page.evaluate("""Object.defineProperty(document,'hidden',{configurable:true,value:true});
          document.dispatchEvent(new Event('visibilitychange'));""")
        self.page.wait_for_function("() => audioFixture.active===0")
        self.assertEqual(3, self.page.evaluate("audioFixture.sockets[0].readyState"))
        self.page.evaluate("delete document.hidden;document.dispatchEvent(new Event('visibilitychange'))")
        self.page.wait_for_function("() => audioFixture.sockets.length===2 && audioFixture.sockets[1].acknowledged>15")
        self.page.locator("#screenMode").select_option("jpeg")
        self.page.wait_for_selector("#screenImage:visible")
        self.assertEqual(3, self.page.evaluate("audioFixture.sockets[1].readyState"))
        self.page.locator("#screenMode").select_option("video")
        self.page.wait_for_function("() => audioFixture.sockets.length===3 && audioFixture.sockets[2].acknowledged>15")

    def test_unsupported_audio_persists_error_without_stopping_video(self):
        self.open_video("audioFixture.supported=false;")
        self.page.locator("#openPanel").click()
        self.page.wait_for_function("() => document.querySelector('#audioStatus').textContent.includes('不支持 Opus')")
        self.page.wait_for_timeout(2200)
        self.assertEqual("浏览器不支持 Opus 解码", self.page.locator("#audioStatus").inner_text())
        self.assertEqual("false", self.page.locator("#audioToggle").get_attribute("aria-pressed"))
        self.assertTrue(self.page.locator("#screenVideo").is_visible())

    def test_late_audio_is_discarded_and_acked_without_affecting_picture(self):
        self.open_video("audioFixture.delayMs=350;")
        self.page.wait_for_function("() => audioFixture.sockets[0].acknowledged>15")
        self.assertEqual(0, self.page.evaluate("audioFixture.scheduled"))
        self.assertTrue(self.page.locator("#screenVideo").is_visible())
        self.page.evaluate("audioFixture.delayMs=0")
        self.page.wait_for_function("() => audioFixture.scheduled>15")

    def test_blocked_autoplay_waits_for_click_before_subscribing(self):
        self.open_video("""
          const NativeAudioContext=window.AudioContext;
          let canPlay=false;
          document.addEventListener('click', event => {
            if(event.isTrusted && event.target.id==='audioToggle') canPlay=true;
          }, true);
          window.AudioContext=class extends NativeAudioContext {
            get state() {return canPlay ? super.state : 'suspended';}
            resume() {return canPlay ? super.resume() : new Promise(() => {});}
          };
        """)
        self.page.locator("#openPanel").click()
        self.assertEqual("浏览器需要确认播放，请点击开启声音", self.page.locator("#audioStatus").inner_text())
        self.assertEqual(0, self.page.evaluate("audioFixture.sockets.length"))
        self.enable()
        self.assertEqual(1, self.page.evaluate("audioFixture.sockets.length"))
        self.assertEqual("true", self.page.locator("#audioToggle").get_attribute("aria-pressed"))

    def test_moq_audio_mute_error_and_session_reconnect_never_open_wss(self):
        from web_video_recovery import MOQ_FIXTURE
        self.page.route("**/api/v1/moq/ticket", lambda route: route.fulfill(
            json={"ticket": "fixture-ticket", "instanceId": "instance-a"}))
        self.page.route("**/moq.js", lambda route: route.fulfill(content_type="application/javascript", body=MOQ_FIXTURE.replace(
            "  fixture.attempts++;", "  fixture.attempts++;\n  await fixture.connectGate;").replace(
            "  fixture.sessions.push(session);",
            """
  session.subscribeAudio=(accept)=>{
    let finish;
    const stopped=new Promise(resolve=>finish=resolve);
    const source={closed:false,close(){this.closed=true;clearInterval(timer);finish();}};
    let timer;
    audioFixture.moqSources.push(source);
    return {close:()=>source.close(),read(){
      timer=setInterval(()=>{
        const header=new TextEncoder().encode(JSON.stringify({type:'audio',version:1,
          instanceId:'instance-a',generation:'1',timestampUs:String(1000000000+Math.round(performance.now()*1000)),
          codec:'opus',sampleRate:48000,channels:2}));
        const bytes=new Uint8Array(4+header.length+1);
        new DataView(bytes.buffer).setUint32(0,header.length);
        bytes.set(header,4);bytes[bytes.length-1]=1;
        void accept(bytes);
      },20);
      return stopped;
    }};
  };
  fixture.sessions.push(session);
""")))
        self.open_video("""
          window.moqFixture={attempts:0, sessions:[], messages:[], keys:0, delayMs:0};
          moqFixture.connectGate=new Promise(resolve=>moqFixture.release=resolve);
          audioFixture.moqSources=[];
          localStorage.setItem('phone-control-screen-mode','moq');
        """, wait_for_picture=False)
        self.page.wait_for_function("()=>moqFixture.attempts===1")
        self.page.locator("#openPanel").click()
        connecting_status = self.page.locator("#audioStatus").inner_text()
        self.page.locator("#audioToggle").click()
        self.page.evaluate("moqFixture.release()")
        self.page.wait_for_selector("#screenVideo:visible")
        self.assertEqual(0, self.page.evaluate("audioFixture.moqSources.length"))
        self.assertEqual("声音等待视频连接…", connecting_status)
        self.page.locator("#audioToggle").click()
        self.page.wait_for_function("()=>audioFixture.scheduled>8")
        self.page.locator("#audioToggle").click()
        self.page.wait_for_function("()=>audioFixture.moqSources[0]?.closed && audioFixture.active===0")
        self.page.locator("#audioToggle").click()
        self.page.wait_for_function("()=>audioFixture.moqSources.length===2 && audioFixture.active>0")
        self.page.evaluate("audioFixture.moqSources[1].close()")
        self.page.wait_for_function("()=>document.querySelector('#audioStatus').textContent.includes('MoQ 声音轨已停止')")
        self.assertTrue(self.page.locator("#screenVideo").is_visible())
        self.assertEqual(1, self.page.evaluate("moqFixture.sessions.length"))
        self.page.locator("#audioToggle").click()
        self.page.wait_for_function("()=>audioFixture.moqSources.length===3 && audioFixture.active>0")
        self.page.evaluate("moqFixture.sessions[0].fail()")
        self.page.wait_for_function("()=>moqFixture.sessions.length===2 && audioFixture.moqSources.length===4 && audioFixture.active>0")
        self.assertEqual(0, self.page.evaluate("audioFixture.sockets.length"))


if __name__ == "__main__":
    unittest.main(verbosity=2)
