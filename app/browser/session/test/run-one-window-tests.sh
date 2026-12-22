#!/usr/bin/env bash
# Run the browser's start code on the host. one-window/ stands in for Android's tasks, the Kit and the browser window.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
classes=$(mktemp -d)
trap 'rm -rf -- "$classes"' EXIT
android="${ANDROID_HOME:?}/platforms/android-36/android.jar"
source="$here/../../src"
main="$source/main/java/io/github/mymayankyadav/lemma/browser"
canary="$source/canary/java/io/github/mymayankyadav/lemma/browser"
java=("$main/"{BrowserEntry,BrowserLinks,BrowserIntent,BrowserRequest,BrowserEntrance}.java)
kotlinc -jvm-target 17 -nowarn -cp "$android" -d "$classes" "$here/one-window/"*.kt "$here/A54OneWindowTest.kt" \
    "$canary/"{BrowserWindows,PersonalHandoffReceiver,PersonalOpen}.kt "${java[@]}"
javac --release 17 -nowarn -cp "$classes:$android" -d "$classes" "${java[@]}"
kotlin -cp "$classes:$android" io.github.mymayankyadav.lemma.browser.A54OneWindowTest
