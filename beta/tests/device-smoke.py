"""Exercise the offline Beta 1 APK on a booted disposable Android emulator."""

import argparse
import json
from pathlib import Path
import re
import secrets
import subprocess
import sys
import time
import xml.etree.ElementTree as ET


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

    def run(self, apk):
        self.find_emulator()
        self.install(apk)
        self.offline()
        self.step = "launch Canary offline"
        self.adb("shell", "input", "keyevent", "KEYCODE_WAKEUP")
        self.adb("shell", "wm", "dismiss-keyguard")
        launch = self.adb("shell", "am", "start", "-W", "-n", ACTIVITY, timeout=30)
        if not re.search(r"^Status: ok\s*$", launch, re.M):
            raise SmokeError("Android did not report a successful launch of Canary")
        self.tap(self.screen("Today"), "Open Life")
        self.tap(self.screen("Life"), "Activity")
        self.tap(self.screen("Activity"), EVENT)
        self.screen("Event")
        for screen in ("Activity", "Life", "Today"):
            self.back(screen)
        self.offline()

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
        except SmokeError:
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
        smoke.run(args.apk.resolve())
    except (SmokeError, OSError) as exc:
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
