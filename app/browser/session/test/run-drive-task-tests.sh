#!/usr/bin/env bash
# Compile the actual task model and bounded Android adapters, without instantiating Android UI.
set -euo pipefail
kit=$(cd "${1:?Supply the B50 checkout}" && pwd)
here=$(cd "$(dirname "$0")" && pwd)
root=$(git -C "$here" rev-parse --show-toplevel)
source "$here/kit-declarations.sh"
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
kit_companion_host "$drive" > "$classes/Host.kt"
kit_assistant_values "$kit" > "$classes/Assistant.kt"
kit_menu_model "$shell/tabs/src/main/java/org/lemma/browser/shell" > "$classes/MenuRegistry.kt"
mapfile -d '' -t rule_sources < <(find "$kit/rules/src/main/kotlin" -name '*.kt' -print0 | sort -z)
cp="$classes/java:$LEMMA_JSON_JAR:$android"
kotlinc -jvm-target 17 -cp "$cp" -d "$classes/kotlin" "$classes/"*.kt \
    "$drive/"{DriveTaskHost,DriveTaskFiles,DriveEvents,DecisionBinding,DriveTaskState,RolePicker}.kt \
    "$shell/tabs/src/main/java/org/lemma/browser/shell/"{profiles/TabProfiles,V12SelectionModel}.kt \
    "${rule_sources[@]}" "$host/../session/SessionPage.kt" "$kit/agent/tabs/"*.kt \
    "$kit/agent/"{DriveStep,DriveRulePolicy,StepRunner,RequestApprovalLease}.kt \
    "$kit/agent/approval/"*.kt "$kit/agent/media/MediaSource.kt" \
    "$kit/secure-fill/src/main/kotlin/"{SecureFill,SecureFillRun}.kt \
    "$here/../src/kit/kotlin/org/lemma/browser/core/InstalledRuleEvaluation.kt" \
    "$host/../securefill/DriveOwnerApproval.kt" "$host/workflow/"*.kt "$host/"{WorkflowSave,DriveFileExecution,DriveDecisions,DriveCapabilities,DriveGrants,DriveTaskBinding,DriveThreadProjection,DriveStaging,AndroidDriveTaskHost,ParticipantOperations,SecurityOperations}.kt "$features/"{DriveDeviceChannel,CompanionRequest,DriveInboxRoute,DriveTasksRow}.kt "$here/"{A61AssistantTest,A38SecurityOperationsTest,A38CaseReleaseTest,A38TaskHostTest,A38DecisionTest,A38InboxRouteTest,A38FileExecutionTest,A51OwnerActionsTest,A51DriveTasksRowTest}.kt
kotlin -cp "$classes/kotlin:$cp" io.github.mymayankyadav.lemma.browser.features.A61AssistantTest
kotlin -cp "$classes/kotlin:$cp" io.github.mymayankyadav.lemma.browser.drive.A38SecurityOperationsTest
kotlin -cp "$classes/kotlin:$cp" io.github.mymayankyadav.lemma.browser.drive.A38CaseReleaseTest
kotlin -cp "$classes/kotlin:$cp" io.github.mymayankyadav.lemma.browser.drive.A38TaskHostTest
kotlin -cp "$classes/kotlin:$cp" io.github.mymayankyadav.lemma.browser.drive.A38DecisionTest
kotlin -cp "$classes/kotlin:$cp" io.github.mymayankyadav.lemma.browser.drive.A38InboxRouteTest
kotlin -cp "$classes/kotlin:$cp" io.github.mymayankyadav.lemma.browser.drive.A38FileExecutionTest
kotlin -cp "$classes/kotlin:$cp" io.github.mymayankyadav.lemma.browser.drive.A51OwnerActionsTest
kotlin -cp "$classes/kotlin:$cp" io.github.mymayankyadav.lemma.browser.features.A51DriveTasksRowTest
# The two sheets with stand-ins for Android's views. The Security sheet's code is read from DriveThread, without its text fields.
mkdir -p "$classes/sheets"
{ sed -n '2p' "$drive/DriveThread.kt"
  printf 'import %s\n' android.app.Activity android.app.Dialog android.content.Context android.widget.LinearLayout java.time.Instant org.lemma.browser.shell.omnibox.BrowserChromePreferences
  echo 'internal class SecuritySheetThread(private val context: Context, private val binding: DriveTaskCompanionHost, private val available: () -> Boolean, private val task: DriveTaskRef, private val session: String) {'
  sed -n '/^    private val modern = BrowserChromePreferences/p' "$drive/DriveThread.kt"
  echo '    private val state = DriveTaskState().also { it.update(checkNotNull(binding.snapshot()), Instant.now()) }'
  echo '    private val appointments = mutableSetOf<NominationRef>(); private val cases = mutableSetOf<CaseRef>(); private var sheet: Dialog? = null'
  echo '    fun open(): Dialog { showSecurity(); return checkNotNull(sheet) { "No Security sheet" } }'
  sed -n '/^    private fun present()/,/^    private fun currentParticipants()/{ /^    private fun currentParticipants()/!p; }' "$drive/DriveThread.kt"
  sed -n '/^    private fun showSecurity()/,/^    private fun send()/{ /^    private fun send()/!p; }' "$drive/DriveThread.kt"
  echo '}'; } > "$classes/SecuritySheetThread.kt"
{ head -2 "$drive/LineTaskChat.kt"
  printf 'import %s\n' android.app.Dialog android.content.Context android.view.View android.view.WindowManager org.lemma.browser.approvals.look.LineSheet
  sed -n '/^internal fun Dialog.dismissTaskSheet()/,/^}/p; /^internal fun Context.taskSheet(/,/^}/p' "$drive/LineTaskChat.kt"
} > "$classes/TaskSheet.kt"
kotlinc -jvm-target 17 -nowarn -Xfriend-paths="$classes/kotlin" -cp "$classes/kotlin:$cp" -d "$classes/sheets" "$here/drive-sheets/"*.kt \
    "$classes/SecuritySheetThread.kt" "$classes/TaskSheet.kt" "$drive/"{ParticipantsSheet,SecurityPreview}.kt "$here/A51SheetActionsTest.kt"
kotlin -cp "$classes/sheets:$classes/kotlin:$cp" org.lemma.browser.shell.companion.drive.A51SheetActionsTest
kotlin -cp "$classes/sheets:$classes/kotlin:$cp" org.lemma.browser.shell.companion.drive.A61LineSheetActionsTest
bash "$here/run-a38-prompt-tests.sh" "$kit"
# Exercise the actual approval and cancellation logic with the same Kit request types on both surfaces.
kotlinc -jvm-target 17 -cp "$classes/kotlin" -d "$classes/secure-prompt" \
    "$here/secure-prompt/"*.kt "$host/../securefill/SecureFillSheet.kt"
kotlin -cp "$classes/secure-prompt:$classes/kotlin" io.github.mymayankyadav.lemma.browser.securefill.A61SecurePromptTestKt
