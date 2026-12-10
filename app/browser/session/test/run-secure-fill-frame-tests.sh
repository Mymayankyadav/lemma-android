#!/usr/bin/env bash
set -euo pipefail
: "${LEMMA_JSON_JAR:?Set LEMMA_JSON_JAR to org.json:json:20240303}"
kit=$(cd "${1:?Supply the lemma-browser checkout}" && pwd)
here=$(cd "$(dirname "$0")" && pwd)
classes=$(mktemp -d)
trap 'rm -rf -- "$classes"' EXIT
sources="$here/../src/main/kotlin/io/github/mymayankyadav/lemma/browser/securefill"
mapfile -d '' -t rules < <(find "$kit/rules/src/main/kotlin" -name '*.kt' -print0 | sort -z)
kotlinc -jvm-target 17 -cp "$LEMMA_JSON_JAR" -d "$classes" \
    "${rules[@]}" "$kit/agent/"{DriveStep,DriveRulePolicy,StepRunner,RequestApprovalLease}.kt \
    "$kit/agent/media/MediaSource.kt" \
    "$here/../src/kit/kotlin/org/lemma/browser/core/InstalledRuleEvaluation.kt" \
    "$kit/agent/approval/"*.kt "$kit/secure-fill/src/main/kotlin/"{SecureFill,SecureFillRun}.kt \
    "$sources/"{SecureFillFrame,ApprovalEnrollmentTime,ApprovalAuditProof}.kt "$here/SecureFillFrameTest.kt"
kotlin -cp "$classes:$LEMMA_JSON_JAR" io.github.mymayankyadav.lemma.browser.securefill.SecureFillFrameTest
