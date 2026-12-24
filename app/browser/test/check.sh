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
# A40: which steps of the device suite each browser-device shard runs (plain Java, no Android types).
javac --release 17 -d "$classes" \
    "$browser/src/androidTest/java/io/github/mymayankyadav/lemma/browser/BrowserEntryShards.java" \
    "$browser/test/BrowserEntryShardsTest.java"
java -cp "$classes" io.github.mymayankyadav.lemma.browser.BrowserEntryShardsTest
python3 -B "$browser/test/manifest_test.py" "$@"
python3 -B "$browser/test/packaged_manifest_test.py"
# A54: one task for both profiles, and one way in from outside.
python3 -B "$browser/test/one_window_manifest_test.py"
# A57: the real shared Personal tabs on the host, against the prepared Kit that Gradle builds from.
kit=$(bash "$browser/session/prepare-kit.sh" "$browser/../../android/.gradle/browser-kit" --online)
ANDROID_HOME=$sdk bash "$browser/session/test/run-personal-tabs-tests.sh" "$kit"
# A58: a frame of the mini's page is not reported to GeckoView as a changed surface.
ANDROID_HOME=$sdk bash "$browser/session/test/run-mini-surface-tests.sh" "$kit"
