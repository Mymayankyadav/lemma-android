#!/usr/bin/env bash
# Runs the real Keystore/authentication checks on a pinned disposable API 30 or 36 AVD.
set -euo pipefail

: "${ANDROID_HOME:?Set ANDROID_HOME to an Android SDK with platform and build tools 36}"
: "${JAVA_HOME:?Set JAVA_HOME to a JDK with Java 17 support}"
if [[ $# != 2 || $1 != emulator-* ]]; then
    echo "Usage: $0 <disposable-a5-emulator-serial> <empty-output-directory>" >&2
    exit 2
fi

test_root="$(cd "$(dirname "$0")" && pwd)"
serial="$1"
mkdir -p "$2"
output="$(cd "$2" && pwd)"
if [[ -n "$(find "$output" -mindepth 1 -maxdepth 1 -print -quit)" ]]; then
    echo "Use an empty output directory" >&2
    exit 2
fi
device=("$ANDROID_HOME/platform-tools/adb" -s "$serial")
package=io.github.mymayankyadav.lemma.a5fixture
component="$package/io.github.mymayankyadav.lemma.gateway.keys.KeyInstrumentation"
# This credential belongs only to the disposable test AVD, never to a user's phone.
fixture_pin=7264
pin_attempted=false
installed=false
prompt_pid=

guest() {
    timeout 30 "${device[@]}" shell "$@" | tr -d '\r'
}
owned_emulator() {
    local name api fingerprint
    name="$(timeout 15 "${device[@]}" emu avd name | tr -d '\r' | sed -n '1p')"
    [[ "$name" == a5-* ]] || return 1
    api="$(guest getprop ro.build.version.sdk)"
    fingerprint="$(guest getprop ro.build.fingerprint)"
    case "$api:$fingerprint" in
        '30:Android/sdk_phone_x86_64/generic_x86_64:11/RSR1.210722.013.A2/10067904:userdebug/test-keys')
            [[ "$(guest getprop ro.kernel.qemu)" == 1 ]] ;;
        '36:Android/sdk_phone64_x86_64/emu64x:16/BE2A.250530.026.D1/13818094:userdebug/test-keys')
            [[ "$(guest getprop ro.boot.qemu)" == 1 ]] ;;
        *) return 1 ;;
    esac
}
cleanup() {
    local result=$?
    trap - EXIT
    if [[ -n "$prompt_pid" ]]; then kill "$prompt_pid" 2>/dev/null || true; fi
    if owned_emulator; then
        if "$pin_attempted"; then
            timeout 30 "${device[@]}" shell locksettings clear --old "$fixture_pin" >/dev/null 2>&1 || true
        fi
        timeout 15 "${device[@]}" shell rm -f /data/local/tmp/a5-credential.xml >/dev/null 2>&1 || true
        if "$installed"; then timeout 30 "${device[@]}" uninstall "$package" >/dev/null 2>&1 || true; fi
    fi
    exit "$result"
}

owned_emulator || { echo "Use a pinned disposable API 30 or 36 AOSP emulator named a5-*" >&2; exit 2; }
guest getprop ro.build.fingerprint | tee "$output/android.txt"
[[ "$(guest am get-started-user-state 0)" == RUNNING_UNLOCKED ]]
test -z "$(guest pm list packages "$package")"
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
guest cmd connectivity airplane-mode enable
guest svc wifi disable
test "$(guest settings get global airplane_mode_on)" = 1
test "$(guest settings get global wifi_on)" = 0
# API 30's ip ignores the destination filter, so inspect the returned routes explicitly.
routes="$(guest 'ip route show && ip -6 route show')"
printf '%s\n' "$routes" > "$output/routes.txt"
test -z "$(printf '%s\n' "$routes" | awk '$1 == "default" || $2 == "default" || $1 == "0.0.0.0/0" || $1 == "::/0"')"

"$test_root/build-fixture.sh" "$output/apk" > "$output/build.log" 2>&1
apk="$output/apk/a5-fixture.apk"
apk_digest="$(sha256sum "$apk" | cut -d' ' -f1)"
printf 'A5_APK_SHA256 %s\n' "$apk_digest" | tee "$output/apk.sha256"
permissions="$("$ANDROID_HOME/build-tools/36.0.0/aapt2" dump permissions "$apk")"
expected="$(printf '%s\n' "package: $package" "uses-permission: name='android.permission.USE_BIOMETRIC'")"
test "$permissions" = "$expected"
timeout 90 "${device[@]}" install "$apk"
installed=true
installed_path="$(guest pm path "$package")"
[[ "$installed_path" =~ ^package:/data/app/[^[:space:]]+/base\.apk$ ]]
test "$(guest sha256sum "${installed_path#package:}" | cut -d' ' -f1)" = "$apk_digest"

instrument() {
    timeout 180 "${device[@]}" shell am instrument -w -r -e mode "$1" "$component" | tr -d '\r'
}
verify_case() {
    cat "$output/$1.log"
    test "$2" -eq 0
    "$test_root/verify-vector.py" --mode "$1" "$output/$1.log"
}
run_case() {
    local result=0
    instrument "$1" > "$output/$1.log" || result=$?
    verify_case "$1" "$result"
}

run_case no-lock
grep -F 'A5_RULES_REFUSED no_lock' "$output/no-lock.log"
owned_emulator
guest wm dismiss-keyguard
pin_attempted=true
test "$(guest locksettings set-pin "$fixture_pin")" = "Pin set to '$fixture_pin'"
run_case secured
grep -F 'A5_RULES_POLICY per_use=true' "$output/secured.log"
grep -F 'A5_KEYSTORE_REFUSED without_prompt' "$output/secured.log"
grep -F 'A5_RULES_REFUSED cancelled' "$output/secured.log"

credential_field() {
    guest rm -f /data/local/tmp/a5-credential.xml &&
        guest uiautomator dump --compressed /data/local/tmp/a5-credential.xml >/dev/null 2>&1 &&
        guest cat /data/local/tmp/a5-credential.xml | python3 -c '
import sys
from xml.etree import ElementTree
try:
    root = ElementTree.parse(sys.stdin)
except ElementTree.ParseError:
    raise SystemExit(1)
field = any(
    node.get("package") == "com.android.systemui"
    and node.get("resource-id") == "com.android.systemui:id/lockPassword"
    and node.get("enabled") == "true"
    and node.get("password") == "true"
    for node in root.iter("node")
)
raise SystemExit(0 if field else 1)
'
}

instrument prompt > "$output/prompt.log" &
prompt_pid=$!
prompt_seen=false
deadline=$((SECONDS + 85))
while kill -0 "$prompt_pid" 2>/dev/null && (( SECONDS < deadline )); do
    focus="$(guest 'dumpsys window displays | grep -m 1 mCurrentFocus=' 2>/dev/null || true)"
    if [[ "$focus" == *BiometricPrompt* ]] && credential_field; then
        printf 'A5_SYSTEM_CREDENTIAL_SCREEN %s\n' "$focus" | tee "$output/prompt-screen.log"
        guest input text "$fixture_pin"
        guest input keyevent KEYCODE_ENTER
        prompt_seen=true
        break
    fi
    sleep 2
done
prompt_result=0
wait "$prompt_pid" || prompt_result=$?
prompt_pid=
verify_case prompt "$prompt_result"
"$prompt_seen"
grep -F 'A5_KEYSTORE_REFUSED after_success_new_operation' "$output/prompt.log"
owned_emulator
test "$(guest locksettings clear --old "$fixture_pin")" = 'Lock credential cleared'
pin_attempted=false
run_case after-clear
grep -F 'A5_RULES_REFUSED after_lock_clear' "$output/after-clear.log"
printf 'A5_NATIVE_PASS no-lock secured prompt after-clear\n'
