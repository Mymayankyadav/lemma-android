#!/usr/bin/env bash
# Compile the actual task model and bounded Android adapters, without instantiating Android UI.
set -euo pipefail
kit=$(cd "${1:?Supply the B50 checkout}" && pwd)
here=$(cd "$(dirname "$0")" && pwd)
root=$(git -C "$here" rev-parse --show-toplevel)
classes=$(mktemp -d)
trap 'rm -rf -- "$classes"' EXIT
android="${ANDROID_HOME:?}/platforms/android-36/android.jar"
sources="$here/../src/main"
package=io/github/mymayankyadav/lemma
host="$sources/kotlin/$package/browser/drive"
features="$root/app/browser/src/canary/java/$package/browser/features"
keys="$sources/java/$package/gateway/keys"
shell="$kit/browser-shell"
companion="$shell/ask/src/main/java/org/lemma/browser/shell/companion"
drive="$companion/drive"
bridge="$root/bridge/native/src/main/java/$package"
mkdir -p "$classes/java" "$classes/kotlin"
mapfile -d '' -t gateway < <(find "$root/gateway/keys/src/main/java" "$root/gateway/src/main/java" -name '*.java' -print0 | sort -z)
"${JAVA_HOME:?}/bin/javac" --release 17 -cp "$android:${LEMMA_JSON_JAR:?}" -d "$classes/java" \
    "${gateway[@]}" "$keys/"{CompanionUploadSigner,DriveDeviceSigner,BrowserFillApprovalPrompt}.java \
    "$bridge/bridge/PolicyEditStatement.java" "$bridge/gateway/keys/PolicyEditVerifier.java"
# B50 co-locates these four data declarations with Android Views. Read the declarations directly.
{ head -2 "$drive/DriveTaskSetup.kt"; sed -n '/^const val DRIVE_GOAL_LIMIT/,/^\/\*\* Native, opt-in/{ /^\/\*\* Native, opt-in/!p; }' "$drive/DriveTaskSetup.kt"; } > "$classes/Draft.kt"
{ head -2 "$drive/ResearchReportCard.kt"; sed -n '/^data class ResearchReport(/,/^}$/p' "$drive/ResearchReportCard.kt"; } > "$classes/Report.kt"
{ head -2 "$companion/CompanionHeader.kt"; sed -n '/^sealed interface DriveTaskHeaderState/,/^}$/p' "$companion/CompanionHeader.kt"; } > "$classes/Header.kt"
{ head -2 "$companion/CompanionTransport.kt"; grep '^import java.util.UUID' "$companion/CompanionTransport.kt"; sed -n '/^data class CompanionSendAuthority(/,/^)/p' "$companion/CompanionTransport.kt"; } > "$classes/Send.kt"
mapfile -d '' -t rule_sources < <(find "$kit/rules/src/main/kotlin" -name '*.kt' -print0 | sort -z)
cp="$classes/java:$LEMMA_JSON_JAR:$android"
kotlinc -jvm-target 17 -cp "$cp" -d "$classes/kotlin" "$classes/"*.kt \
    "$drive/"{DriveTaskHost,DriveTaskFiles,DriveTaskCompanionHost,DriveEvents,DecisionBinding,DriveTaskState,RolePicker}.kt \
    "$shell/tabs/src/main/java/org/lemma/browser/shell/"{profiles/TabProfiles,MenuRegistry,V12SelectionModel}.kt \
    "${rule_sources[@]}" "$host/../session/SessionPage.kt" "$kit/agent/tabs/"*.kt \
    "$kit/agent/"{DriveStep,DriveRulePolicy,StepRunner,RequestApprovalLease}.kt \
    "$kit/agent/approval/"*.kt "$kit/agent/media/MediaSource.kt" \
    "$kit/secure-fill/src/main/kotlin/"{SecureFill,SecureFillRun}.kt \
    "$here/../src/kit/kotlin/org/lemma/browser/core/InstalledRuleEvaluation.kt" \
    "$host/../securefill/DriveOwnerApproval.kt" "$host/workflow/"*.kt "$host/"{WorkflowSave,DriveFileExecution,DriveDecisions,DriveCapabilities,DriveGrants,DriveTaskBinding,DriveThreadProjection,DriveStaging,AndroidDriveTaskHost,ParticipantOperations,SecurityOperations}.kt "$features/"{DriveDeviceChannel,CompanionRequest,DriveInboxRoute,DriveTasksRow}.kt "$here/"{A38SecurityOperationsTest,A38CaseReleaseTest,A38TaskHostTest,A38DecisionTest,A38InboxRouteTest,A38FileExecutionTest,A51OwnerActionsTest,A51DriveTasksRowTest}.kt
kotlin -cp "$classes/kotlin:$cp" io.github.mymayankyadav.lemma.browser.drive.A38SecurityOperationsTest
kotlin -cp "$classes/kotlin:$cp" io.github.mymayankyadav.lemma.browser.drive.A38CaseReleaseTest
kotlin -cp "$classes/kotlin:$cp" io.github.mymayankyadav.lemma.browser.drive.A38TaskHostTest
kotlin -cp "$classes/kotlin:$cp" io.github.mymayankyadav.lemma.browser.drive.A38DecisionTest
kotlin -cp "$classes/kotlin:$cp" io.github.mymayankyadav.lemma.browser.drive.A38InboxRouteTest
kotlin -cp "$classes/kotlin:$cp" io.github.mymayankyadav.lemma.browser.drive.A38FileExecutionTest
kotlin -cp "$classes/kotlin:$cp" io.github.mymayankyadav.lemma.browser.drive.A51OwnerActionsTest
kotlin -cp "$classes/kotlin:$cp" io.github.mymayankyadav.lemma.browser.features.A51DriveTasksRowTest
bash "$here/run-a38-prompt-tests.sh" "$kit"
