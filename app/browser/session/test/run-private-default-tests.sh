#!/usr/bin/env bash
# Run the Private by default switch on the host with the prepared Kit's own classes. private-default/ stands in for Android.
set -euo pipefail
kit=$(cd "${1:?Supply the prepared Kit checkout}" && pwd)/browser-shell
here=$(cd "$(dirname "$0")" && pwd)
classes=$(mktemp -d)
trap 'rm -rf -- "$classes"' EXIT
android="${ANDROID_HOME:?}/platforms/android-36/android.jar"
entry="$here/../../src/main/java/io/github/mymayankyadav/lemma/browser"
settings="$kit/settings/src/main/java/org/lemma/browser/shell/settings"
tabs="$kit/tabs/src/main/java/org/lemma/browser/shell"
source "$here/kit-declarations.sh"
kit_menu_model "$tabs" > "$classes/MenuRegistry.kt"
# The row's value class stands beside its views. Compile that class alone.
{ echo 'package org.lemma.browser.shell.settings'; sed -n '/^internal class SettingRow(/,/^)/p' "$settings/BrowserSettingsView.kt"; } \
    > "$classes/SettingRow.kt"
sources=("$here/private-default/"*.kt "$here/A52PrivateDefaultTest.kt" "$classes/SettingRow.kt" \
    "$settings/"{PrivateByDefaultRow,BrowserSettingsHost,BrowserPreferenceValues,BrowserOrigin}.kt \
    "$kit/ask/src/main/java/org/lemma/browser/shell/omnibox/"{BrowserChromePreferences,BrowserSearchEngine}.kt \
    "$kit/src/main/java/org/lemma/browser/shell/WebAddress.kt" \
    "$kit/features/src/main/java/org/lemma/browser/shell/features/GeckoWebAddress.kt" \
    "$classes/MenuRegistry.kt" "$tabs/"{V12SelectionModel,profiles/ProfileLinkActions,profiles/TabProfiles}.kt)
kotlinc -jvm-target 17 -nowarn -cp "$android" -d "$classes" "${sources[@]}" "$entry/"{BrowserEntry,BrowserLinks,BrowserIntent}.java
javac --release 17 -nowarn -cp "$classes:$android" -d "$classes" "$entry/"{BrowserEntry,BrowserLinks,BrowserIntent}.java
kotlin -cp "$classes:$android" io.github.mymayankyadav.lemma.browser.A52PrivateDefaultTest
