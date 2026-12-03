"""Run the real launcher and exercise its WebView on a disposable offline emulator."""

import argparse
from pathlib import Path
import re
import subprocess
import time
import xml.etree.ElementTree as ET


PACKAGE = "io.github.mymayankyadav.lemma.canary"
LAYOUT = "/data/local/tmp/lemma-feature-beta.xml"
DRAFT = "Synthetic canary draft"
EDITOR = "android.widget.EditText"


def wait_for(condition, description, seconds=90):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if value := condition():
            return value
        time.sleep(1)
    raise AssertionError(description)


class Device:
    def __init__(self, adb, serial, appearance):
        self.adb = [adb, "-s", serial]
        self.package = PACKAGE + ".preflight" if appearance else PACKAGE
        launcher = "AppearanceActivity" if appearance else "MainActivity"
        self.activity = f"{self.package}/{PACKAGE}.{launcher}"
        runner = "AppearanceInstrumentation" if appearance else "RecoveryInstrumentation"
        self.runner = f"{self.package}.test/{PACKAGE}.{runner}"

    def run(self, *args):
        return subprocess.check_output(self.adb + list(args), text=True, timeout=150).strip()

    def shell(self, command):
        return self.run("shell", command)

    def snapshot(self):
        value = self.shell(f"rm -f {LAYOUT} && uiautomator dump {LAYOUT} >/dev/null && cat {LAYOUT}")
        return list(ET.fromstring(value[value.index("<?xml"):]).iter("node"))

    def find(self, label=None, timeout=55, *, widget=None):
        deadline = time.monotonic() + timeout
        names = []
        while time.monotonic() < deadline:
            try:
                nodes = self.snapshot()
            except (ET.ParseError, ValueError, subprocess.SubprocessError):
                continue
            names = []
            for node in nodes:
                if node.get("package") != self.package:
                    continue
                labels = [node.get("text", ""), node.get("content-desc", "")]
                class_name = node.get("class", "")
                if ((widget is None or class_name == widget)
                        and (label is None or any(re.fullmatch(label, name, re.IGNORECASE) for name in labels))):
                    return node
                names.extend(name for name in labels if name)
        raise AssertionError(f"Missing {label or widget!r} in the canary WebView. Visible labels: {names}")

    def tap(self, label=None, timeout=55, *, widget=None):
        self.tap_node(self.find(label, timeout, widget=widget), label or widget)

    def tap_node(self, node, label):
        left, top, right, bottom = map(int, re.findall(r"\d+", node.get("bounds", "")))
        if right <= left or bottom <= top:
            raise AssertionError(f"No tappable area for {label!r}")
        self.shell(f"input tap {(left + right) // 2} {(top + bottom) // 2}")

    def capture_editor(self):
        try:
            editors = [
                node for node in self.snapshot()
                if node.get("package") == self.package
                and node.get("class") == EDITOR
                and node.get("enabled") == "true"
                and node.get("focusable") == "true"
            ]
        except (ET.ParseError, ValueError, subprocess.SubprocessError):
            return None
        if len(editors) != 1:
            return None
        editor = editors[0]
        bounds = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", editor.get("bounds", ""))
        if not bounds:
            return None
        left, top, right, bottom = map(int, bounds.groups())
        return editor.attrib if right > left and bottom > top else None

    def enter_capture_draft(self):
        self.find("Add task")

        def focused_editor():
            try:
                if not self.resumed_activity() or not self.keyboard_shown():
                    return None
                editor = self.capture_editor()
                if (editor is not None and editor.get("focused") == "true"
                        and editor.get("text") in (None, "", "What do you want to add?")):
                    return editor
            except subprocess.SubprocessError:
                return None
            return None

        for _ in range(3):
            editor = wait_for(self.capture_editor, "Capture did not show one enabled editor.", seconds=12)
            self.tap_node(editor, "Capture editor")
            try:
                wait_for(focused_editor, "Capture editor did not own the foreground input focus.", seconds=8)
                break
            except AssertionError:
                continue
        else:
            raise AssertionError("The visible Capture editor never acquired Android/WebView input focus.")

        self.shell("input text Synthetic%scanary%sdraft")

        def correct_value():
            editor = self.capture_editor()
            return editor is not None and editor.get("text") == DRAFT

        wait_for(correct_value, "One Android text entry did not fill the focused Capture editor with the exact fixture.",
                 seconds=55)
        print("PASS visible Capture editor owns Android/WebView focus and receives one exact text entry", flush=True)

    def launch(self):
        result = self.shell(
            f"am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n {self.activity}"
        )
        if self.package not in result or not ("Status: ok" in result or "Status: timeout" in result):
            raise AssertionError(result)
        wait_for(self.resumed_activity, "Canary activity did not reach the foreground.")

    def resumed_activity(self):
        activities = self.shell("dumpsys activity activities")
        components = {self.activity, self.activity.replace(f"/{PACKAGE}.", "/.")}
        match = re.search(r"topResumedActivity=ActivityRecord\{([0-9a-f]+)\s+u\d+ (?:"
                          + "|".join(map(re.escape, sorted(components))) + r")(?:\s|\})", activities)
        return match.group(1) if match else None

    def back(self):
        self.shell("input keyevent KEYCODE_BACK")

    def keyboard_shown(self):
        return "mInputShown=true" in self.shell("dumpsys input_method")

    def close_keyboard(self):
        if self.keyboard_shown():
            self.back()
            wait_for(lambda: not self.keyboard_shown(), "The software keyboard did not hide.")

    def check_resize(self):
        rotation = self.shell("wm user-rotation")
        if not re.fullmatch(r"free|lock [0-3]", rotation):
            raise AssertionError(f"Unknown emulator rotation: {rotation!r}")
        size = re.search(r"Override size: (\d+x\d+)", self.shell("wm size"))
        original_size = size.group(1) if size else "reset"
        activity = self.resumed_activity()

        def display_config():
            return self.shell("am get-config").splitlines()[0]

        def landscape_config():
            configuration = display_config()
            return configuration if "-land-" in configuration else None

        try:
            self.shell("wm user-rotation lock 0")
            wait_for(lambda: "-port-" in display_config(), "Display did not reach portrait.")
            self.shell("wm user-rotation lock 1")
            landscape = wait_for(landscape_config, "Display did not rotate to landscape.")
            self.find(DRAFT)
            self.shell("wm size 800x1200")
            wait_for(lambda: display_config() != landscape, "Display dimensions did not change.")
            self.find(DRAFT)
            if not activity or self.resumed_activity() != activity:
                raise AssertionError("Rotation or resize recreated the Canary activity.")
        finally:
            self.shell(f"wm size {original_size}; wm user-rotation {rotation}")

    def check_back_scenarios(self, apk):
        if "Success" not in self.run("install", "-r", "-t", str(apk)):
            raise AssertionError("Recovery test APK installation failed.")
        failures = []
        for scenario, expected in {
            "missing": "PASS recovery Back with missing handler",
            "failed": "PASS recovery Back with failed handler",
            "dirty-pad": "PASS Android Back preserves a dirty Pad on Keep editing and discards on confirmation",
        }.items():
            self.shell(f"am force-stop {self.package}")
            result = self.shell(f"am instrument -w -r -e scenario {scenario} {self.runner}")
            if expected not in result or "INSTRUMENTATION_CODE: -1" not in result:
                failures.append(f"{scenario}: {result}")
            else:
                print(expected, flush=True)
        if failures:
            raise AssertionError("\n".join(failures))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("serial")
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--appearance", action="store_true")
    args = parser.parse_args()
    device = Device(args.adb, args.serial, args.appearance)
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
    if not args.appearance and "Success" not in device.run("install", "-r", str(args.apk.resolve())):
        raise AssertionError("Canary APK installation failed.")
    recovery_apk = args.apk.resolve().with_name(args.apk.stem + "-Test.apk")
    if not recovery_apk.is_file():
        raise SystemExit("Build the companion recovery test APK in the same directory.")
    if device.shell(f"pm clear {device.package}") != "Success":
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

    device.tap("Capture")
    device.enter_capture_draft()
    device.close_keyboard()
    device.back()
    device.find(r"Discard changes\?")
    device.tap("Keep editing")
    device.find(DRAFT)
    device.close_keyboard()
    device.check_resize()
    device.back()
    device.tap("Discard changes")
    device.find("Filter")
    print("PASS dirty Back guard and unsaved draft on the same route after rotation and resize", flush=True)

    device.back()
    device.find(r"Choose date: .*|Next (day|week|month)")
    print("PASS Android Back navigates from Tasks to Calendar", flush=True)

    device.tap("Today")
    device.find("Capture")
    activity = device.resumed_activity()
    device.back()
    wait_for(lambda: device.resumed_activity() is None, "Today did not background the Canary task.")
    device.launch()
    if not activity or device.resumed_activity() != activity:
        raise AssertionError("Canary returned in a different activity after Back from Today.")
    device.find("Today")
    print("PASS Back from Today backgrounds and retains the same task", flush=True)
    device.check_back_scenarios(recovery_apk)


if __name__ == "__main__":
    main()
