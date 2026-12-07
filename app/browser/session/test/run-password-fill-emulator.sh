#!/usr/bin/env bash
set -euo pipefail

if [[ $# -lt 1 || $# -gt 2 || ( $# == 2 && $2 != --picker ) ]]; then
    echo "Usage: $0 <APK from :browser-host:assembleCanaryDebugAndroidTest> [--picker]" >&2
    exit 2
fi

adb=${ADB:-adb}
package=io.github.mymayankyadav.lemma.browser.test
runner=io.github.mymayankyadav.lemma.browser.session.fixture.PasswordFillInstrumentation
default_runner=io.github.mymayankyadav.lemma.browser.BrowserEntryInstrumentation
component=$package/$runner

if [[ ${2:-} == --picker && ! $("$adb" get-serialno) =~ ^emulator-[0-9]+$ ]]; then
    echo 'The temporary Autofill service requires a disposable Android emulator' >&2
    exit 2
fi

"$adb" install -r -t "$1"
registered=$("$adb" shell pm list instrumentation "$package" | tr -d '\r')
if ! grep -Fxq "instrumentation:$package/$default_runner (target=$package)" <<< "$registered" ||
   ! grep -Fxq "instrumentation:$component (target=$package)" <<< "$registered"; then
    echo "Expected both browser instrumentation runners to target the Canary test APK" >&2
    exit 1
fi
if [[ ${2:-} == --picker ]]; then
    "$adb" shell wm dismiss-keyguard
fi

result=$("$adb" shell am instrument -w -r "$component" | tr -d '\r')
printf '%s\n' "$result"
grep -Fq 'A19_PASSWORD_MANAGER_UNAVAILABLE_AND_STALE_TARGET_PASS' <<< "$result"
grep -Fxq 'INSTRUMENTATION_CODE: -1' <<< "$result"

if [[ ${2:-} == --picker ]]; then
    android_user=$("$adb" shell am get-current-user | tr -d '\r')
    [[ $android_user =~ ^[0-9]+$ ]]
    service=$package/io.github.mymayankyadav.lemma.browser.session.fixture.FixturePasswordVault
    previous=$("$adb" shell settings --user "$android_user" get secure autofill_service | tr -d '\r')
    restore_autofill() {
        if [[ $previous == null ]]; then
            "$adb" shell settings --user "$android_user" delete secure autofill_service
        else
            escaped=${previous//\'/\'\\\'\'}
            "$adb" shell "settings --user $android_user put secure autofill_service '$escaped'"
        fi
    }
    trap restore_autofill EXIT
    "$adb" shell settings --user "$android_user" put secure autofill_service "$service"
    result=$("$adb" shell am instrument -w -r -e mode picker "$component" | tr -d '\r')
    printf '%s\n' "$result"
    grep -Fq 'A19_PASSWORD_PICKER_PASS' <<< "$result"
    grep -Fxq 'INSTRUMENTATION_CODE: -1' <<< "$result"
fi
