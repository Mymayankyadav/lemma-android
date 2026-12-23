#!/usr/bin/env bash
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
classes=$(mktemp -d)
trap 'rm -rf -- "$classes"' EXIT
app="$here/../../src/canary/java/io/github/mymayankyadav/lemma/browser"
kotlinc -jvm-target 17 -d "$classes" "$app"/{RunningBrowser,RunningSeat,FlightFrame,FlightTiming}.kt "$here/FlightTest.kt"
kotlin -cp "$classes" io.github.mymayankyadav.lemma.browser.FlightTestKt "$here/../../src/main/res/anim"
