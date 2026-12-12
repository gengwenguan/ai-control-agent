#!/usr/bin/env python3
"""Validate native phone setup on an awake, unlocked test phone using authorized ADB.

Requires Android 8+, the debug APK, and accessibility/notifications enabled.

Navigates settings, checks automatic service startup and cancels/approves capture.
Stops via the same service intent used by the notification's stop action.
--verify-battery-request also cancels/approves the system battery exemption dialog;
arrange an ungranted exemption before that test. This script never uses root.
System dialogs must expose the standard android:id/button1/button2 buttons.
"""
import argparse
import json
from pathlib import Path
import re
import subprocess
import time
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET


PACKAGE = "site.gwghome.aicontrol"


class Phone:
    def __init__(self, args):
        self.command = [args.adb, "-s", args.device]
        self.output = args.output
        self.output.mkdir(parents=True, exist_ok=True)
        self.records = []
        self.opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        self.base = args.base_url.rstrip("/") + "/api/v1/"
        self.tree = None

    def adb(self, *command):
        return subprocess.check_output(self.command + list(command), timeout=25)

    def observe(self):
        # UiAutomator can suppress other accessibility services while connected.
        # Prefer the app's observer so connected-state assertions stay meaningful.
        try:
            with self.opener.open(self.base + "ui", timeout=3) as response:
                ui = json.load(response)
            self.tree = ET.Element("hierarchy")
            ET.SubElement(self.tree, "node", bounds=f"[0,0][{ui['screen']['width']},{ui['screen']['height']}]")
            nodes = []
            for item in ui["nodes"]:
                bounds = item["bounds"]
                node = ET.SubElement(self.tree, "node", {
                    "text": item.get("text") or "",
                    "resource-id": item.get("resourceId") or "",
                    "class": item.get("className") or "",
                    "package": ui["packageName"] or "",
                    "enabled": str(item["enabled"]).lower(),
                    "clickable": str(item["clickable"]).lower(),
                    "bounds": f"[{bounds['left']},{bounds['top']}][{bounds['right']},{bounds['bottom']}]",
                })
                nodes.append(node)
            return nodes
        except (urllib.error.URLError, TimeoutError, ConnectionError):
            pass
        for _ in range(3):
            self.adb("shell", "rm", "-f", "/sdcard/phone-setup-validation.xml")
            self.adb("shell", "uiautomator", "dump", "/sdcard/phone-setup-validation.xml")
            try:
                self.tree = ET.fromstring(
                    self.adb("shell", "cat", "/sdcard/phone-setup-validation.xml"))
                return list(self.tree.iter("node"))
            except (subprocess.CalledProcessError, ET.ParseError):
                pass
        raise AssertionError("Cannot read an idle UI hierarchy")

    def scroll(self, forward=True):
        screen = re.findall(r"\d+", self.tree[0].get("bounds"))
        width, height = int(screen[2]), int(screen[3])
        low, high = int(height * .80), int(height * .20)
        # Use the outside page margin, clear of selectable addresses and cards.
        # Overlapping swipes cover the longer connection/permission layout.
        swipe_x = int(width * .035)
        self.adb("shell", "input", "swipe", str(swipe_x),
                 str(low if forward else high), str(swipe_x),
                 str(high if forward else low), "450")
        time.sleep(.7)

    def find(self, text, scroll=True):
        nodes = self.observe()
        for attempt in range(14 if scroll else 1):
            matches = [node for node in nodes if node.get("text") == text]
            if matches:
                node = matches[0]
                _, top, _, bottom = map(int, re.findall(r"\d+", node.get("bounds")))
                height = int(re.findall(r"\d+", self.tree[0].get("bounds"))[3])
                center = (top + bottom) // 2
                if (node.get("class") == "android.widget.Button" or node.get("clickable") == "true") and (
                        bottom - top < height * .025 or not height * .05 < center < height * .95):
                    self.scroll(center > height // 2)
                    nodes = self.observe()
                    continue
                return node
            if attempt == 6:
                for _ in range(6):
                    self.scroll(False)
            else:
                self.scroll()
            nodes = self.observe()
        raise AssertionError(f"UI text not visible: {text}")

    def tap(self, node):
        left, top, right, bottom = map(int, re.findall(r"\d+", node.get("bounds")))
        assert node.get("enabled") == "true" and right > left and bottom > top
        self.adb("shell", "input", "tap", str((left + right) // 2), str((top + bottom) // 2))
        time.sleep(.7)

    def click(self, text):
        self.tap(self.find(text))

    def system_button(self, positive):
        button_id = "android:id/button1" if positive else "android:id/button2"
        matches = [node for node in self.observe() if node.get("resource-id") == button_id]
        assert len(matches) == 1, f"Expected standard system button: {button_id}"
        assert matches[0].get("package") != PACKAGE, "Expected a system authorization dialog"
        self.tap(matches[0])

    def app(self):
        self.adb("shell", "am", "start", "-f", "0x04000000", "-n", PACKAGE + "/.MainActivity")
        time.sleep(.7)
        self.observe()

    def back(self):
        self.adb("shell", "input", "keyevent", "4")
        time.sleep(.7)
        self.observe()

    def assert_system(self):
        packages = {node.get("package") for node in self.observe()}
        assert any(package and package != PACKAGE and package != "com.android.systemui"
                   for package in packages), packages

    def record(self, name, **details):
        self.records.append({"check": name, "passed": True, **details})
        (self.output / "setup.json").write_text(
            json.dumps({"ok": False, "checks": self.records}, ensure_ascii=False, indent=2))
        print(f"PASS {name}", flush=True)

    def screenshot(self, name):
        (self.output / (name + ".png")).write_bytes(self.adb("exec-out", "screencap", "-p"))

    def status(self):
        with self.opener.open(self.base + "status", timeout=8) as response:
            return json.load(response)

    def wait_status(self):
        deadline = time.monotonic() + 10
        while time.monotonic() < deadline:
            try:
                status = self.status()
                if status["controlConnected"]:
                    return status
            except (urllib.error.URLError, TimeoutError, ConnectionError):
                pass
            time.sleep(.2)
        raise AssertionError("Control service did not start/connect")

    def stop_action(self):
        self.adb("shell", "input", "keyevent", "3")
        self.adb("shell", "run-as", PACKAGE, "am", "startservice", "--user", "0",
                 "-n", PACKAGE + "/.RemoteControlService",
                 "-a", PACKAGE + ".STOP")
        deadline = time.monotonic() + 5
        while time.monotonic() < deadline:
            try:
                self.status()
            except (urllib.error.URLError, TimeoutError, ConnectionError):
                break
            time.sleep(.2)
        else:
            raise AssertionError("Service still listening after stop action")
        time.sleep(1)
        try:
            self.status()
        except (urllib.error.URLError, TimeoutError, ConnectionError):
            return
        raise AssertionError("Stopped service restarted without opening the app")

    def assert_no_service_buttons(self):
        self.find("权限与运行保障")
        buttons = set()
        labels = set()
        previous = None
        for _ in range(10):
            nodes = self.observe()
            visible = [(node.get("text"), node.get("bounds")) for node in nodes]
            buttons.update(node.get("text") for node in nodes
                           if node.get("class") == "android.widget.Button")
            labels.update(node.get("text") for node in nodes)
            if visible == previous:
                break
            previous = visible
            self.scroll()
        assert "启动控制服务（无需屏幕捕获）" not in buttons
        assert "停止远程控制" not in buttons
        assert "屏幕画面" in labels
        return sorted(buttons)

    def request_capture(self):
        self.click("屏幕画面")
        self.click("授权屏幕画面")

    def open_battery(self):
        self.click("后台运行")
        self.click("前往设置")

    def fresh_image(self):
        with self.opener.open(self.base + "screen/latest.jpg", timeout=8) as response:
            image = response.read()
            assert image.startswith(b"\xff\xd8")
            return json.loads(response.headers["X-Frame-Metadata"])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--device", required=True)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--base-url", required=True, help="Reachable HTTP origin or ADB forwarded origin")
    parser.add_argument("--output", type=Path, required=True, help="Evidence directory")
    parser.add_argument("--verify-battery-request", action="store_true")
    args = parser.parse_args()
    phone = Phone(args)
    try:
        phone.app()
        initial = phone.wait_status()
        assert initial["deviceType"] == "phone"
        assert initial["deviceState"]["interactive"] and not initial["deviceState"]["keyguardLocked"], \
            "Use an awake, unlocked test phone"
        phone.find("本机服务运行中")
        phone.record("opening phone app automatically starts service",
                     instance=initial["instanceId"])
        buttons = phone.assert_no_service_buttons()
        phone.record("phone home shows status without start/stop buttons", buttons=buttons)
        if args.verify_battery_request:
            phone.find("电池优化豁免未允许 · 后台可能断连")
            phone.screenshot("battery-pending")
            phone.open_battery()
            phone.assert_system()
            phone.screenshot("battery-dialog")
            phone.system_button(False)
            phone.find("电池优化豁免未允许 · 后台可能断连")
            phone.record("battery rejection preserves pending status")
            phone.open_battery()
            phone.system_button(True)
            phone.find("电池优化豁免：已允许")
            phone.record("system battery grant refreshes on return without root")
        phone.open_battery()
        phone.assert_system()
        phone.back()
        phone.find("电池优化豁免：已允许")
        phone.record("granted battery button opens settings")
        phone.click("远程操作")
        phone.click("继续")
        phone.assert_system()
        phone.back()
        phone.find("已开启 · 可点击、滑动和输入")
        phone.record("accessibility disclosure and settings link")
        phone.click("通知权限")
        phone.assert_system()
        phone.back()
        phone.find("已允许")
        phone.record("notification settings link and return")
        phone.click("锁屏唤醒与厂商设置")
        phone.click("打开应用设置")
        phone.assert_system()
        phone.back()
        phone.record("vendor app settings link and return")
        assert phone.wait_status()["instanceId"] == initial["instanceId"]
        phone.record("returning from settings keeps the service instance")
        phone.stop_action()
        phone.record("notification stop intent stops service until app is opened")
        phone.app()
        phone.find("本机服务运行中")
        status = phone.wait_status()
        assert status["deviceType"] == "phone" and status["controlConnected"]
        if status["capture"]["available"]:
            phone.find("截图可用 · 实时视频需授权")
        else:
            phone.find("画面不可用 · 点击授权")
        assert not status["deviceState"]["keyguardLocked"]
        assert status["instanceId"] != initial["instanceId"]
        phone.record("reopening app automatically starts a new service without capture")
        phone.request_capture()
        phone.system_button(False)
        rejected = phone.status()
        assert not rejected["capture"]["mediaProjectionActive"]
        phone.record("screen capture rejection preserves pending status")
        phone.request_capture()
        phone.system_button(True)
        phone.find("屏幕捕获已授权 · 用于截图和实时视频")
        active = phone.status()
        assert active["capture"]["mediaProjectionActive"]
        phone.screenshot("capture-on-demand")
        phone.record("screen capture grant enters on-demand mode")
        old_frame = phone.fresh_image()
        time.sleep(1)
        idle = phone.status()
        assert idle["capture"]["mode"] == "on_demand"
        assert idle["capture"]["mediaProjectionActive"]
        assert idle["capture"]["latestFrame"]["frameId"] == old_frame["frameId"]
        phone.find("屏幕捕获已授权 · 用于截图和实时视频")
        phone.record("idle UI polling does not produce frames")
        fresh = phone.fresh_image()
        assert int(fresh["frameId"]) > int(old_frame["frameId"])
        assert fresh["instanceId"] == active["instanceId"]
        phone.find("屏幕捕获已授权 · 用于截图和实时视频")
        phone.record("latest image triggers one fresh capture",
                     frame_before=old_frame["frameId"], frame_after=fresh["frameId"])
        for _ in range(3):
            phone.adb("shell", "input", "keyevent", "3")
            phone.app()
            resumed = phone.wait_status()
            assert resumed["instanceId"] == active["instanceId"]
            assert resumed["capture"]["mediaProjectionActive"]
            assert resumed["capture"]["screenEpoch"] == active["capture"]["screenEpoch"]
        phone.record("three foreground returns preserve capture authorization and instance")
        (args.output / "setup.json").write_text(
            json.dumps({"ok": True, "checks": phone.records}, ensure_ascii=False, indent=2))
    finally:
        phone.adb("shell", "rm", "-f", "/sdcard/phone-setup-validation.xml")


if __name__ == "__main__":
    main()
