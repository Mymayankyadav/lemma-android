"""Exercise the offline Beta 1 APK on a booted disposable Android emulator."""

import argparse
from collections import Counter
import json
from pathlib import Path
import re
import secrets
import struct
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
import zlib


PACKAGE = "io.github.mymayankyadav.lemma.canary"
ACTIVITY = f"{PACKAGE}/.MainActivity"
BOUNDS = re.compile(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]")
EMULATOR_SERIAL = re.compile(r"emulator-\d+")
EVENT = "Evening library workshop"
PLACE = "Northfield Library"
SCREENS = {
    "Today": ("Today", "Open Life"),
    "Life": ("Life", "Activity", "One upcoming event"),
    "Activity": ("Activity", "Upcoming", EVENT),
    "Event": ("Sample event", EVENT, PLACE),
}
KNOWN_LABELS = sorted(
    {label for labels in SCREENS.values() for label in labels}
    | {"Lemma", "Beta 1 · Offline demo", "When", "Where"}
)


def decode_screenshot(path):
    """Read the unmodified 8-bit RGB/RGBA PNG emitted by Android screencap."""
    blob = path.read_bytes()
    if not blob.startswith(b"\x89PNG\r\n\x1a\n"):
        raise SmokeError("Unexpected Android screenshot signature")
    scan = bytearray()
    width = height = None
    offset = 8
    while offset + 12 <= len(blob):
        length, name = struct.unpack_from(">I4s", blob, offset)
        data = blob[offset + 8:offset + 8 + length]
        if name == b"IHDR":
            width, height, depth, kind, _, _, interlace = struct.unpack(">IIBBBBB", data)
            if depth != 8 or kind not in (2, 6) or interlace:
                raise SmokeError("Unexpected Android screenshot PNG format")
        elif name == b"IDAT":
            scan.extend(data)
        elif name == b"IEND":
            break
        offset += length + 12
    if not width or not height:
        raise SmokeError("Screenshot PNG has no dimensions")
    stride = 3 if kind == 2 else 4
    pitch = width * stride + 1
    pixels = zlib.decompress(scan)
    if len(pixels) != pitch * height:
        raise SmokeError("Screenshot PNG was truncated")
    prev = bytearray(pitch - 1)
    rows = []
    for y in range(height):
        begin = y * pitch
        kind = pixels[begin]
        row = bytearray(pixels[begin + 1:begin + pitch])
        for k in range(len(row)):
            a = row[k - stride] if k >= stride else 0
            b = prev[k]
            c = prev[k - stride] if k >= stride else 0
            if kind == 1:
                add = a
            elif kind == 2:
                add = b
            elif kind == 3:
                add = (a + b) // 2
            elif kind == 4:
                q = a + b - c
                pa, pb, pc = abs(q - a), abs(q - b), abs(q - c)
                add = a if pa <= min(pb, pc) else b if pb <= pc else c
            elif kind == 0:
                add = 0
            else:
                raise SmokeError("Unknown screenshot PNG filter")
            row[k] = (row[k] + add) & 255
        rows.append(row)
        prev = row
    return width, height, stride, rows


def luminance(color):
    values = [c / 255 for c in color]
    linear = [v / 12.92 if v <= 0.04045 else ((v + 0.055) / 1.055) ** 2.4 for v in values]
    return sum(v * k for v, k in zip(linear, (0.2126, 0.7152, 0.0722)))


def contrast(first, second):
    low, high = sorted((luminance(first), luminance(second)))
    return (high + 0.05) / (low + 0.05)


class SmokeError(RuntimeError):
    """A prerequisite or a smoke test expectation failed."""


class Smoke:
    def __init__(self, serial):
        self.serial = serial
        self.remote_xml = f"/data/local/tmp/lemma-smoke-{secrets.token_hex(6)}.xml"
        self.last_tree = None
        self.step = "prerequisites"

    def adb(self, *args, timeout=15):
        argv = ["adb"]
        if self.serial:
            argv += ["-s", self.serial]
        try:
            result = subprocess.run(
                [*argv, *args], check=False, capture_output=True, text=True, timeout=timeout,
            )
        except subprocess.TimeoutExpired as exc:
            raise SmokeError(f"adb {args[0]} timed out during {self.step}") from exc
        if result.returncode:
            # Avoid exporting raw host paths or device state through CI artifacts.
            raise SmokeError(f"adb {args[0]} failed during {self.step} (exit {result.returncode})")
        return result.stdout.strip()

    def find_emulator(self):
        if self.serial is None:
            devices = self.adb("devices").splitlines()[1:]
            connected = [line.split()[0] for line in devices if line.endswith("\tdevice")]
            if len(connected) != 1:
                raise SmokeError("Connect one disposable emulator or supply --serial")
            self.serial = connected[0]

        if not EMULATOR_SERIAL.fullmatch(self.serial):
            raise SmokeError("The smoke test requires an emulator-* serial")
        if self.adb("shell", "getprop", "ro.kernel.qemu") != "1":
            raise SmokeError("The selected device does not identify itself as an emulator")
        self.wait_until(
            lambda: self.adb("shell", "getprop", "sys.boot_completed") == "1",
            "Android did not finish booting",
        )

    def wait_until(self, condition, message, seconds=30):
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            if condition():
                return
            time.sleep(0.5)
        raise SmokeError(message)

    def install(self, apk):
        self.step = "install Canary APK"
        install = self.adb("install", "-r", str(apk), timeout=90)
        paths = self.adb("shell", "pm", "path", PACKAGE)
        if "Success" not in install.splitlines() or not paths.startswith("package:"):
            raise SmokeError("The Canary APK did not install under the expected package ID")
        if self.adb("shell", "pm", "clear", PACKAGE) != "Success":
            raise SmokeError("Could not reset the Canary app on the disposable emulator")

    def offline(self):
        self.step = "enable and verify airplane mode"
        self.adb("shell", "cmd", "connectivity", "airplane-mode", "enable")
        self.adb("shell", "svc", "wifi", "disable")
        self.adb("shell", "svc", "data", "disable")

        def radio_off():
            airplane = self.adb("shell", "cmd", "connectivity", "airplane-mode")
            wifi = self.adb("shell", "settings", "get", "global", "wifi_on")
            networks = self.adb("shell", "dumpsys", "connectivity")
            no_default = re.search(r"^\s*Active default network:\s*(?:none|null)\s*$", networks, re.M | re.I)
            return airplane == "enabled" and wifi == "0" and bool(no_default)

        self.wait_until(radio_off, "Airplane mode or absence of a default network could not be verified")

    def dump(self):
        self.adb("shell", "rm", "-f", self.remote_xml)
        self.adb("shell", "uiautomator", "dump", self.remote_xml, timeout=14)
        raw = self.adb("exec-out", "cat", self.remote_xml)
        root = ET.fromstring(raw)
        self.last_tree = root
        return root

    @staticmethod
    def app_nodes(tree):
        return [node for node in tree.iter("node") if node.get("package") == PACKAGE]

    def screen(self, screen):
        self.step = f"assert {screen}"
        expected = SCREENS[screen]
        deadline = time.monotonic() + 35
        last_error = None
        while time.monotonic() < deadline:
            try:
                tree = self.dump()
            except (SmokeError, ET.ParseError) as exc:
                last_error = exc
                time.sleep(0.5)
                continue
            nodes = self.app_nodes(tree)
            labels = [self.labels(node) for node in nodes]
            if all(any(marker in label for label in labels) for marker in expected):
                print(f"PASS {screen}", flush=True)
                return tree
            time.sleep(0.5)
        if self.last_tree is None and last_error is not None:
            raise SmokeError(f"No readable accessibility dump while waiting for {screen}") from last_error
        raise SmokeError(f"The Canary accessibility tree did not show {screen}")

    @staticmethod
    def labels(node):
        return " ".join(
            word for attr in ("text", "content-desc") for word in node.get(attr, "").split()
        )

    def tap(self, tree, target):
        self.step = f"tap {target}"
        parents = {child: parent for parent in tree.iter() for child in parent}
        matches = set()
        for node in self.app_nodes(tree):
            label = self.labels(node)
            if label != target and not label.startswith(target + " "):
                continue
            clickable = node
            while clickable is not None and clickable.get("package") == PACKAGE:
                if clickable.get("clickable") == "true" and clickable.get("enabled") == "true":
                    match = BOUNDS.fullmatch(clickable.get("bounds", ""))
                    if match:
                        x1, y1, x2, y2 = map(int, match.groups())
                        if x2 > x1 and y2 > y1:
                            matches.add(((x1 + x2) // 2, (y1 + y2) // 2))
                    break
                clickable = parents.get(clickable)
        if len(matches) != 1:
            raise SmokeError(f"Expected one enabled Canary accessibility target for {target}; found {len(matches)}")
        x, y = next(iter(matches))
        self.adb("shell", "input", "tap", str(x), str(y))

    def back(self, screen):
        self.step = f"Android Back to {screen}"
        self.adb("shell", "input", "keyevent", "KEYCODE_BACK")
        self.screen(screen)

    def bounds_for(self, tree, label, clickable=False, also_contains=None):
        parents = {child: parent for parent in tree.iter() for child in parent} if clickable else {}
        boxes = []
        for node in self.app_nodes(tree):
            text = self.labels(node)
            # WebView may expose a landmark's adjacent labels as one accessibility node.
            if also_contains is not None:
                if label not in text or also_contains not in text:
                    continue
            elif text != label:
                continue
            if clickable:
                while node is not None and node.get("package") == PACKAGE and node.get("clickable") != "true":
                    node = parents.get(node)
                if node is None or node.get("package") != PACKAGE or node.get("enabled") != "true":
                    continue
            match = BOUNDS.fullmatch(node.get("bounds", ""))
            if match:
                x1, y1, x2, y2 = map(int, match.groups())
                if x1 < x2 and y1 < y2:
                    boxes.append((x1, y1, x2, y2))
        if not boxes:
            raise SmokeError(f"No visible bounds for {label}")
        return min(boxes, key=lambda b: (b[2] - b[0]) * (b[3] - b[1]))

    def screenshot(self, evidence, name):
        evidence.mkdir(parents=True, exist_ok=True)
        result = subprocess.run(
            ["adb", "-s", self.serial, "exec-out", "screencap", "-p"],
            capture_output=True, timeout=15, check=False,
        )
        if result.returncode or not result.stdout.startswith(b"\x89PNG\r\n\x1a\n"):
            raise SmokeError("Could not capture Canary screenshot")
        (evidence / name).write_bytes(result.stdout)

    def assert_rendered_contrast(self, tree, top, mode, screenshot):
        self.step = f"assert rendered {mode} CTA and status contrast"
        width, height, stride, raster = decode_screenshot(screenshot)

        def pixels(frame, box):
            x1, y1, x2, y2 = box
            if not (0 <= x1 < x2 <= width and 0 <= y1 < y2 <= height):
                raise SmokeError("Screenshot does not cover the expected Canary bounds")
            for y in range(y1, y2):
                for x in range(x1, x2):
                    k = x * stride
                    yield x, y, tuple(frame[y][k:k + 3])

        def colors(frame, box):
            return Counter(color for _, _, color in pixels(frame, box))

        status = (0, 0, width, top)
        # API 35 stock portrait fixture: 0..52 at 320px holds the clock
        # digits; the neighboring notification icon starts farther right.
        # Require multi-digit width even if a future single icon shifts left.
        clock = (0, 0, width * 53 // 320, top)
        indicators = (width * 7 // 10, 0, width, top)
        background, _ = colors(raster, status).most_common(1)[0]
        x1, y1, x2, y2 = self.bounds_for(tree, "Open Life", clickable=True)
        span = x2 - x1
        dx = span // 8
        dy = (y2 - y1) // 5
        # The fixture is LTR; trim the right-most quarter containing the chevron.
        label = (x1 + dx, y1 + dy, x1 + span * 3 // 4, y2 - dy)
        bg, fg = ((168, 71, 109), (255, 255, 255)) if mode == "light" else ((216, 133, 162), (20, 20, 19))
        label_ratio = contrast(bg, fg)

        def dispersed(points, min_count, min_columns, min_rows):
            return (
                len(points) >= min_count
                and len({x for x, _, _ in points}) >= min_columns
                and len({y for _, y, _ in points}) >= min_rows
            )

        def check(frame):
            ratios = {}
            for name, box in (("clock", clock), ("right indicators", indicators)):
                points = [
                    (x, y, color) for x, y, color in pixels(frame, box)
                    if luminance(color) > luminance(background) and contrast(color, background) >= 4.5
                ]
                if not dispersed(points, 10, 14 if name == "clock" else 7, 4):
                    raise SmokeError(f"{mode} status {name} lacks readable glyph coverage")
                ratios[name] = max(contrast(color, background) for _, _, color in points)
            ink = [p for p in pixels(frame, label) if p[2] == fg]
            if colors(frame, label).most_common(1)[0][0] != bg or not dispersed(ink, 12, 10, 5) or label_ratio < 4.5:
                raise SmokeError(f"{mode} Open Life label lacks readable ink")
            return ratios

        def painted(frame, box, color):
            x1, y1, x2, y2 = box
            for y in range(y1, y2):
                for x in range(x1, x2):
                    k = x * stride
                    frame[y][k:k + 3] = bytes(color)

        def must_reject(edits, expected):
            changed = [row.copy() for row in raster]
            for box, color in edits:
                painted(changed, box, color)
            try:
                check(changed)
            except SmokeError as exc:
                if expected not in str(exc):
                    raise
            else:
                raise SmokeError(f"{mode} rendered negative control incorrectly passed: {expected}")

        ratios = check(raster)
        # Exercise the same gate without changing the saved screenshot.
        # Erase only the clock digits. The adjacent notification stays intact.
        must_reject([(clock, background)], "status clock")
        must_reject([(indicators, background)], "status right indicators")
        mid = width // 2
        must_reject([(status, background), ((mid, 2, mid + 4, 4), (255, 255, 255))], "status clock")
        must_reject([(label, bg)], "Open Life label")
        print(
            f"PASS rendered {mode}: clock {ratios['clock']:.2f}:1, "
            f"right indicators {ratios['right indicators']:.2f}:1, action label {label_ratio:.2f}:1; "
            "all four negative controls rejected",
            flush=True,
        )

    def assert_system_bar_clearance(self, tree, evidence, filename):
        self.step = "assert Today clears system bars"
        self.screenshot(evidence, filename)
        state = self.adb("shell", "dumpsys", "window", "displays")
        frames = {}
        for line in state.splitlines():
            match = re.search(
                r"type=(statusBars|navigationBars).*?frame=\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\].*?visible=true",
                line,
            )
            if match:
                side, *coords = match.groups()
                box = tuple(map(int, coords))
                if box[2] > box[0] and box[3] > box[1]:
                    frames.setdefault(side, set()).add(box)
        header = self.bounds_for(tree, "Lemma", also_contains="Beta 1 · Offline demo")
        # The Today heading and the Today dock may have identical labels; select the Life dock.
        dock = self.bounds_for(tree, "Life", clickable=True)
        top = max((b[3] for b in frames.get("statusBars", ())), default=0)
        bottom = min((b[1] for b in frames.get("navigationBars", ()) if b[1] > top), default=0)
        if not top or not bottom or header[1] < top or dock[3] > bottom:
            raise SmokeError(f"Canary system-bar clearance failed: status={top}, header={header}, dock={dock}, navigation={bottom}")
        print(f"PASS Today system bars: status ends {top}, header starts {header[1]}, dock ends {dock[3]}, navigation starts {bottom}", flush=True)
        return top

    def enter_event(self):
        self.tap(self.screen("Today"), "Open Life")
        self.tap(self.screen("Life"), "Activity")
        self.tap(self.screen("Activity"), EVENT)
        return self.screen("Event")

    def launch(self):
        self.step = "launch Canary offline"
        launch = self.adb("shell", "am", "start", "-W", "-n", ACTIVITY, timeout=30)
        if not re.search(r"^Status: ok\s*$", launch, re.M):
            raise SmokeError("Android did not report a successful launch of Canary")

    def assert_leaves_canary(self):
        self.step = "Android Back exits the Today root"
        self.adb("shell", "input", "keyevent", "KEYCODE_BACK")

        def exited():
            state = self.adb("shell", "dumpsys", "activity", "activities")
            resumed = [line for line in state.splitlines() if "mResumedActivity" in line or "topResumedActivity" in line]
            return any("ActivityRecord{" in line for line in resumed) and all(PACKAGE not in line for line in resumed)

        self.wait_until(exited, "Android Back did not exit the Canary from Today", seconds=15)
        print("PASS Android Back from dock Today exits Canary", flush=True)

    def launch_in_night_mode(self, mode):
        self.adb("shell", "cmd", "uimode", "night", mode)
        self.wait_until(
            lambda: self.adb("shell", "cmd", "uimode", "night") == f"Night mode: {mode}",
            f"Could not set emulator night mode to {mode}",
        )
        self.adb("shell", "am", "force-stop", PACKAGE)
        self.launch()
        return self.screen("Today")

    def run(self, apk, evidence):
        self.find_emulator()
        self.install(apk)
        self.offline()
        self.adb("shell", "input", "keyevent", "KEYCODE_WAKEUP")
        self.adb("shell", "wm", "dismiss-keyguard")
        original_scale = self.adb("shell", "settings", "get", "system", "font_scale")
        original_night = self.adb("shell", "cmd", "uimode", "night").removeprefix("Night mode: ")
        try:
            self.adb("shell", "settings", "put", "system", "font_scale", "1.0")
            for mode, label in (("no", "light"), ("yes", "dark")):
                today = self.launch_in_night_mode(mode)
                top = self.assert_system_bar_clearance(today, evidence, f"today-system-bars-{label}.png")
                self.assert_rendered_contrast(today, top, label, evidence / f"today-system-bars-{label}.png")
            event = self.enter_event()
            standard = self.bounds_for(event, EVENT)
            for screen in ("Activity", "Life", "Today"):
                self.back(screen)
            self.tap(self.enter_event(), "Today")
            self.screen("Today")
            self.assert_leaves_canary()
            self.adb("shell", "settings", "put", "system", "font_scale", "1.3")
            self.adb("shell", "am", "force-stop", PACKAGE)
            self.launch()
            big_event = self.enter_event()
            self.screenshot(evidence, "event-font-scale-1.3.png")
            scaled = self.bounds_for(big_event, EVENT)
            if scaled[3] - scaled[1] <= standard[3] - standard[1]:
                raise SmokeError("The event heading did not grow at system font scale 1.3")
            print(f"PASS Font scale 1.3: fixture heading grew from {standard[3] - standard[1]} to {scaled[3] - scaled[1]} px", flush=True)
            self.offline()
        finally:
            failed = sys.exc_info()[0] is not None
            try:
                self.restore_settings(original_night, original_scale)
            except (SmokeError, OSError):
                if not failed:
                    raise

    def restore_settings(self, original_night, original_scale):
        if original_night in ("no", "yes", "auto", "custom"):
            self.adb("shell", "cmd", "uimode", "night", original_night)
        if original_scale == "null":
            self.adb("shell", "settings", "delete", "system", "font_scale")
        elif re.fullmatch(r"\d+(?:\.\d+)?", original_scale):
            self.adb("shell", "settings", "put", "system", "font_scale", original_scale)

    def failure_evidence(self, directory, reason):
        directory.mkdir(parents=True, exist_ok=True)
        structure = []
        if self.last_tree is not None:
            for node in self.app_nodes(self.last_tree):
                text = self.labels(node)
                markers = [label for label in KNOWN_LABELS if label in text]
                if markers or node.get("clickable") == "true":
                    structure.append({
                        "fixture_labels": markers,
                        "clickable": node.get("clickable") == "true",
                        "enabled": node.get("enabled") == "true",
                        "bounds": node.get("bounds") if BOUNDS.fullmatch(node.get("bounds", "")) else None,
                    })
        report = {"step": self.step, "reason": reason, "canary_fixture_nodes": structure}
        (directory / "device-smoke-failure.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")

    def cleanup(self):
        # Do not issue commands to a physical device, even on a failing prerequisite.
        if self.serial is None or not EMULATOR_SERIAL.fullmatch(self.serial) or self.last_tree is None:
            return
        try:
            self.adb("shell", "rm", "-f", self.remote_xml, timeout=5)
        except (SmokeError, OSError):
            pass


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", type=Path, required=True, help="Built Canary Beta 1 APK")
    parser.add_argument("--evidence-dir", type=Path, required=True, help="Directory for sanitized failure evidence")
    parser.add_argument("--serial", help="ADB serial of the disposable Android emulator")
    args = parser.parse_args()
    smoke = Smoke(args.serial)
    try:
        if not args.apk.is_file():
            raise SmokeError("The APK file does not exist")
        smoke.run(args.apk.resolve(), args.evidence_dir)
    except (SmokeError, OSError, subprocess.TimeoutExpired) as exc:
        reason = str(exc) if isinstance(exc, SmokeError) else "ADB or the filesystem was unavailable"
        smoke.failure_evidence(args.evidence_dir, reason)
        print(f"FAIL {smoke.step}: {reason}", file=sys.stderr)
        return 1
    finally:
        smoke.cleanup()
    print("PASS Canary Beta 1 airplane-mode device smoke", flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
