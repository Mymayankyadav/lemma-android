#!/usr/bin/env bash
set -euo pipefail
: "${ANDROID_HOME:?Set ANDROID_HOME to the SDK with platform 36}"
: "${JAVA_HOME:?Set JAVA_HOME to a JDK with Java 17 support}"
: "${LEMMA_JSON_JAR:?Set LEMMA_JSON_JAR to org.json:json:20240303}"
kit=$(cd "${1:?Supply the pinned lemma-browser checkout}" && pwd)
here=$(cd "$(dirname "$0")" && pwd)
root=$(git -C "$here" rev-parse --show-toplevel)
classes=$(mktemp -d)
trap 'rm -rf -- "$classes"' EXIT
mkdir "$classes/java" "$classes/kotlin"
android="$ANDROID_HOME/platforms/android-36/android.jar"
session_sources="$here/../src/main/kotlin/io/github/mymayankyadav/lemma/browser/session"
secure_fill_sources="$session_sources/../securefill"
mapfile -d '' -t java_sources < <(find "$root/gateway/keys/src/main/java" "$root/gateway/src/main/java" -name '*.java' -print0 | sort -z)
mapfile -d '' -t rule_sources < <(find "$kit/rules/src/main/kotlin" -name '*.kt' -print0 | sort -z)
"$JAVA_HOME/bin/javac" --release 17 -cp "$android:$LEMMA_JSON_JAR" -d "$classes/java" "${java_sources[@]}"
kotlinc -jvm-target 17 -cp "$classes/java:$LEMMA_JSON_JAR" -d "$classes/kotlin" "${rule_sources[@]}" \
    "$kit/agent/DriveStep.kt" "$kit/agent/DriveRulePolicy.kt" "$kit/agent/StepRunner.kt" "$kit/agent/RequestApprovalLease.kt" \
    "$kit/agent/approval/"*.kt "$kit/secure-fill/src/main/kotlin/"{SecureFill,SecureFillRun}.kt \
    "$session_sources/CommandRuleFence.kt" "$session_sources/SessionPage.kt" \
    "$session_sources/BrowserSessionTarget.kt" "$session_sources/RetainedSessionSeat.kt" \
    "$secure_fill_sources/"{SecureFillFrame,ApprovalAuditProof}.kt \
    "$here/"{CommandRuleFenceTest,RetainedSessionSeatTest,SecureFillCommandTest}.kt
kotlin -cp "$classes/java:$classes/kotlin:$LEMMA_JSON_JAR:$kit/rules/src/main/resources" \
    io.github.mymayankyadav.lemma.browser.session.CommandRuleFenceTest
