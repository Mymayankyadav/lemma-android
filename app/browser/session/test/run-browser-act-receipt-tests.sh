#!/usr/bin/env bash
set -euo pipefail
: "${ANDROID_HOME:?Set ANDROID_HOME to the SDK with platform 36}"
: "${JAVA_HOME:?Set JAVA_HOME to a JDK with Java 17 support}"
: "${LEMMA_JSON_JAR:?Set LEMMA_JSON_JAR to org.json:json:20240303}"
kit=$(cd "${1:?Supply the pinned lemma-browser checkout}" && pwd)
core=$(cd "${2:?Supply the lemma Core checkout with OS-L28 and OS-L38 merged}" && pwd)
here=$(cd "$(dirname "$0")" && pwd)
root=$(git -C "$here" rev-parse --show-toplevel)
classes=$(mktemp -d)
trap 'rm -rf -- "$classes"' EXIT
mkdir "$classes/java" "$classes/kotlin"
android="$ANDROID_HOME/platforms/android-36/android.jar"
sources="$here/../src/main/kotlin/io/github/mymayankyadav/lemma/browser/securefill"
mapfile -d '' -t java_sources < <(find "$root/gateway/keys/src/main/java" "$root/gateway/src/main/java" -name '*.java' -print0 | sort -z)
mapfile -d '' -t rule_sources < <(find "$kit/rules/src/main/kotlin" -name '*.kt' -print0 | sort -z)
# B50 and later compile DriveStep and DriveRulePolicy with the Kit tab types.
tab_sources=()
if [[ -d "$kit/agent/tabs" ]]; then tab_sources=("$kit/agent/tabs/"*.kt); fi
"$JAVA_HOME/bin/javac" --release 17 -cp "$android:$LEMMA_JSON_JAR" -d "$classes/java" "${java_sources[@]}"
kotlinc -jvm-target 17 -cp "$classes/java:$LEMMA_JSON_JAR" -d "$classes/kotlin" "${rule_sources[@]}" "${tab_sources[@]}" \
    "$kit/agent/"{DriveStep,DriveRulePolicy,StepRunner,RequestApprovalLease}.kt "$kit/agent/approval/"*.kt \
    "$kit/agent/media/MediaSource.kt" \
    "$here/../src/kit/kotlin/org/lemma/browser/core/InstalledRuleEvaluation.kt" \
    "$kit/secure-fill/src/main/kotlin/"{SecureFill,SecureFillRun}.kt \
    "$sources/"{BrowserActReceipt,SecureFillFrame}.kt "$here/BrowserActReceiptTest.kt"
kotlin -cp "$classes/java:$classes/kotlin:$LEMMA_JSON_JAR:$kit/rules/src/main/resources" \
    io.github.mymayankyadav.lemma.gateway.BrowserActReceiptTest "$classes/receipts.json"
node --experimental-transform-types "$here/browser-act-core-contract.mjs" "$core" "$classes/receipts.json"
