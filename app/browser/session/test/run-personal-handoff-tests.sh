#!/usr/bin/env bash
set -euo pipefail
: "${ANDROID_HOME:?Set ANDROID_HOME to the SDK with platform 36}"
repository=$(cd "${1:-${LEMMA_BROWSER_KIT_REPOSITORY:?Supply the local lemma-browser repository}}" && pwd)
here=$(cd "$(dirname "$0")" && pwd)
classes=$(mktemp -d)
trap 'rm -rf -- "$classes"' EXIT
kit=$(LEMMA_BROWSER_KIT_REPOSITORY="$repository" bash "$here/../prepare-kit.sh" "$classes/kit" --offline)/browser-shell
android="$ANDROID_HOME/platforms/android-36/android.jar"
profiles="$kit/tabs/src/main/java/org/lemma/browser/shell/profiles"
# PersonalHandoff now owns the Android tray integration. Compile its actual one-use
# value independently so the host test needs neither a UI stub nor a device.
sed -n '/^package /p; /^internal class OneUsePersonalUrl(/,/^}$/p' \
    "$profiles/PersonalHandoff.kt" > "$classes/OneUsePersonalUrl.kt"
kotlinc -jvm-target 17 -cp "$android" -d "$classes" \
    "$kit/src/main/java/org/lemma/browser/shell/WebAddress.kt" \
    "$classes/OneUsePersonalUrl.kt" \
    "$profiles/"{TabProfiles,TabTransferWire,SwitchAdmission,SwitchReport}.kt \
    "$here/../../src/canary/java/io/github/mymayankyadav/lemma/browser/PersonalOpen.kt" \
    "$here/A37PersonalHandoffTest.kt"
kotlin -cp "$classes:$android" io.github.mymayankyadav.lemma.browser.A37PersonalHandoffTest
