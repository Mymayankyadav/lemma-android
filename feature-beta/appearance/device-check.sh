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
trap 'timeout 25 "${device[@]}" shell pm uninstall "$package.test" >/dev/null 2>&1 || true
      timeout 25 "${device[@]}" shell pm uninstall "$package" >/dev/null 2>&1 || true' EXIT
timeout 120 "${device[@]}" install -t "$output/Lemma-Appearance-Canary-Test.apk"
installed=$(guest pm path "$package")
[[ "$installed" =~ ^package:/data/app/[^[:space:]]+/base\.apk$ ]]
actual=$(guest sha256sum "${installed#package:}" | cut -d' ' -f1)
[[ "$actual" == "$(sha256sum "$output/Lemma-Appearance-Canary.apk" | cut -d' ' -f1)" ]]
printf 'Installed appearance APK %s on %s\n' "$actual" "$(guest getprop ro.product.cpu.abi)"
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
