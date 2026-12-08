#!/usr/bin/env python3
"""Verify video geometry through mobile orientation and source rotation changes."""
import threading
import unittest
from http.server import ThreadingHTTPServer

from playwright.sync_api import sync_playwright
import control_fixture
import web_multitouch
import web_restart
from web_video_recovery import Handler, VIDEO_FIXTURE


LANDSCAPE_VIDEO_FIXTURE = (VIDEO_FIXTURE
    .replace("supported:true", "supported:true,sourceWidth:3200,sourceHeight:1440,generation:1")
    .replace("generation:'1',screenEpoch:'1'", "generation:String(videoFixture.generation),screenEpoch:String(videoFixture.generation)")
    .replace("sourceWidth:100,sourceHeight:100,width:64,height:64",
             "sourceWidth:videoFixture.sourceWidth,sourceHeight:videoFixture.sourceHeight,"
             "width:Math.round(128*videoFixture.sourceWidth/videoFixture.sourceHeight),height:128")
    .replace("canvas.width=canvas.height=64",
             "canvas.width=Math.round(128*videoFixture.sourceWidth/videoFixture.sourceHeight);canvas.height=128"))


class WebLandscapeVideoTest(unittest.TestCase):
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
        self.context = self.browser.new_context(viewport={"width": 390, "height": 844},
                                               has_touch=True, ignore_https_errors=True)
        self.context.add_init_script(LANDSCAPE_VIDEO_FIXTURE)
        self.page = self.context.new_page()
        self.errors = []
        self.page.on("pageerror", lambda error: self.errors.append(str(error)))
        self.page.goto(f"https://127.0.0.1:{self.server.server_port}/")
        self.page.wait_for_selector("#screenVideo:visible")

    def tearDown(self):
        self.context.close()
        self.assertEqual([], self.errors)

    def rotate(self, width, height):
        self.page.set_viewport_size({"width": width, "height": height})
        self.page.wait_for_function("""height =>
          Math.abs(parseFloat(document.documentElement.style.getPropertyValue('--viewport-height'))-height)<1""",
                                    arg=height)

    def assert_fitted(self, ratio):
        self.page.wait_for_function("""ratio => {
          const r=document.querySelector('#screenShell').getBoundingClientRect();
          const stage=document.querySelector('#screenStage').getBoundingClientRect();
          return Math.abs(r.width/r.height-ratio)<.001 &&
            Math.abs(r.width-Math.min(stage.width,stage.height*ratio))<1;
        }""", arg=ratio)
        geometry = self.page.evaluate("""() => {
          const r=document.querySelector('#screenShell').getBoundingClientRect();
          const stage=document.querySelector('#screenStage').getBoundingClientRect();
          const v=document.querySelector('#screenVideo').getBoundingClientRect();
          return {width:r.width,height:r.height,stageWidth:stage.width,stageHeight:stage.height,
            canvasWidth:v.width,canvasHeight:v.height,overflow:document.documentElement.scrollHeight>innerHeight};
        }""")
        self.assertFalse(geometry["overflow"])
        self.assertAlmostEqual(geometry["width"], geometry["canvasWidth"], delta=1)
        self.assertAlmostEqual(geometry["height"], geometry["canvasHeight"], delta=1)
        return geometry

    def test_mobile_landscape_uses_viewport_and_restores_portrait_tools(self):
        self.rotate(844, 390)
        self.page.wait_for_selector("#restoreControls:visible")
        geometry = self.assert_fitted(3200 / 1440)
        self.assertAlmostEqual(844, geometry["stageWidth"], delta=1)
        self.assertAlmostEqual(390, geometry["stageHeight"], delta=1)
        self.assertAlmostEqual(844, geometry["width"], delta=1)
        self.assertGreater(geometry["height"], 375)
        self.rotate(390, 844)
        self.page.wait_for_selector("#openPanel:visible")
        self.assertTrue(self.page.locator("#restoreControls").is_hidden())
        self.assert_fitted(3200 / 1440)

    def test_manual_controls_survive_toolbar_resizes_and_manual_focus_survives_rotation(self):
        self.rotate(844, 390)
        self.page.locator("#restoreControls").click()
        self.rotate(844, 360)
        self.assertTrue(self.page.locator("#openPanel").is_visible())
        self.rotate(390, 844)
        self.page.locator("#focusMode").click()
        self.rotate(844, 390)
        self.rotate(390, 844)
        self.assertTrue(self.page.locator("#restoreControls").is_visible())
        self.assertTrue(self.page.locator("#openPanel").is_hidden())

    def test_portrait_source_keeps_full_content_then_source_rotation_fills_landscape(self):
        self.page.evaluate("""videoFixture.sourceWidth=1440;videoFixture.sourceHeight=3200;
          videoFixture.generation++;videoFixture.sockets.at(-1).key=true""")
        self.assert_fitted(1440 / 3200)
        self.rotate(844, 390)
        portrait = self.assert_fitted(1440 / 3200)
        self.assertAlmostEqual(390, portrait["height"], delta=1)
        self.assertAlmostEqual(175.5, portrait["width"], delta=1)
        self.page.evaluate("""videoFixture.sourceWidth=3200;videoFixture.sourceHeight=1440;
          videoFixture.generation++;videoFixture.sockets.at(-1).key=true""")
        self.assert_fitted(3200 / 1440)

    def test_mouse_desktop_does_not_automatically_hide_controls(self):
        desktop = self.browser.new_context(viewport={"width": 1440, "height": 900},
                                           ignore_https_errors=True)
        try:
            desktop.add_init_script(LANDSCAPE_VIDEO_FIXTURE)
            page = desktop.new_page()
            page.goto(f"https://127.0.0.1:{self.server.server_port}/")
            page.wait_for_selector("#screenVideo:visible")
            self.assertTrue(page.locator("#openPanel").is_visible())
            self.assertTrue(page.locator("#restoreControls").is_hidden())
        finally:
            desktop.close()


if __name__ == "__main__":
    unittest.main(verbosity=2)
