#!/usr/bin/env bash
set -euo pipefail
kit=$(cd "${1:?Supply the Browser Kit checkout with B55 and HistoryPrivacy}" && pwd)
here=$(cd "$(dirname "$0")" && pwd)
out=$(mktemp -d)
trap 'rm -rf -- "$out"' EXIT
cp="${LEMMA_JSON_JAR:?}:${LEMMA_JUNIT_JAR:?}:${LEMMA_HAMCREST_JAR:?}"
kotlinc -jvm-target 17 -cp "$cp" -d "$out/tests.jar" \
    "$here/../src/main/kotlin/io/github/mymayankyadav/lemma/browser/activity/ledger/"*.kt \
    "$here/../kit-b55/B55SiteAdapter.kt" "$here/A45SiteLedgerTest.kt" \
    "$kit/browser-shell/history/src/main/java/org/lemma/browser/shell/history/HistoryPrivacy.kt" \
    "$kit/browser-shell/src/main/java/org/lemma/browser/shell/activity/SiteActivity.kt" \
    "$kit/browser-shell/src/test/java/org/lemma/browser/shell/history/HistoryPrivacyTest.kt" \
    "$kit/sample/src/sharedTest/java/org/lemma/browser/sample/B55SiteActivityContractTest.kt"
kotlin -cp "$out/tests.jar:$cp" org.junit.runner.JUnitCore \
    io.github.mymayankyadav.lemma.browser.activity.ledger.A45SiteLedgerTest \
    org.lemma.browser.shell.history.HistoryPrivacyTest \
    org.lemma.browser.sample.B55SiteActivityContractTest
