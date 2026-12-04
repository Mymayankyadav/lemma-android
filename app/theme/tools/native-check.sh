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

sdk=$(guest getprop ro.build.version.sdk)
case "$sdk" in
    24) fingerprint='Android/sdk_phone_x86/generic_x86:7.0/NYC/4174735:userdebug/test-keys' ;;
    25) fingerprint='Android/sdk_phone_x86/generic_x86:7.1.1/NYC/4931657:userdebug/test-keys' ;;
    29) fingerprint='Android/sdk_phone_x86/generic_x86:10/QSR1.210820.001/7663313:userdebug/test-keys' ;;
    36) fingerprint='Android/sdk_phone64_x86_64/emu64x:16/BE2A.250530.026.D1/13818094:userdebug/test-keys' ;;
    *) echo "Unsupported disposable emulator API $sdk" >&2; exit 2 ;;
esac
[[ $(guest getprop ro.kernel.qemu) == 1 ]]
[[ $(guest getprop ro.build.fingerprint) == "$fingerprint" ]]
[[ $(guest getprop sys.boot_completed) == 1 ]]
[[ -z $(guest pm list packages "$package") ]]
if (( sdk >= 29 )); then
    [[ $(guest am get-started-user-state 0) == RUNNING_UNLOCKED ]]
    guest cmd connectivity airplane-mode enable
    guest svc wifi disable
else
    guest settings put global airplane_mode_on 1
    # Use the userdebug emulator's privileged shell for the legacy radio commands.
    guest su 0 svc data disable
    guest su 0 svc wifi disable
fi
# These images can retain an IPv6 default route on the virtual modem in airplane mode.
if (( sdk <= 29 )) && guest su 0 ip link show dev radio0 >/dev/null 2>&1; then
    guest su 0 ip link set dev radio0 down
fi
[[ $(guest settings get global airplane_mode_on) == 1 ]]
[[ $(guest settings get global wifi_on) == 0 ]]
routes=$(guest 'ip route show table all && ip -6 route show table all')
if grep -q '^default ' <<< "$routes"; then
    echo 'The disposable emulator still has a default route' >&2
    exit 1
fi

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
[[ "$installed_path" =~ ^package:/data/app/[[:alnum:]_./~=-]+/base\.apk$ ]]
installed=$(timeout 30 "${device[@]}" exec-out cat "${installed_path#package:}" | sha256sum | cut -d' ' -f1)
[[ "$installed" == "$built" ]]
printf 'A15 installed APK SHA-256 %s\n' "$installed"
guest input keyevent KEYCODE_WAKEUP
if (( sdk >= 29 )); then
    guest wm dismiss-keyguard
else
    guest input keyevent KEYCODE_MENU
fi

run_phase() {
    local phase="$1" log="$evidence/$1.log"
    timeout 180 "${device[@]}" shell am instrument -w -r -e phase "$phase" "$component" |
        tr -d '\r' | tee "$log"
    grep -Fx 'INSTRUMENTATION_CODE: -1' "$log"
    grep -Ex "INSTRUMENTATION_STATUS: stream=A15_PASS phase=$phase pid=[0-9]+" "$log"
}

run_phase full
grep -Fx 'INSTRUMENTATION_STATUS: stream=A15_FONTS distinct_metrics=7 monospaced_numbers=true' "$evidence/full.log"
grep -Fx 'INSTRUMENTATION_STATUS: stream=A15_CONTRAST 12_variants 9_pairs_each' "$evidence/full.log"
grep -Fx 'INSTRUMENTATION_STATUS: stream=A15_ACTION_FOCUS keyboard_outline_and_surface_gap' "$evidence/full.log"
grep -Fx 'INSTRUMENTATION_STATUS: stream=A15_FIXTURE_CONTROLS fresh_auto_warm mode_family_contrast_recreated reset' "$evidence/full.log"
grep -Fx 'INSTRUMENTATION_STATUS: stream=A15_APPEARANCE all_palette_variants app_preferences legacy' "$evidence/full.log"
if (( sdk >= 29 )); then
    grep -Fx 'INSTRUMENTATION_STATUS: stream=A15_SYSTEM live_day_night_all_families explicit_day' "$evidence/full.log"
else
    grep -Fx 'INSTRUMENTATION_STATUS: stream=A15_SYSTEM auto_uses_device_configuration' "$evidence/full.log"
fi
for id in warm-paper warm-graphite; do
    grep -Fx "INSTRUMENTATION_STATUS: stream=A15_SCREENSHOT $id page_panel_action_match_core_reference" "$evidence/full.log"
    timeout 30 "${device[@]}" exec-out "cat /sdcard/Android/data/$package/files/$id.png" > "$evidence/$id.png"
    python3 - "$evidence/$id.png" <<'PY'
import pathlib
import sys
png = pathlib.Path(sys.argv[1]).read_bytes()
assert png.startswith(b"\x89PNG\r\n\x1a\n") and png.endswith(b"IEND\xaeB\x60\x82")
PY
    sha256sum "$evidence/$id.png"
done

for phase in reopen reset; do
    guest am force-stop "$package"
    run_phase "$phase"
done
process_count=$(sed -nE 's/^INSTRUMENTATION_STATUS: stream=A15_PASS phase=[a-z]+ pid=([0-9]+)$/\1/p' \
    "$evidence/full.log" "$evidence/reopen.log" "$evidence/reset.log" | sort -u | wc -l)
[[ "$process_count" == 3 ]]
printf 'A15_RESTART api=%s persisted_mode_family_contrast reset_persisted processes=%s\n' "$sdk" "$process_count"
