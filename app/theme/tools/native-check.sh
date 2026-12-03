#!/usr/bin/env bash
set -euo pipefail

if [[ $# != 4 || ! "$2" =~ ^emulator-[0-9]+$ ]]; then
    echo "Usage: $0 <fixture-apk> <disposable-emulator-serial> <adb> <evidence-directory>" >&2
    exit 2
fi

apk="$1"
device=("$3" -s "$2")
evidence="$4"
build_tools="$ANDROID_HOME/build-tools/35.0.0"
package=io.github.mymayankyadav.lemma.a15fixture
component="$package/io.github.mymayankyadav.lemma.theme.fixture.ThemeInstrumentation"

guest() {
    timeout 30 "${device[@]}" shell "$@" | tr -d '\r'
}

[[ $(guest getprop ro.boot.qemu) == 1 ]]
[[ $(guest getprop ro.build.fingerprint) == 'Android/sdk_phone64_x86_64/emu64x:16/BE2A.250530.026.D1/13818094:userdebug/test-keys' ]]
[[ $(guest am get-started-user-state 0) == RUNNING_UNLOCKED ]]
[[ -z $(guest pm list packages "$package") ]]
guest cmd connectivity airplane-mode enable
guest svc wifi disable
[[ $(guest settings get global airplane_mode_on) == 1 ]]
[[ $(guest settings get global wifi_on) == 0 ]]
[[ -z $(guest 'ip route show default; ip -6 route show default') ]]

mkdir -p "$evidence"
built=$(sha256sum "$apk" | cut -d' ' -f1)
expectedPermission="uses-permission: name='$package.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION'"
permissionDump=$("$build_tools/aapt" dump permissions "$apk")
if [[ -n $(printf '%s\n' "$permissionDump" | grep 'uses-permission' | grep -Fvx "$expectedPermission" || true) ]]; then
    printf '%s\n' "$permissionDump" >&2
    exit 1
fi
certificate=$("$build_tools/apksigner" verify --print-certs "$apk")
grep -Fx 'Signer #1 certificate DN: CN=Disposable Lemma A15 fixture' <<< "$certificate"
timeout 120 "${device[@]}" install "$apk"
trap 'timeout 25 "${device[@]}" shell pm uninstall "$package" >/dev/null 2>&1 || true' EXIT
installed_path=$(guest pm path "$package")
[[ "$installed_path" =~ ^package:/data/app/[^[:space:]]+/base\.apk$ ]]
installed=$(guest sha256sum "${installed_path#package:}" | cut -d' ' -f1)
[[ "$installed" == "$built" ]]
printf 'A15 installed APK SHA-256 %s\n' "$installed"
guest input keyevent KEYCODE_WAKEUP
guest wm dismiss-keyguard

timeout 180 "${device[@]}" shell am instrument -w -r "$component" | tr -d '\r' | tee "$evidence/instrumentation.log"
grep -Fx 'INSTRUMENTATION_CODE: -1' "$evidence/instrumentation.log"
grep -Fx 'INSTRUMENTATION_STATUS: stream=A15_PASS' "$evidence/instrumentation.log"
grep -Fx 'INSTRUMENTATION_STATUS: stream=A15_FONTS distinct_metrics=7 monospaced_numbers=true' "$evidence/instrumentation.log"
grep -Fx 'INSTRUMENTATION_STATUS: stream=A15_CONTRAST 12_variants 8_pairs_each' "$evidence/instrumentation.log"
grep -Fx 'INSTRUMENTATION_STATUS: stream=A15_FIXTURE_CONTROLS fresh_auto_warm_system_night mode_family_contrast_recreated reset' "$evidence/instrumentation.log"
grep -Fx 'INSTRUMENTATION_STATUS: stream=A15_APPEARANCE all_palette_variants auto_night explicit_day app_action legacy' "$evidence/instrumentation.log"
for id in warm-paper warm-graphite; do
    grep -Fx "INSTRUMENTATION_STATUS: stream=A15_SCREENSHOT $id page_panel_action_match_core_reference" "$evidence/instrumentation.log"
    timeout 30 "${device[@]}" exec-out "cat /sdcard/Android/data/$package/files/$id.png" > "$evidence/$id.png"
    python3 - "$evidence/$id.png" <<'PY'
import pathlib
import sys
png = pathlib.Path(sys.argv[1]).read_bytes()
assert png.startswith(b"\x89PNG\r\n\x1a\n") and png.endswith(b"IEND\xaeB\x60\x82")
PY
    sha256sum "$evidence/$id.png"
done
