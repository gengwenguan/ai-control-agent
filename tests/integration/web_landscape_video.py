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
    .replace("supported:true", "supported:true,sourceWidth:1440,sourceHeight:3200,generation:1")
    .replace("if(this.readyState!==1 ||", "if(videoFixture.pause || this.readyState!==1 ||")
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
        web_restart.Fixture.max_touch_points = 10
        web_restart.Fixture.max_touch_starts = 10
        self.context = self.browser.new_context(viewport={"width": 390, "height": 844},
                                               has_touch=True, ignore_https_errors=True)
        self.context.add_init_script(LANDSCAPE_VIDEO_FIXTURE)
        self.page = self.context.new_page()
        self.page.expose_function("fixtureActions", lambda: web_multitouch.Fixture.actions)
        self.errors = []
        self.page.on("pageerror", lambda error: self.errors.append(str(error)))
        self.page.goto(f"https://127.0.0.1:{self.server.server_port}/")
        self.page.wait_for_selector("#screenVideo:visible")
        self.page.wait_for_function("document.querySelector('#connection').dataset.ready === 'true'")
        self.cdp = self.context.new_cdp_session(self.page)

    def tearDown(self):
        self.context.close()
        self.assertEqual([], self.errors)

    def rotate(self, width, height):
        self.page.set_viewport_size({"width": width, "height": height})
        self.page.wait_for_function("""height =>
          Math.abs(parseFloat(document.documentElement.style.getPropertyValue('--viewport-height'))-height)<1""",
                                    arg=height)

    def set_source(self, width, height):
        self.page.evaluate("""([width,height])=>{
          videoFixture.sourceWidth=width;videoFixture.sourceHeight=height;
          videoFixture.generation++;videoFixture.sockets.at(-1).key=true;
        }""", [width, height])
        self.page.wait_for_function("""()=>document.querySelector('#frameStatus').textContent ===
          `视频 · ${videoFixture.generation}`""")

    def assert_fitted(self, ratio, rotated=False):
        physical_ratio = 1 / ratio if rotated else ratio
        self.page.wait_for_function("""ratio => {
          const r=document.querySelector('#screenShell').getBoundingClientRect();
          const stage=document.querySelector('#screenStage').getBoundingClientRect();
          return Math.abs(r.width/r.height-ratio)<.001 &&
            Math.abs(r.width-Math.min(stage.width,stage.height*ratio))<1;
        }""", arg=physical_ratio)
        self.assertEqual(rotated, self.page.evaluate("document.body.classList.contains('rotated-view')"))
        geometry = self.page.evaluate("""() => {
          const r=document.querySelector('#screenShell').getBoundingClientRect();
          const stage=document.querySelector('#screenStage').getBoundingClientRect();
          const v=document.querySelector('#screenVideo').getBoundingClientRect();
          return {width:r.width,height:r.height,stageWidth:stage.width,stageHeight:stage.height,
            canvasWidth:v.width,canvasHeight:v.height,canvasVisible:!document.querySelector('#screenVideo').hidden,
            overflow:document.documentElement.scrollHeight>innerHeight};
        }""")
        self.assertFalse(geometry["overflow"])
        if geometry["canvasVisible"]:
            self.assertAlmostEqual(geometry["width"], geometry["canvasWidth"], delta=1)
            self.assertAlmostEqual(geometry["height"], geometry["canvasHeight"], delta=1)
        return geometry

    def test_mobile_landscape_uses_viewport_and_restores_portrait_tools(self):
        self.set_source(3200, 1440)
        self.assert_fitted(3200 / 1440, rotated=True)
        self.rotate(844, 390)
        self.page.wait_for_selector("#restoreControls:visible")
        geometry = self.assert_fitted(3200 / 1440)
        self.assertAlmostEqual(844, geometry["stageWidth"], delta=1)
        self.assertAlmostEqual(390, geometry["stageHeight"], delta=1)
        self.assertAlmostEqual(844, geometry["width"], delta=1)
        self.assertGreater(geometry["height"], 375)
        self.rotate(390, 844)
        self.assert_fitted(3200 / 1440, rotated=True)
        self.assertTrue(self.page.locator("#openPanel").is_hidden())
        self.set_source(1440, 3200)
        self.page.wait_for_selector("#openPanel:visible")
        self.assertTrue(self.page.locator("#restoreControls").is_hidden())
        self.assert_fitted(1440 / 3200)

    def test_landscape_source_rotates_portrait_viewer_and_enlarges_content(self):
        before = self.assert_fitted(1440 / 3200)
        self.set_source(1920, 1080)
        self.page.wait_for_selector("#restoreControls:visible")
        geometry = self.assert_fitted(16 / 9, rotated=True)
        self.assertAlmostEqual(390, geometry["width"], delta=1)
        self.assertAlmostEqual(693.333, geometry["height"], delta=1)
        self.assertGreater(geometry["width"] * geometry["height"], 3 * 390 * 219.375)
        self.assertFalse(self.page.locator("#openPanel").is_visible())
        self.page.locator("#restoreControls").click()
        self.assert_fitted(16 / 9)
        self.rotate(390, 810)
        self.assertTrue(self.page.locator("#openPanel").is_visible())
        self.page.locator("#focusMode").click()
        self.assert_fitted(16 / 9, rotated=True)
        self.set_source(1440, 3200)
        self.assert_fitted(1440 / 3200)
        self.assertTrue(self.page.locator("#restoreControls").is_visible())
        self.assertGreaterEqual(self.page.locator("#screenShell").bounding_box()["height"], before["height"])

    def test_stale_video_keeps_last_source_orientation_and_ratio(self):
        self.set_source(1920, 1080)
        before = self.assert_fitted(16 / 9, rotated=True)
        self.page.evaluate("videoFixture.pause=true")
        self.page.wait_for_selector("#screenVideo", state="hidden")
        self.rotate(390, 810)
        after = self.assert_fitted(16 / 9, rotated=True)
        self.assertAlmostEqual(before["width"], after["width"], delta=1)
        self.assertAlmostEqual(before["height"], after["height"], delta=1)
        self.page.evaluate("videoFixture.pause=false;videoFixture.sockets.at(-1).key=true")
        self.page.wait_for_selector("#screenVideo:visible")
        self.assert_fitted(16 / 9, rotated=True)

    def test_rotated_tap_swipe_and_marker_match_source_coordinates(self):
        web_restart.select_setting(self.page, "#swipeMode", "swipe")
        self.set_source(1920, 1080)
        self.assert_fitted(16 / 9, rotated=True)
        rect = self.page.locator("#screenShell").bounding_box()
        x, y = rect["x"] + rect["width"] * .7, rect["y"] + rect["height"] * .25
        self.page.touchscreen.tap(x, y)
        self.page.wait_for_function("async()=> (await fixtureActions()).some(a=>a.path?.endsWith('/tap'))")
        tap = next(a for a in web_multitouch.Fixture.actions if a.get("path", "").endswith("/tap"))
        self.assertAlmostEqual(.25, tap["point"]["x"], delta=.005)
        self.assertAlmostEqual(.3, tap["point"]["y"], delta=.005)
        self.page.mouse.move(x, y)
        self.page.mouse.down()
        marker = self.page.locator("#touchMarker").bounding_box()
        self.assertAlmostEqual(x, marker["x"] + marker["width"] / 2, delta=1)
        self.assertAlmostEqual(y, marker["y"] + marker["height"] / 2, delta=1)
        self.page.mouse.move(rect["x"] + rect["width"] * .3, rect["y"] + rect["height"] * .75)
        self.page.mouse.up()
        self.page.wait_for_function("async()=> (await fixtureActions()).some(a=>a.path?.endsWith('/swipe'))")
        swipe = next(a for a in web_multitouch.Fixture.actions if a.get("path", "").endswith("/swipe"))
        for point, expected in ((swipe["from"], (.25, .3)), (swipe["to"], (.75, .7))):
            self.assertAlmostEqual(expected[0], point["x"], delta=.005)
            self.assertAlmostEqual(expected[1], point["y"], delta=.005)

    def test_rotated_multitouch_and_source_rotation_release_held_touches(self):
        self.set_source(1920, 1080)
        self.assert_fitted(16 / 9, rotated=True)
        rect = self.page.locator("#screenShell").bounding_box()
        self.cdp.send("Input.dispatchTouchEvent", {"type": "touchStart", "touchPoints": [
            {"id": 1, "x": rect["x"] + rect["width"] * .2, "y": rect["y"] + rect["height"] * .3},
            {"id": 2, "x": rect["x"] + rect["width"] * .7, "y": rect["y"] + rect["height"] * .6}]})
        self.page.wait_for_function("async()=> (await fixtureActions()).some(a=>a.pointers?.length===2)")
        points = web_multitouch.Fixture.pointers
        for point, expected in zip(points, ((.3, .8), (.6, .3))):
            self.assertAlmostEqual(expected[0], point["point"]["x"], delta=.005)
            self.assertAlmostEqual(expected[1], point["point"]["y"], delta=.005)
        self.assertTrue(self.page.locator("#releaseDrag").is_visible())
        restore = self.page.locator("#restoreControls").bounding_box()
        release = self.page.locator("#releaseDrag").bounding_box()
        self.assertGreaterEqual(restore["width"], 44)
        self.assertGreaterEqual(release["width"], 44)
        self.assertLess(release["x"] + release["width"], restore["x"])
        self.set_source(1440, 3200)
        self.assert_fitted(1440 / 3200)
        self.page.wait_for_function("async()=> (await fixtureActions()).some(a=>a.phase==='end')")
        self.assertIsNone(web_multitouch.Fixture.drag_id)
        self.assertEqual([], web_multitouch.Fixture.pointers)
        self.cdp.send("Input.dispatchTouchEvent", {"type": "touchEnd", "touchPoints": []})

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
            desktop.add_init_script(LANDSCAPE_VIDEO_FIXTURE.replace(
                "sourceWidth:1440,sourceHeight:3200", "sourceWidth:1920,sourceHeight:1080"))
            page = desktop.new_page()
            page.goto(f"https://127.0.0.1:{self.server.server_port}/")
            page.wait_for_selector("#screenVideo:visible")
            self.assertTrue(page.locator("#openPanel").is_visible())
            self.assertTrue(page.locator("#restoreControls").is_hidden())
        finally:
            desktop.close()

    def test_touch_viewer_with_fine_pointer_enters_landscape_and_restores_portrait(self):
        viewer = self.browser.new_context(viewport={"width": 390, "height": 844},
                                         ignore_https_errors=True)
        try:
            viewer.add_init_script(LANDSCAPE_VIDEO_FIXTURE)
            viewer.add_init_script("Object.defineProperty(navigator,'maxTouchPoints',{get:()=>5});")
            page = viewer.new_page()
            page.goto(f"https://127.0.0.1:{self.server.server_port}/")
            page.wait_for_selector("#screenVideo:visible")
            self.assertTrue(page.evaluate("matchMedia('(pointer: fine)').matches"))
            self.assertFalse(page.evaluate("matchMedia('(pointer: coarse)').matches"))
            page.set_viewport_size({"width": 844, "height": 390})
            page.wait_for_selector("#restoreControls:visible")
            page.wait_for_function("""()=>document.querySelector('#screenStage').clientWidth===844 &&
              document.querySelector('#screenStage').clientHeight===390""")
            self.assertTrue(page.locator("#openPanel").is_hidden())
            page.set_viewport_size({"width": 390, "height": 844})
            page.wait_for_selector("#openPanel:visible")
            self.assertTrue(page.locator("#restoreControls").is_hidden())
        finally:
            viewer.close()


if __name__ == "__main__":
    unittest.main(verbosity=2)
