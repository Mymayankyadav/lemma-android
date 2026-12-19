#!/usr/bin/env bash
# Host-only. Use the actual task and decision declarations and Kit predicates, including A38's Inbox test.
set -euo pipefail
kit=$(cd "${1:?Supply the Browser Kit checkout}" && pwd)
here=$(cd "$(dirname "$0")" && pwd)
root=$(git -C "$here" rev-parse --show-toplevel)
cd "$root"
out=$(mktemp -d)
trap 'rm -rf -- "$out"' EXIT
companion="$kit/browser-shell/ask/src/main/java/org/lemma/browser/shell/companion"
drive="$companion/drive"
package=io/github/mymayankyadav/lemma/browser
# The Kit co-locates these declarations with Android Views and Uri-only operations.
{ head -2 "$drive/DriveTaskHost.kt"; grep -E '^data class .*Ref\(|^enum class DecisionOutcome' "$drive/DriveTaskHost.kt"; } > "$out/Refs.kt"
{ head -2 "$drive/DriveTaskFiles.kt"; grep '^import java.time.Instant' "$drive/DriveTaskFiles.kt"
  sed -n '/^enum class FileAccess/,/^}$/p; /^data class StagedFile(/,/^)/p' "$drive/DriveTaskFiles.kt"; } > "$out/Files.kt"
{ head -2 "$drive/ResearchReportCard.kt"; sed -n '/^data class ResearchReport(/,/^}$/p' "$drive/ResearchReportCard.kt"; } > "$out/Report.kt"
{ head -2 "$companion/CompanionHeader.kt"; sed -n '/^sealed interface DriveTaskHeaderState/,/^}$/p' "$companion/CompanionHeader.kt"; } > "$out/Header.kt"
sed -n '1,/^)/p' "$drive/DriveTaskCompanionHost.kt" > "$out/Snapshot.kt"
kotlinc -jvm-target 17 -cp "${LEMMA_JSON_JAR:?}" -d "$out/tests.jar" "$out/"*.kt \
  "$drive/"{DriveEvents,DecisionBinding}.kt "$kit/browser-shell/tabs/src/main/java/org/lemma/browser/shell/profiles/TabProfiles.kt" \
  "$here/../src/main/kotlin/$package/drive/workflow/"*.kt "$here/../src/main/kotlin/$package/drive/"{NativeWorkflowSession,WorkflowSave,SecurityOperations,ParticipantOperations,DriveCapabilities}.kt "$here/"A42*.kt \
  "$root/app/browser/src/canary/java/$package/features/DriveInboxRoute.kt" "$here/"{A38SecurityOperationsTest,A38InboxRouteTest}.kt
for test in workflow.A42VectorTest workflow.A42RunnerTest workflow.A42DriveGateTest workflow.A42NativeSessionTest A42CandidateTest A38SecurityOperationsTest A38InboxRouteTest; do
  kotlin -cp "$out/tests.jar:$LEMMA_JSON_JAR" "io.github.mymayankyadav.lemma.browser.drive.$test"
done
