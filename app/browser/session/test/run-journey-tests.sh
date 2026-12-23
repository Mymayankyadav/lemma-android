#!/usr/bin/env bash
# Host-only. The journey adapter's own classes with the Kit's workflow link, wait and local resource sources.
set -euo pipefail
kit=$(cd "${1:?Supply the Browser Kit checkout}" && pwd)
here=$(cd "$(dirname "$0")" && pwd)
root=$(git -C "$here" rev-parse --show-toplevel)
source "$here/kit-declarations.sh"
cd "$root"
out=$(mktemp -d)
trap 'rm -rf -- "$out"' EXIT
drive="$kit/browser-shell/ask/src/main/java/org/lemma/browser/shell/companion/drive"
app="$here/../src/main/kotlin/io/github/mymayankyadav/lemma/browser"
tests=io.github.mymayankyadav.lemma.browser
kit_drive_values "$drive" "$out"
kit_assistant_values "$kit" > "$out/Assistant.kt"
mapfile -d '' -t rules < <(find "$kit/rules/src/main/kotlin" -name '*.kt' -print0 | sort -z)
cp="${LEMMA_JSON_JAR:?}:${LEMMA_JUNIT_JAR:?}:${LEMMA_HAMCREST_JAR:?}:${ANDROID_HOME:?}/platforms/android-36/android.jar:${LEMMA_GECKO_JAR:?}"
# The Kit's step and tab types need its rules, approvals and runner, as in run-drive-host-tests.sh.
kotlinc -jvm-target 17 -cp "$cp" -d "$out/kit.jar" "${rules[@]}" "$kit/agent/tabs/"*.kt "$kit/agent/approval/"*.kt \
  "$kit/agent/"{ApprovedOpen,DriveStep,DriveRulePolicy,StepRunner,RequestApprovalLease,PageMapper,SecureRendererReceipts}.kt \
  "$kit/agent/media/MediaSource.kt" "$kit/agent/classify/"{DriveClassifier,ProviderOrigins,ReviewReferences}.kt "$kit/agent/frames/FrameMaps.kt" "$kit/agent/visual/"{DriveScreenshot,PictureTries}.kt "$kit/sanitiser/ScreenshotRedactor.kt" \
  "$kit/secure-fill/src/main/kotlin/"*.kt "$kit/guard-extension/guard/src/policy/kotlin/org/lemma/browser/guard/"{DirectOpen,DrivePolicy}.kt \
  "$here/../src/kit/kotlin/org/lemma/browser/core/InstalledRuleEvaluation.kt" \
  "$kit/browser-core/src/main/java/org/lemma/browser/core/resources/LocalResourceTabs.kt"
cp="$out/kit.jar:$cp"
kotlinc -jvm-target 17 -cp "$cp" -d "$out/tests.jar" "$out/"*.kt \
  "$drive/"{DriveEvents,DecisionBinding,DriveWorkflowLink}.kt "$kit/browser-shell/tabs/src/main/java/org/lemma/browser/shell/profiles/TabProfiles.kt" \
  "$kit/testing/src/debug/kotlin/org/lemma/browser/testing/FakeLocalResourceViewer.kt" \
  "$kit/sample/src/sharedTest/java/org/lemma/browser/sample/B56WorkflowContractTest.kt" \
  "$app/drive/workflow/"*.kt "$app/drive/wake/"*.kt "$app/local/resource/"*.kt \
  "$app/drive/"{NativeWorkflowSession,WorkflowSave,SecurityOperations,ParticipantOperations,DriveCapabilities}.kt \
  "$app/journey/"{JourneyAccess,SampleTargets,WorkflowGates,WorkflowRoute}.kt \
  "$here/../kit-b56/"{JourneyKitCheck,NativeWorkflowAdapter,WorkflowControls}.kt \
  "$here/"{A42NativeSessionTest,A42RunnerTest,A42VectorTest,A43WakeTest}.kt "$here/"A47*.kt
kotlin -cp "$out/tests.jar:$cp" org.junit.runner.JUnitCore org.lemma.browser.sample.B56WorkflowContractTest \
  $tests.journey.{A47JourneyAccessTest,A47WorkflowControlsTest,A47NativeWorkflowTest,A47LegacyKitTest} \
  $tests.drive.wake.A47NativeScheduleTest
