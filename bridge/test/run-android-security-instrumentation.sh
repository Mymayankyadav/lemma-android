#!/usr/bin/env bash
set -euo pipefail

fixture_package=io.github.mymayankyadav.lemma.a16fixture
test_package=$fixture_package.test
runner=io.github.mymayankyadav.lemma.SecureWindowInstrumentation
device=()
installed_packages=()

if [[ $# == 1 && $1 == --compile-only ]]; then
    compile_only=true
elif [[ $# == 2 && $1 == --device ]]; then
    compile_only=false
    sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
    adb=adb
    if [[ -n $sdk && -x $sdk/platform-tools/adb ]]; then adb=$sdk/platform-tools/adb; fi
    device=("$adb" -s "$2")
    if [[ $(timeout 30 "${device[@]}" get-state) != device ]]; then
        echo "Android device $2 is unavailable" >&2
        exit 1
    fi
    packages=$(timeout 30 "${device[@]}" shell pm list packages "$fixture_package" | tr -d '\r')
    if grep -Fxq -e "package:$fixture_package" -e "package:$test_package" <<< "$packages"; then
        echo "A16 fixture is already installed on $2" >&2
        exit 1
    fi
else
    echo "Usage: bash $0 --compile-only | --device SERIAL" >&2
    exit 2
fi

fixture_root=$(cd "$(dirname "$0")" && pwd)
checkout=$(git -C "$fixture_root" rev-parse --show-toplevel)
stage=$(mktemp -d)
cleanup() {
    for package in "${installed_packages[@]}"; do
        if ! timeout 30 "${device[@]}" uninstall "$package" >/dev/null; then
            echo "Could not remove A16 fixture package $package" >&2
        fi
    done
    rm -rf -- "$stage"
}
trap cleanup EXIT

git -C "$checkout" archive HEAD android app/browser capacitor.config.json package.json package-lock.json | tar -xf - -C "$stage"
cd "$stage"
npm ci

# The real activity needs only a local page. The disposable debug build uses fixture assets and opt-in resources.
node --input-type=module <<'JS'
import {readFileSync, writeFileSync} from 'node:fs';
import {readLock} from './android/buildSrc/lemma-artifacts.mjs';

const path = 'android/artifacts.lock';
const lock = readLock(readFileSync(path, 'utf8'));
writeFileSync(path, JSON.stringify({...lock, release: null}, null, 2) + '\n');
JS
mkdir -p dist-android/lemma android/app/src/debug/res/values
cat > dist-android/index.html <<'HTML'
<!doctype html><html lang="en"><head><meta charset="utf-8"><title>A16 test fixture</title></head><body></body></html>
HTML
cp dist-android/index.html dist-android/lemma/index.html
cat > android/app/src/debug/res/values/a16-fixture.xml <<'XML'
<?xml version="1.0" encoding="utf-8"?>
<resources>
    <bool name="lemma_life_enabled">true</bool>
</resources>
XML
./node_modules/.bin/cap sync android

cd android
./gradlew --no-daemon --console=plain --init-script "$fixture_root/android-security-instrumentation.init.gradle" \
    :app:assembleCommunityDebug :app:assembleCommunityDebugAndroidTest

app_outputs=app/build/outputs/apk/community/debug
test_outputs=app/build/outputs/apk/androidTest/community/debug
node --input-type=module - "$app_outputs" "$fixture_package" "$test_outputs" "$test_package" <<'JS'
import {readFileSync} from 'node:fs';

const [appDirectory, appId, testDirectory, testId] = process.argv.slice(2);
for (const [directory, expectedId] of [[appDirectory, appId], [testDirectory, testId]]) {
    const {applicationId} = JSON.parse(readFileSync(`${directory}/output-metadata.json`, 'utf8'));
    if (applicationId !== expectedId) throw new Error(`Expected fixture application ID ${expectedId}, got ${applicationId}`);
}
JS
if [[ $compile_only == true ]]; then exit 0; fi

timeout 120 "${device[@]}" install -t "$app_outputs/app-community-debug.apk"
installed_packages+=("$fixture_package")
timeout 120 "${device[@]}" install -t "$test_outputs/app-community-debug-androidTest.apk"
installed_packages+=("$test_package")
log="$stage/instrumentation.log"
timeout 120 "${device[@]}" shell am instrument -w -r "$test_package/$runner" | tr -d '\r' | tee "$log"
if ! grep -Fxq 'INSTRUMENTATION_CODE: -1' "$log" ||
    ! grep -Fxq 'INSTRUMENTATION_STATUS: stream=A16_PASS set, clear and restore FLAG_SECURE' "$log"; then
    echo 'A16 instrumentation did not report a successful secure-window check' >&2
    exit 1
fi
