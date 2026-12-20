#!/usr/bin/env bash
set -euo pipefail
: "${ANDROID_HOME:?Set ANDROID_HOME to the SDK with platform 36}"
: "${JAVA_HOME:?Set JAVA_HOME to a JDK with Java 17 support}"
: "${LEMMA_JSON_JAR:?Set LEMMA_JSON_JAR to org.json:json:20240303}"
here=$(cd "$(dirname "$0")" && pwd)
root=$(git -C "$here" rev-parse --show-toplevel)
classes=$(mktemp -d)
trap 'rm -rf -- "$classes"' EXIT
android_jar="$ANDROID_HOME/platforms/android-36/android.jar"
session_sources="$here/../src/main/java"
session="$session_sources/io/github/mymayankyadav/lemma/browser/session"
mapfile -d '' -t sources < <(find "$root/gateway/keys/src/main/java" "$root/gateway/src/main/java" "$session" -name '*.java' -print0 | sort -z)
bridge="$root/bridge/native/src/main/java/io/github/mymayankyadav/lemma"
"$JAVA_HOME/bin/javac" --release 17 -cp "$android_jar:$LEMMA_JSON_JAR" -sourcepath "$session_sources" -d "$classes" "${sources[@]}" \
    "$bridge/bridge/PolicyEditStatement.java" "$bridge/gateway/keys/PolicyEditVerifier.java" \
    "$here/BrowserSessionHostTest.java" "$here/RuleStoreConcurrencyTest.java" "$here/OwnerPaymentSignalsTest.java" "$here/ParkedPaymentStopTest.java"
"$JAVA_HOME/bin/java" -cp "$classes:$LEMMA_JSON_JAR:$android_jar" io.github.mymayankyadav.lemma.browser.session.BrowserSessionHostTest
"$JAVA_HOME/bin/java" -cp "$classes:$LEMMA_JSON_JAR:$android_jar" io.github.mymayankyadav.lemma.browser.session.RuleStoreConcurrencyTest
"$JAVA_HOME/bin/java" -cp "$classes:$LEMMA_JSON_JAR:$android_jar" io.github.mymayankyadav.lemma.browser.session.OwnerPaymentSignalsTest
"$JAVA_HOME/bin/java" -cp "$classes:$LEMMA_JSON_JAR:$android_jar" io.github.mymayankyadav.lemma.browser.session.ParkedPaymentStopTest

# The Drive suite additionally needs the local Kit, GeckoView classes and Kotlin.
if [[ "${1:-}" == --drive ]]; then
    bash "$root/gateway/test/run-host-tests.sh"
    bash "$here/run-drive-host-tests.sh" "${2:-}"
fi
