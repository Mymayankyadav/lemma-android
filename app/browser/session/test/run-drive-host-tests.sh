#!/usr/bin/env bash
# Host runner for the real Kit types used by Drive. Supply the local repository and classes.jar
# of the GeckoView AAR already used by that Kit.
set -euo pipefail
: "${ANDROID_HOME:?Set ANDROID_HOME to the SDK with platform 36}"
: "${JAVA_HOME:?Set JAVA_HOME to a JDK with Java 17 support}"
: "${LEMMA_JSON_JAR:?Set LEMMA_JSON_JAR to org.json:json:20240303}"
: "${LEMMA_GECKO_JAR:?Set LEMMA_GECKO_JAR to the Kit GeckoView classes.jar}"
repository=$(cd "${1:-${LEMMA_BROWSER_KIT_REPOSITORY:?Supply the local lemma-browser repository}}" && pwd)
here=$(cd "$(dirname "$0")" && pwd)
root=$(git -C "$here" rev-parse --show-toplevel)
source "$here/kit-declarations.sh"
classes=$(mktemp -d)
trap 'rm -rf -- "$classes"' EXIT
# Compile against precisely the revision and session patches installed by this build.
kit=$(LEMMA_BROWSER_KIT_REPOSITORY="$repository" bash "$here/../prepare-kit.sh" "$classes/kit" --offline)
mkdir "$classes/java" "$classes/kotlin"
android="$ANDROID_HOME/platforms/android-36/android.jar"
sources="$here/../src/main"
browser=io/github/mymayankyadav/lemma/browser
session="$sources/kotlin/$browser/session"
bridge="$root/bridge/native/src/main/java/io/github/mymayankyadav/lemma"
mapfile -d '' -t java_sources < <(find "$root/gateway/keys/src/main/java" "$root/gateway/src/main/java" -name '*.java' -print0 | sort -z)
mapfile -d '' -t rule_sources < <(find "$kit/rules/src/main/kotlin" -name '*.kt' -print0 | sort -z)
# B50 and later compile DriveStep and DriveRulePolicy with the Kit tab types.
tab_sources=()
if [[ -d "$kit/agent/tabs" ]]; then tab_sources=("$kit/agent/tabs/"*.kt); fi
"$JAVA_HOME/bin/javac" --release 17 -cp "$android:$LEMMA_JSON_JAR" -sourcepath "$sources/java" -d "$classes/java" \
    "${java_sources[@]}" "$sources/java/$browser/session/BrowserSessionHost.java" \
    "$sources/java/$browser/securefill/MaskedFillTarget.java" \
    "$bridge/bridge/PolicyEditStatement.java" "$bridge/gateway/keys/PolicyEditVerifier.java"
shell="$kit/browser-shell"
companion="$shell/ask/src/main/java/org/lemma/browser/shell/companion"
drive="$companion/drive"
# B50 co-locates these four data declarations with Android Views. Read the declarations directly.
{ head -2 "$drive/DriveTaskSetup.kt"; sed -n '/^const val DRIVE_GOAL_LIMIT/,/^\/\*\* Native, opt-in/{ /^\/\*\* Native, opt-in/!p; }' "$drive/DriveTaskSetup.kt"; } > "$classes/Draft.kt"
{ head -2 "$drive/ResearchReportCard.kt"; sed -n '/^data class ResearchReport(/,/^}$/p' "$drive/ResearchReportCard.kt"; } > "$classes/Report.kt"
{ head -2 "$companion/CompanionHeader.kt"; sed -n '/^sealed interface DriveTaskHeaderState/,/^}$/p' "$companion/CompanionHeader.kt"; } > "$classes/Header.kt"
{ head -2 "$companion/CompanionTransport.kt"; grep '^import java.util.UUID' "$companion/CompanionTransport.kt"; sed -n '/^data class CompanionSendAuthority(/,/^)/p' "$companion/CompanionTransport.kt"; } > "$classes/Send.kt"
kit_companion_host "$drive" > "$classes/Host.kt"
kit_assistant_values "$kit" > "$classes/Assistant.kt"
cp="$classes/java:$LEMMA_JSON_JAR:$android:$LEMMA_GECKO_JAR"
# Match Gradle's browser-core boundary. App code cannot use internal kit declarations.
kotlinc -jvm-target 17 -cp "$cp" -d "$classes/core" "${rule_sources[@]}" "${tab_sources[@]}" \
    "$kit/agent/"{DriveStep,DriveRulePolicy,StepRunner,RequestApprovalLease,PageMapper,SecureRendererReceipts}.kt \
    "$classes/"*.kt "$drive/"{DriveTaskHost,DriveTaskFiles,DriveEvents,DecisionBinding}.kt \
    "$shell/tabs/src/main/java/org/lemma/browser/shell/profiles/TabProfiles.kt" \
    "$kit/agent/classify/"{ClassifiedDrivePolicy,ClassifiedStepRunner,DriveClassifier,ProviderOrigins,ReviewReferences}.kt "$here/ClassifiedDispatchFixture.kt" \
    "$here/../src/kit/kotlin/org/lemma/browser/core/InstalledRuleEvaluation.kt" "$here/../src/kit/kotlin/org/lemma/browser/approvals/InstalledFileRule.kt" \
    "$kit/sanitiser/ScreenshotRedactor.kt" "$kit/agent/approval/"*.kt "$kit/agent/media/MediaSource.kt" \
    "$kit/agent/frames/FrameMaps.kt" "$kit/agent/visual/"{DriveScreenshot,PictureTries}.kt "$kit/secure-fill/src/main/kotlin/"*.kt \
    "$kit/agent/ApprovedOpen.kt" "$kit/guard-extension/guard/src/policy/kotlin/org/lemma/browser/guard/"{DirectOpen,DrivePolicy}.kt
cp="$classes/core:$cp"
kotlinc -jvm-target 17 -cp "$cp" -d "$classes/kotlin" \
    "$session/../drive/WorkflowSave.kt" "$session/../drive/workflow/WorkflowProgram.kt" \
    "$session/../drive/"{DriveCapabilities,DriveGrants,DriveTabOpening,DriveTaskBinding,DriveThreadProjection,DriveDecisions,AndroidDriveTaskHost,DriveFileExecution,ParticipantOperations,SecurityOperations}.kt \
    "$session/"{CommandRuleFence,SessionPage,BrowserSessionTarget}.kt \
    "$session/"{GeckoKitCommands,DriveStepsV3,DriveProjection,DriveScreenshotUpload}.kt \
    "$session/../securefill/"{BrowserActReceipt,SecureFillFrame}.kt \
    "$here/../src/androidTest/java/$browser/session/OwnerLinkHost.kt" "$here/A36HardSitesOriginTest.kt" \
    "$here/"{DriveStepsV3Test,DriveProjectionTest,DriveScreenshotUploadTest,DriveResultTest,DriveDispatchTest,A38TabOpenTest,A38CapabilityTest,A38BootstrapTest}.kt
# The host-only golden writer uses JDK Files.writeString, absent from the platform stubs.
kotlinc -jvm-target 17 -Xfriend-paths="$classes/kotlin" -cp "$classes/java:$classes/core:$classes/kotlin:$LEMMA_JSON_JAR" \
    -d "$classes/receipt" "$here/BrowserActReceiptTest.kt"
kotlinc -jvm-target 17 -Xfriend-paths="$classes/core" -cp "$cp" -d "$classes/controls" "$here/A36CustomControlTest.kt"
kotlin -cp "$classes/controls:$cp" io.github.mymayankyadav.lemma.browser.session.A36CustomControlTest
kotlinc -jvm-target 17 -Xfriend-paths="$classes/core" -cp "$cp" -d "$classes/go" "$here/A51ApprovedGoTest.kt"
kotlin -cp "$classes/go:$cp:$kit/rules/src/main/resources" org.lemma.browser.guard.A51ApprovedGoTest "$here/resources/go-addresses.json"
kotlinc -jvm-target 17 -Xfriend-paths="$classes/core" -cp "$cp" -d "$classes/files" "$here/A58ApprovedFileRuleTest.kt"
kotlin -cp "$classes/files:$cp:$kit/rules/src/main/resources" org.lemma.browser.approvals.A58ApprovedFileRuleTest
for suite in DriveProjectionTest DriveStepsV3Test DriveScreenshotUploadTest DriveResultTest A38TabOpenTest A38CapabilityTest A38BootstrapTest; do
    args=()
    if [[ "$suite" == A38TabOpenTest ]]; then args+=("$here/resources/drive-v7/tab_open_examples.json"); fi
    if [[ "$suite" == A38* && -n "${A38_WIRE_OUT:-}" ]]; then args+=("$A38_WIRE_OUT"); fi
    if [[ "$suite" == DriveProjectionTest && -n "${A36_WIRE_OUT:-}" ]]; then args+=("$A36_WIRE_OUT"); fi
    kotlin -cp "$classes/kotlin:$cp" "io.github.mymayankyadav.lemma.browser.session.$suite" "${args[@]}"
done
kotlin -cp "$classes/receipt:$classes/kotlin:$cp:$kit/rules/src/main/resources" \
    io.github.mymayankyadav.lemma.gateway.BrowserActReceiptTest "$classes/receipts.json"
kotlin -cp "$classes/kotlin:$cp:$kit/rules/src/main/resources" \
    io.github.mymayankyadav.lemma.browser.session.DriveDispatchTest
kotlin -cp "$classes/kotlin:$cp:$kit/rules/src/main/resources" \
    io.github.mymayankyadav.lemma.browser.session.A36HardSitesOriginTest
