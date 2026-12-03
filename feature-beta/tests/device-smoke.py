"""Run the real launcher and exercise its WebView on a disposable offline emulator."""

import argparse
from pathlib import Path
import re
import subprocess
import time
import xml.etree.ElementTree as ET


PACKAGE = "io.github.mymayankyadav.lemma.canary"
ACTIVITY = f"{PACKAGE}/.MainActivity"
LAYOUT = "/data/local/tmp/lemma-feature-beta.xml"


class Device:
    def __init__(self, adb, serial):
        self.adb = [adb, "-s", serial]

    def run(self, *args):
        return subprocess.check_output(self.adb + list(args), text=True, timeout=150).strip()

    def shell(self, command):
        return self.run("shell", command)

    def snapshot(self):
        value = self.shell(f"rm -f {LAYOUT} && uiautomator dump {LAYOUT} >/dev/null && cat {LAYOUT}")
        return list(ET.fromstring(value[value.index("<?xml"):]).iter("node"))

    def find(self, label, timeout=55):
        deadline = time.monotonic() + timeout
        names = []
        while time.monotonic() < deadline:
            try:
                nodes = self.snapshot()
            except (ET.ParseError, ValueError, subprocess.SubprocessError):
                continue
            names = []
            for node in nodes:
                if node.get("package") != PACKAGE:
                    continue
                labels = [node.get("text", ""), node.get("content-desc", "")]
                if any(re.fullmatch(label, name, re.IGNORECASE) for name in labels):
                    return node
                names.extend(name for name in labels if name)
        raise AssertionError(f"Missing {label!r} in the canary WebView. Visible labels: {names}")

    def tap(self, label):
        node = self.find(label)
        left, top, right, bottom = map(int, re.findall(r"\d+", node.get("bounds", "")))
        if right <= left or bottom <= top:
            raise AssertionError(f"No tappable area for {label!r}")
        self.shell(f"input tap {(left + right) // 2} {(top + bottom) // 2}")

    def launch(self):
        result = self.shell(
            f"am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n {ACTIVITY}"
        )
        if "Status: ok" not in result or PACKAGE not in result:
            raise AssertionError(result)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("serial")
    parser.add_argument("--adb", default="adb")
    args = parser.parse_args()
    device = Device(args.adb, args.serial)
    if not args.serial.startswith("emulator-") or device.shell("getprop ro.boot.qemu") != "1":
        raise SystemExit("Use a disposable Android emulator with no accounts or private data.")
    if device.shell("getprop sys.boot_completed") != "1":
        raise SystemExit("Wait until the emulator has booted.")

    device.shell("cmd connectivity airplane-mode enable")
    device.shell("svc wifi disable")
    device.shell("svc data disable")
    for _ in range(8):
        if (device.shell("settings get global airplane_mode_on") == "1"
                and device.shell("settings get global wifi_on") == "0"
                and re.search(r"^\s*Active default network:\s*(none|null)\s*$",
                              device.shell("dumpsys connectivity"), re.MULTILINE | re.IGNORECASE)):
            break
        time.sleep(1)
    else:
        raise AssertionError("Expected airplane mode with no default network before opening the APK.")
    device.shell("input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard")
    if "Success" not in device.run("install", "-r", str(args.apk.resolve())):
        raise AssertionError("Canary APK installation failed.")
    if device.shell(f"pm clear {PACKAGE}") != "Success":
        raise AssertionError("Could not begin with fresh canary state.")
    device.launch()
    device.find("Today")
    device.find("Paths")
    device.find("Calendar")
    device.find("Capture")
    print("PASS real Android launcher and Core navigation in offline WebView", flush=True)

    device.tap("Paths")
    device.find("Real Analysis")
    print("PASS seeded study path in Android WebView", flush=True)
    device.tap("Calendar")
    device.tap("Tasks(, .* open)?")
    device.find("Filter")
    print("PASS Calendar and its Tasks view in Android WebView", flush=True)

    device.shell(f"am force-stop {PACKAGE}")
    device.launch()
    device.find("Today")
    device.find("Capture")
    print("PASS Android app cold relaunch while offline", flush=True)


if __name__ == "__main__":
    main()
