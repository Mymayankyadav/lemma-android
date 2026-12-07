#!/usr/bin/env bash
set -euo pipefail

if [[ $# != 1 ]]; then
    echo "Usage: $0 <APK from :browser-host:assembleCanaryDebugAndroidTest>" >&2
    exit 2
fi

adb=${ADB:-adb}
package=io.github.mymayankyadav.lemma.browser.test
runner=io.github.mymayankyadav.lemma.browser.session.fixture.PasswordFillInstrumentation
default_runner=io.github.mymayankyadav.lemma.browser.BrowserEntryInstrumentation
component=$package/$runner

"$adb" install -r -t "$1"
registered=$("$adb" shell pm list instrumentation "$package" | tr -d '\r')
if ! grep -Fxq "instrumentation:$package/$default_runner (target=$package)" <<< "$registered" ||
   ! grep -Fxq "instrumentation:$component (target=$package)" <<< "$registered"; then
    echo "Expected both browser instrumentation runners to target the Canary test APK" >&2
    exit 1
fi

result=$("$adb" shell am instrument -w -r "$component" | tr -d '\r')
printf '%s\n' "$result"
grep -Fq 'A19_PASSWORD_MANAGER_UNAVAILABLE_AND_STALE_TARGET_PASS' <<< "$result"
grep -Fxq 'INSTRUMENTATION_CODE: -1' <<< "$result"
