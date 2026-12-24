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
    "$here/personal-tabs/"*.kt "$here/"{A51PersonalTabsTest,A59RestoredTextTest}.kt \
    "$here/../../kit-host/src/main/kotlin/org/lemma/browser/shell/SharedPersonalTabs.kt" \
    "$kit/agent/watch/"{LiveWatchInput,WatchInputState}.kt \
    "$kit/browser-core/src/main/java/org/lemma/browser/core/"{BrowserPage,PageInput,PageView,RestoredForm}.kt \
    "$shell/src/main/java/org/lemma/browser/shell/"{ManualTabs,PersonalSwitchRecovery,WebAddress}.kt \
    "$tabs/"{MenuTabModel,TabGroups,TabMediaDelegate,TabMediaRetention}.kt \
    "$tabs/profiles/"{TabProfiles,TabTransferWire,SwitchAdmission,SwitchReport}.kt \
    "$shell/ask/src/main/java/org/lemma/browser/shell/chrome/BrowserNavigationRules.kt" \
    "$shell/history/src/main/java/org/lemma/browser/shell/history/HistoryVisits.kt"
# Each history move of a tab tells its page first, because Gecko reports a move only once it has begun.
awk '/browser\?\.leavePage\(\)/ { told = NR }
    /gecko\?\.(jump|back|forward)\(/ { moves++; if (!told || NR - told > 5) { print FILENAME ":" NR ": " $0; bad = 1 } told = 0 }
    END { exit bad || !moves }' "$tabs/B29TabView.kt"
for test in A51PersonalTabsTest A59RestoredTextTest; do
    kotlin -cp "$classes:$android" "org.lemma.browser.shell.${test}Kt"
done
