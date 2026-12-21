#!/usr/bin/env bash
# Compiles the production link from a read-only B56 checkout without changing the app's Kit pin.
set -euo pipefail
kit=$(cd "${1:?Pass the compiled Canary Kit directory}" && pwd)
b56=$(cd "${2:?Pass the published B56 source directory}" && pwd)
here=$(cd "$(dirname "$0")" && pwd)
root=$(git -C "$here" rev-parse --show-toplevel)
out=$(mktemp -d)
trap 'rm -rf -- "$out"' EXIT
cp="$kit/browser-core/build/tmp/kotlin-classes/release:$kit/browser-shell/build/tmp/kotlin-classes/release"
cp="$cp:${ANDROID_HOME:?}/platforms/android-36/android.jar"
kotlinc -jvm-target 17 -cp "$cp" -d "$out/tests.jar" "$here/A48KitTest.kt" \
  "$root/app/browser/src/canary/java/io/github/mymayankyadav/lemma/browser/features/SelectedRunKit.kt" \
  "$b56/browser-shell/ask/src/main/java/org/lemma/browser/shell/companion/drive/DriveWorkflowLink.kt"
kotlin -cp "$out/tests.jar:$cp" io.github.mymayankyadav.lemma.browser.features.A48KitTest
