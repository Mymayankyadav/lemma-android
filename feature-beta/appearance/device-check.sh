#!/usr/bin/env bash
set -euo pipefail
if [[ $# != 3 || ! "$2" =~ ^emulator-[0-9]+$ ]]; then
  printf 'Usage: %s BUILD_DIRECTORY DISPOSABLE_EMULATOR_SERIAL ADB\n' "$0" >&2
  exit 2
fi
output=$(cd "$1" && pwd)
device=("$3" -s "$2")
package=io.github.mymayankyadav.lemma.canary.preflight
component="$package.test/io.github.mymayankyadav.lemma.canary.AppearanceInstrumentation"
guest() {
  timeout 25 "${device[@]}" shell "$@" | tr -d '\r'
}

[[ $(guest getprop ro.boot.qemu) == 1 ]]
[[ $(guest getprop ro.build.version.sdk) == 36 ]]
[[ $(guest am get-started-user-state 0) == RUNNING_UNLOCKED ]]
[[ -z $(guest pm list packages "$package") ]]
guest cmd connectivity airplane-mode enable
guest svc wifi disable
guest svc data disable
[[ $(guest settings get global airplane_mode_on) == 1 ]]
[[ $(guest settings get global wifi_on) == 0 ]]
[[ -z $(guest 'ip route show default; ip -6 route show default') ]]
guest input keyevent KEYCODE_WAKEUP
guest wm dismiss-keyguard

(cd "$output" && sha256sum -c SHA256SUMS)
timeout 120 "${device[@]}" install "$output/Lemma-Appearance-Canary.apk"
display_changed=false
fixture_created=false
fixture=/sdcard/Download/LemmaPadSaveAsFixture
cleanup() {
  if "$display_changed"; then
    guest wm size "$original_size" >/dev/null || true
    guest wm density "$original_density" >/dev/null || true
  fi
  if "$fixture_created"; then
    guest "rmdir '$fixture/lemma-pad.html' 2>/dev/null || true; rm -f '$fixture/lemma-pad.json' '$fixture/lemma-pad.html' '$fixture/lemma-pad.html.original' '$fixture/lemma-stale.json'; rmdir '$fixture'" >/dev/null || true
  fi
  timeout 25 "${device[@]}" shell pm uninstall "$package.test" >/dev/null 2>&1 || true
  timeout 25 "${device[@]}" shell pm uninstall "$package" >/dev/null 2>&1 || true
}
trap cleanup EXIT
timeout 120 "${device[@]}" install -t "$output/Lemma-Appearance-Canary-Test.apk"
installed=$(guest pm path "$package")
[[ "$installed" =~ ^package:/data/app/[^[:space:]]+/base\.apk$ ]]
actual=$(guest sha256sum "${installed#package:}" | cut -d' ' -f1)
[[ "$actual" == "$(sha256sum "$output/Lemma-Appearance-Canary.apk" | cut -d' ' -f1)" ]]
printf 'Installed appearance APK %s on %s\n' "$actual" "$(guest getprop ro.product.cpu.abi)"
timeout 120 "${device[@]}" shell am instrument -w -r -e scenario pad-chooser-probe "$component" \
  | tr -d '\r' | tee "$output/pad-chooser-probe.log"
grep -Fx 'INSTRUMENTATION_CODE: -1' "$output/pad-chooser-probe.log"
grep -E '^INSTRUMENTATION_STATUS: stream=PAD_RESTORE_INHERITED action=android.intent.action.(GET_CONTENT|OPEN_DOCUMENT) local_only=false pinned_picker=false fixture_cancelled=true$' "$output/pad-chooser-probe.log"
python3 "$(dirname "$0")/../tests/device-smoke.py" "$output/Lemma-Appearance-Canary.apk" "$2" --adb "$3" --appearance
[[ $(guest pm clear "$package") == Success ]]
timeout 240 "${device[@]}" shell am instrument -w -r "$component" \
  | tr -d '\r' | tee "$output/appearance-instrumentation.log"

grep -Fx 'INSTRUMENTATION_CODE: -1' "$output/appearance-instrumentation.log"
grep -Fx 'APPEARANCE_PASS' "$output/appearance-instrumentation.log"
for assertion in \
  'APPEARANCE_LAUNCHER fresh_auto_warm_night settings_to_native explicit_modes recreation_restore' \
  'APPEARANCE_PALETTES four_auto_families six_palettes twelve_variants 96_contrast_pairs' \
  'APPEARANCE_FONTS seven_distinct_faces' \
  'APPEARANCE_DENIAL malformed oversized unknown wrong_route foreign_origin foreign_frame stale_generation unavailable'; do
  grep -Fx "INSTRUMENTATION_STATUS: stream=$assertion" "$output/appearance-instrumentation.log"
done

for palette in warm-paper warm-graphite; do
  grep -Fx "INSTRUMENTATION_STATUS: stream=APPEARANCE_SCREENSHOT $palette page_panel_action_match" \
    "$output/appearance-instrumentation.log"
  timeout 25 "${device[@]}" exec-out "cat /sdcard/Android/data/$package/files/$palette.png" > "$output/$palette.png"
  python3 - "$output/$palette.png" <<'PY'
from pathlib import Path
import sys

data = Path(sys.argv[1]).read_bytes()
assert data.startswith(b"\x89PNG\r\n\x1a\n") and data.endswith(b"IEND\xaeB\x60\x82")
PY
  sha256sum "$output/$palette.png"
done

[[ $(guest pm clear "$package") == Success ]]
original_size=$(guest wm size | sed -n 's/^Override size: \([0-9]*x[0-9]*\)$/\1/p')
original_density=$(guest wm density | sed -n 's/^Override density: \([0-9]*\)$/\1/p')
original_size="${original_size:-reset}"
original_density="${original_density:-reset}"
display_changed=true
guest wm size 1200x1280
guest wm density 160
timeout 240 "${device[@]}" shell am instrument -w -r -e scenario split-touch "$component" \
  | tr -d '\r' | tee "$output/appearance-split-touch.log"
grep -Fx 'INSTRUMENTATION_CODE: -1' "$output/appearance-split-touch.log"
grep -Fx 'APPEARANCE_PASS' "$output/appearance-split-touch.log"
for assertion in \
  'APPEARANCE_SPLIT bare_settings_link canonical_preview bare_route_denied' \
  'APPEARANCE_TOUCH warm_graphite trusted_touch persisted_night_warm native_warm_graphite' \
  'APPEARANCE_TOUCH auto trusted_touch persisted_auto_warm native_follows_system'; do
  grep -Fx "INSTRUMENTATION_STATUS: stream=$assertion" "$output/appearance-split-touch.log"
done

guest wm size "$original_size"
guest wm density "$original_density"
display_changed=false
[[ $(guest pm clear "$package") == Success ]]
[[ $(guest "test ! -e '$fixture' && mkdir '$fixture' && echo created") == created ]]
fixture_created=true
timeout 240 "${device[@]}" shell am instrument -w -r -e scenario pad-save "$component" \
  | tr -d '\r' | tee "$output/pad-save-instrumentation.log"
grep -Fx 'INSTRUMENTATION_CODE: -1' "$output/pad-save-instrumentation.log"
grep -Fx 'APPEARANCE_PASS' "$output/pad-save-instrumentation.log"
for assertion in \
  'PAD_SAVE system_create_document exact_utf8 json_core_roundtrip inert_html synthetic_notes_ink' \
  'PAD_SAVE_CANCEL real_picker_cancel no_success no_new_file repeated_request_refused' \
  'PAD_SAVE_ERROR authorized_local_open_failed no_success draft_preserved' \
  'PAD_SAVE_COMMIT retired_before_write_zero_bytes retired_after_write_keeps_bytes_no_receipt' \
  'PAD_SAVE_DENIAL wrong_route stale_generation observed_csp_frame_denial native_frame_guard bad_format bad_payload oversized invalid_destination' \
  'PAD_SAVE_LIFECYCLE picker_return_after_navigation payload_discarded'; do
  grep -Fx "INSTRUMENTATION_STATUS: stream=$assertion" "$output/pad-save-instrumentation.log"
done
