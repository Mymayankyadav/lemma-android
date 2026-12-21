#!/usr/bin/env bash
set -euo pipefail
kit=$(cd "${1:?Supply the Browser Kit checkout with B54}" && pwd)
here=$(cd "$(dirname "$0")" && pwd)
out=$(mktemp -d)
trap 'rm -rf -- "$out"' EXIT
cp="${LEMMA_JUNIT_JAR:?}:${LEMMA_HAMCREST_JAR:?}"
kotlinc -jvm-target 17 -cp "$cp" -d "$out/tests.jar" \
    "$here/../src/main/kotlin/io/github/mymayankyadav/lemma/browser/local/resource/"*.kt \
    "$here/../kit-b54/LocalTabAdapter.kt" "$here/A44LocalMediaTest.kt" \
    "$kit/browser-core/src/main/java/org/lemma/browser/core/resources/LocalResourceTabs.kt" \
    "$kit/browser-shell/src/main/java/org/lemma/browser/shell/resources/ResourceTabSwitcher.kt" \
    "$kit/testing/src/debug/kotlin/org/lemma/browser/testing/FakeLocalResourceViewer.kt" \
    "$kit/sample/src/sharedTest/java/org/lemma/browser/sample/B54LocalResourceContractTest.kt" \
    "$kit/browser-shell/tabs/src/main/java/org/lemma/browser/shell/tabs/MiniPersonalTabs.kt" \
    "$kit/browser-shell/src/test/java/org/lemma/browser/shell/tabs/MiniPersonalTabsTest.kt"
kotlin -cp "$out/tests.jar:$cp" org.junit.runner.JUnitCore \
    io.github.mymayankyadav.lemma.browser.local.A44LocalMediaTest \
    org.lemma.browser.sample.B54LocalResourceContractTest \
    org.lemma.browser.shell.tabs.MiniPersonalTabsTest
