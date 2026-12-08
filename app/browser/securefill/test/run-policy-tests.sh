#!/usr/bin/env bash
set -euo pipefail
: "${LEMMA_JSON_JAR:?Set LEMMA_JSON_JAR to org.json:json:20240303}"
here=$(cd -- "$(dirname -- "$0")" && pwd)
classes=$(mktemp -d)
trap 'rm -rf -- "$classes"' EXIT
java=${JAVA_HOME:+$JAVA_HOME/bin/}java
compiler=("$java" com.sun.tools.javac.Main)
if command -v "${JAVA_HOME:+$JAVA_HOME/bin/}javac" >/dev/null; then
    compiler=("${JAVA_HOME:+$JAVA_HOME/bin/}javac")
fi
sources="$here/../../session/src/main/java/io/github/mymayankyadav/lemma/browser/session"
"${compiler[@]}" -source 17 -target 17 -cp "$LEMMA_JSON_JAR" -d "$classes" \
    "$sources/BrowserSafetyPolicy.java" "$sources/TrustedBrowserPrompt.java" \
    "$sources/../securefill/MaskedFillTarget.java" "$here/MaskedFillTargetTest.java" \
    "$sources/../securefill/AutofillRequestAuthority.java" \
    "$sources/../securefill/AutofillPromptGate.java" "$here/AutofillPromptGateTest.java" \
    "$here/BrowserSafetyPolicyTest.java" "$here/TrustedBrowserPromptTest.java"
"$java" -cp "$classes:$LEMMA_JSON_JAR" io.github.mymayankyadav.lemma.browser.session.BrowserSafetyPolicyTest
"$java" -cp "$classes:$LEMMA_JSON_JAR" io.github.mymayankyadav.lemma.browser.session.TrustedBrowserPromptTest
"$java" -cp "$classes:$LEMMA_JSON_JAR" io.github.mymayankyadav.lemma.browser.securefill.MaskedFillTargetTest
"$java" -cp "$classes:$LEMMA_JSON_JAR" io.github.mymayankyadav.lemma.browser.securefill.AutofillPromptGateTest
