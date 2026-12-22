#!/usr/bin/env bash
# Run the real Personal tab registry on the host. personal-tabs/ stands in for Android, GeckoView and the tab file.
set -euo pipefail
kit=$(cd "${1:?Supply the prepared Kit checkout}" && pwd)
here=$(cd "$(dirname "$0")" && pwd)
classes=$(mktemp -d)
trap 'rm -rf -- "$classes"' EXIT
android="${ANDROID_HOME:?}/platforms/android-36/android.jar"
shell="$kit/browser-shell"
tabs="$shell/tabs/src/main/java/org/lemma/browser/shell"
kotlinc -jvm-target 17 -nowarn -cp "$android" -d "$classes" \
    "$here/personal-tabs/"*.kt "$here/A51PersonalTabsTest.kt" \
    "$here/../../kit-host/src/main/kotlin/org/lemma/browser/shell/SharedPersonalTabs.kt" \
    "$kit/browser-core/src/main/java/org/lemma/browser/core/BrowserPage.kt" \
    "$shell/src/main/java/org/lemma/browser/shell/"{ManualTabs,PersonalSwitchRecovery,WebAddress}.kt \
    "$tabs/"{MenuTabModel,TabGroups,TabMediaDelegate,TabMediaRetention}.kt \
    "$tabs/profiles/"{TabProfiles,TabTransferWire,SwitchAdmission,SwitchReport}.kt \
    "$shell/ask/src/main/java/org/lemma/browser/shell/chrome/BrowserNavigationRules.kt" \
    "$shell/history/src/main/java/org/lemma/browser/shell/history/HistoryVisits.kt"
kotlin -cp "$classes:$android" org.lemma.browser.shell.A51PersonalTabsTestKt
