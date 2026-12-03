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

live_package_activities() {
  # Activity-stack entries and pending stops/finishes carry these labels. Orientation history can still name a retired activity.
  awk -v component="$package/" '
    /^ACTIVITY MANAGER ACTIVITIES \(dumpsys activity activities\)[[:space:]]*$/ { header = 1 }
    /^Display #[0-9]+ \(activities from top to bottom\):[[:space:]]*$/ { display = 1 }
    /^[[:space:]]*(\*[[:space:]]+)?((Hist|Fin|Stop)[[:space:]]+#[0-9]+:|Resumed:)/ {
      if ($0 !~ /ActivityRecord[{]-?[0-9]+ u[0-9]+ [^[:space:]\/{}]+\/[^[:space:]{}]+ t-?[0-9]+[[:space:]}]/) {
        malformed = 1
        next
      }
      records++
      if (index($0, " " component)) print
    }
    END { if (!header || !display || !records || malformed) exit 1 }
  '
}

canary_process_state() {
  awk '
    /^[[:space:]]*$/ { next }
    /^PIDOF_STATUS=[01]$/ && !status { status = $0; next }
    !status && /^[[:space:]]*[1-9][0-9]*([[:space:]]+[1-9][0-9]*)*[[:space:]]*$/ { pids += NF; next }
    { malformed = 1 }
    END {
      if (malformed) exit 1
      if (status == "PIDOF_STATUS=1" && pids == 0) print "stopped"
      else if (status == "PIDOF_STATUS=0" && pids > 0) print "running"
      else exit 1
    }
  '
}

# Confirm the installed packages have no process or live task before instrumentation starts again.
settle_package() {
  local check activities processes settled=0
  guest am force-stop "$package" || return 1
  [[ $(guest pm path "$package") == package:* ]] || return 1
  [[ $(guest pm path "$package.test") == package:* ]] || return 1
  for ((check=0; check<20; check++)); do
    if processes=$(guest "pidof '$package' '$package.test'; printf '\\nPIDOF_STATUS=%s\\n' \$?" | canary_process_state) \
      && [[ "$processes" == stopped ]] \
      && activities=$(guest dumpsys activity activities | live_package_activities) \
      && [[ -z "$activities" ]]; then
      settled=$((settled + 1))
      if (( settled == 2 )); then return 0; fi
    else
      settled=0
    fi
    sleep 0.25
  done
  return 1
}

instrumentation_diagnostics() {
  printf 'Disposable launcher or instrumentation failure while running %s\n' "$1" >&2
  guest dumpsys activity activities | grep -F "$package" || true
  guest dumpsys activity processes | grep -F "$package" || true
  guest logcat -d -t 200 -s ActivityManager AndroidRuntime | grep -F "$package" || true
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
restore_created=false
restore=/sdcard/Download/LemmaPadRestoreFixture
restore_inputs=
restore_files=(malformed.json unknown-shape.json invalid-utf8.json oversize.json)
cleanup() {
  if "$display_changed"; then
    guest wm size "$original_size" >/dev/null || true
    guest wm density "$original_density" >/dev/null || true
  fi
  if "$fixture_created"; then
    guest "rmdir '$fixture/lemma-pad.html' 2>/dev/null || true; rm -f '$fixture/lemma-pad.json' '$fixture/lemma-pad.html' '$fixture/lemma-pad.html.original' '$fixture/lemma-stale.json'; rmdir '$fixture'" >/dev/null || true
  fi
  if "$restore_created"; then
    for file in "${restore_files[@]}" lemma-pad.json lemma-pad.json.parked; do
      guest rm -f "$restore/$file" >/dev/null || true
    done
    guest rmdir "$restore" >/dev/null || true
  fi
  if [[ -n "$restore_inputs" ]]; then
    for file in "${restore_files[@]}"; do rm -f -- "$restore_inputs/$file"; done
    rmdir -- "$restore_inputs"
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
grep -Ex 'INSTRUMENTATION_STATUS: stream=PAD_SAVE_TASK_RETIRED task=[0-9]+' "$output/pad-save-instrumentation.log"
for assertion in \
  'PAD_SAVE system_create_document exact_utf8 json_core_roundtrip inert_html synthetic_notes_ink' \
  'PAD_SAVE_CANCEL real_picker_cancel no_success no_new_file repeated_request_refused' \
  'PAD_SAVE_ERROR authorized_local_open_failed no_success draft_preserved' \
  'PAD_SAVE_COMMIT retired_before_write_zero_bytes retired_after_write_keeps_bytes_no_receipt' \
  'PAD_SAVE_DENIAL wrong_route stale_generation observed_csp_frame_denial native_frame_guard bad_format bad_payload oversized invalid_destination' \
  'PAD_SAVE_LIFECYCLE picker_return_after_navigation payload_discarded'; do
  grep -Fx "INSTRUMENTATION_STATUS: stream=$assertion" "$output/pad-save-instrumentation.log"
done

# The independent clean-data cases run before restore setup so a restore failure still retains all five workflow results.
workflow_status=0
for flow in study calendar inbox money quick; do
  if [[ $(guest pm clear "$package") != Success ]] || ! settle_package; then
    instrumentation_diagnostics "workflow-$flow setup"
    workflow_status=1
    continue
  fi
  log="$output/native-workflow-$flow.log"
  if timeout 240 "${device[@]}" shell am instrument -w -r -e scenario "workflow-$flow" "$component" \
       | tr -d '\r' | tee "$log"; then
    if grep -Fx 'INSTRUMENTATION_CODE: -1' "$log" \
      && grep -Fx 'APPEARANCE_PASS' "$log" \
      && grep -Fx "INSTRUMENTATION_STATUS: stream=NATIVE_WORKFLOW_PASS $flow" "$log"; then
      continue
    fi
  fi
  instrumentation_diagnostics "workflow-$flow"
  workflow_status=1
done

if [[ $(guest pm clear "$package") != Success ]] || ! settle_package; then
  instrumentation_diagnostics pad-restore-setup
  exit 1
fi
guest mkdir "$restore"
restore_created=true
restore_inputs=$(mktemp -d)
python3 - "$restore_inputs" <<'PY'
import json
from pathlib import Path
import sys

root = Path(sys.argv[1])
valid = {"format": "lemma-pad", "version": 1,
         "notes": {"text": "X", "start": 1, "end": 1, "direction": "none"},
         "ink": {"width": 640, "height": 400, "strokes": []}}
raw = json.dumps(valid).encode("ascii")
(root / "malformed.json").write_bytes(b'{"format":')
(root / "unknown-shape.json").write_bytes(json.dumps({**valid, "ownerId": "synthetic"}).encode("ascii"))
(root / "invalid-utf8.json").write_bytes(raw.replace(b'"X"', b'"\xff"'))
(root / "oversize.json").write_bytes(raw.ljust(1_000_001, b" "))
PY
for file in "${restore_files[@]}"; do
  timeout 25 "${device[@]}" push "$restore_inputs/$file" "$restore/$file"
done
if ! timeout 240 "${device[@]}" shell am instrument -w -r -e scenario pad-restore "$component" \
    | tr -d '\r' | tee "$output/pad-restore-instrumentation.log" \
  || ! grep -Fx 'INSTRUMENTATION_CODE: -1' "$output/pad-restore-instrumentation.log" \
  || ! grep -Fx 'APPEARANCE_PASS' "$output/pad-restore-instrumentation.log"; then
  instrumentation_diagnostics pad-restore
  exit 1
fi
for assertion in \
  'PAD_RESTORE_KEEP real_export_real_open preview_unchanged keep_unchanged saved_unchanged' \
  'PAD_RESTORE_REPLACE working_copy_only saved_revision_unchanged_until_save' \
  'PAD_RESTORE_DENIAL malformed unknown_fields oversized invalid_utf8 inaccessible single_document' \
  'PAD_RESTORE_CANCEL real_picker_closed one_cancel_one_refusal draft_unchanged' \
  'PAD_RESTORE_BOUNDARY generic_web_file_chooser_closed page_uri_refused' \
  'PAD_RESTORE_LIFECYCLE result_after_route_retirement no_receipt no_preview'; do
  grep -Fx "INSTRUMENTATION_STATUS: stream=$assertion" "$output/pad-restore-instrumentation.log"
done

if ! settle_package \
  || ! timeout 120 "${device[@]}" shell am instrument -w -r -e scenario pad-restore-reopen "$component" \
    | tr -d '\r' | tee "$output/pad-restore-reopen.log" \
  || ! grep -Fx 'INSTRUMENTATION_CODE: -1' "$output/pad-restore-reopen.log" \
  || ! grep -Fx 'APPEARANCE_PASS' "$output/pad-restore-reopen.log"; then
  instrumentation_diagnostics pad-restore-reopen
  exit 1
fi
grep -Fx 'INSTRUMENTATION_STATUS: stream=PAD_RESTORE_REOPEN explicit_save cold_reopen exact_text_ink previous_revision other_checkpoint_unchanged' "$output/pad-restore-reopen.log"

exit "$workflow_status"
