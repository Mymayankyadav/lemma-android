#!/usr/bin/env bash
set -euo pipefail

browser=$(cd -- "$(dirname -- "$0")/.." && pwd)
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
android_jar=${sdk:?Set ANDROID_HOME to the Android SDK}/platforms/android-36/android.jar
classes=$(mktemp -d)
trap 'rm -rf -- "$classes"' EXIT

javac --release 17 -cp "$android_jar" -d "$classes" \
    "$browser/src/main/java/io/github/mymayankyadav/lemma/browser/BrowserIntent.java" \
    "$browser/test/BrowserIntentTest.java"
java -cp "$classes:$android_jar" io.github.mymayankyadav.lemma.browser.BrowserIntentTest
python3 -B "$browser/test/manifest_test.py" "$@"
python3 -B "$browser/test/packaged_manifest_test.py"
