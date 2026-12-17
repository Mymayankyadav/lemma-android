#!/usr/bin/env bash
set -euo pipefail
: "${LEMMA_JSON_JAR:?Set LEMMA_JSON_JAR to org.json:json:20240303}"
kit=$(cd "${1:?Supply the lemma-browser checkout}" && pwd)
here=$(cd "$(dirname "$0")" && pwd)
classes=$(mktemp -d)
trap 'rm -rf -- "$classes"' EXIT
sources="$here/../src/main/kotlin/io/github/mymayankyadav/lemma/browser/securefill"
mapfile -d '' -t rules < <(find "$kit/rules/src/main/kotlin" -name '*.kt' -print0 | sort -z)
# B50 and later compile DriveStep and DriveRulePolicy with the Kit tab types.
tab_sources=()
if [[ -d "$kit/agent/tabs" ]]; then tab_sources=("$kit/agent/tabs/"*.kt); fi
kotlinc -jvm-target 17 -cp "$LEMMA_JSON_JAR" -d "$classes" \
    "${rules[@]}" "${tab_sources[@]}" "$kit/agent/"{DriveStep,DriveRulePolicy,StepRunner,RequestApprovalLease}.kt \
    "$kit/agent/media/MediaSource.kt" \
    "$here/../src/kit/kotlin/org/lemma/browser/core/InstalledRuleEvaluation.kt" \
    "$kit/agent/approval/"*.kt "$kit/secure-fill/src/main/kotlin/"{SecureFill,SecureFillRun}.kt \
    "$sources/"{SecureFillFrame,ApprovalEnrollmentTime,ApprovalAuditProof}.kt "$here/SecureFillFrameTest.kt"
kotlin -cp "$classes:$LEMMA_JSON_JAR" io.github.mymayankyadav.lemma.browser.securefill.SecureFillFrameTest
