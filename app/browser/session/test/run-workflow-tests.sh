#!/usr/bin/env bash
# Host-only. Use the actual task and decision declarations and Kit predicates, including A38's Inbox test.
set -euo pipefail
kit=$(cd "${1:?Supply the Browser Kit checkout}" && pwd)
here=$(cd "$(dirname "$0")" && pwd)
root=$(git -C "$here" rev-parse --show-toplevel)
source "$here/kit-declarations.sh"
cd "$root"
out=$(mktemp -d)
trap 'rm -rf -- "$out"' EXIT
drive="$kit/browser-shell/ask/src/main/java/org/lemma/browser/shell/companion/drive"
package=io/github/mymayankyadav/lemma/browser
kit_drive_values "$drive" "$out"
kit_assistant_values "$kit" > "$out/Assistant.kt"
cp="${LEMMA_JSON_JAR:?}"
wake=()
if [[ ${2:-} == --wake ]]; then
  cp="$cp:${LEMMA_JUNIT_JAR:?}:${LEMMA_HAMCREST_JAR:?}"
  wake=("$here/../src/main/kotlin/$package/drive/wake/"*.kt "$here/A43WakeTest.kt")
fi
kotlinc -jvm-target 17 -cp "$cp" -d "$out/tests.jar" "$out/"*.kt "${wake[@]}" \
  "$drive/"{DriveEvents,DecisionBinding}.kt "$kit/browser-shell/tabs/src/main/java/org/lemma/browser/shell/profiles/TabProfiles.kt" \
  "$here/../src/main/kotlin/$package/drive/workflow/"*.kt "$here/../src/main/kotlin/$package/drive/"{NativeWorkflowSession,WorkflowSave,SecurityOperations,ParticipantOperations,DriveCapabilities}.kt "$here/"A42*.kt "$here/A48SearchRunTest.kt" \
  "$root/app/browser/src/canary/java/$package/features/DriveInboxRoute.kt" "$here/"{A38SecurityOperationsTest,A38InboxRouteTest}.kt
for test in workflow.A42VectorTest workflow.A42RunnerTest workflow.A42DriveGateTest workflow.A42NativeSessionTest workflow.A42StopRetryTest workflow.A48SearchRunTest A42CandidateTest A38SecurityOperationsTest A38InboxRouteTest; do
  kotlin -cp "$out/tests.jar:$LEMMA_JSON_JAR" "io.github.mymayankyadav.lemma.browser.drive.$test"
done
if [[ ${2:-} == --wake ]]; then
  kotlin -cp "$out/tests.jar:$cp" org.junit.runner.JUnitCore io.github.mymayankyadav.lemma.browser.drive.wake.A43WakeTest
fi
