#!/usr/bin/env bash
set -euo pipefail

serial=${1:?Supply a disposable Google Play emulator serial}
[[ $serial =~ ^emulator-[0-9]+$ ]] || { echo 'Use an Android emulator serial' >&2; exit 2; }
here=$(cd -- "$(dirname -- "$0")" && pwd)
root=$(git -C "$here" rev-parse --show-toplevel)
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:?Set ANDROID_HOME or ANDROID_SDK_ROOT}}
adb=("$sdk/platform-tools/adb" -s "$serial")
fixture="$here/sms-fixture"
package=io.github.mymayankyadav.lemma.browser.securefill.fixture
log=$(mktemp)
instrumentation=''
trap 'if [[ -n $instrumentation ]]; then kill "$instrumentation" 2>/dev/null || true; fi; rm -f -- "$log"' EXIT

"${adb[@]}" shell pm path com.google.android.gms | grep -q '^package:'
bash "$root/android/gradlew" -p "$fixture" :assembleDebug
"${adb[@]}" install -r "$fixture/build/outputs/apk/debug/a19-sms-fixture-debug.apk"
"${adb[@]}" shell wm dismiss-keyguard

for mode in allow deny stop; do
  "${adb[@]}" shell am instrument -w -r -e mode "$mode" "$package/.SmsConsentInstrumentation" >"$log" 2>&1 &
  instrumentation=$!
  deadline=$((SECONDS + 15))
  until grep -q A19_SMS_WAITING "$log"; do
    if ! kill -0 "$instrumentation" 2>/dev/null || (( SECONDS >= deadline )); then
      cat "$log"
      exit 1
    fi
    sleep 0.2
  done
  # Give the Play services binder time to acknowledge the listen request before injecting the SMS.
  sleep 2
  "${adb[@]}" emu sms send 5551234567 'Lemma fixture verification code 048215. Order #902847.'
  wait "$instrumentation"
  instrumentation=''
  cat "$log"
  grep -q "A19_SMS_CONSENT_PASS $mode" "$log"
  grep -q 'INSTRUMENTATION_CODE: -1' "$log"
done
