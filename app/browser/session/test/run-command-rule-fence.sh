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
kit=$(LEMMA_BROWSER_KIT_REPOSITORY="$kit" bash "$here/../prepare-kit.sh" "$classes/kit" --offline)
android="$ANDROID_HOME/platforms/android-36/android.jar"
session_sources="$here/../src/main/kotlin/io/github/mymayankyadav/lemma/browser/session"
secure_fill_sources="$session_sources/../securefill"
mapfile -d '' -t java_sources < <(find "$root/gateway/keys/src/main/java" "$root/gateway/src/main/java" -name '*.java' -print0 | sort -z)
mapfile -d '' -t rule_sources < <(find "$kit/rules/src/main/kotlin" -name '*.kt' -print0 | sort -z)
# B50 and later compile DriveStep and DriveRulePolicy with the Kit tab types.
tab_sources=()
if [[ -d "$kit/agent/tabs" ]]; then tab_sources=("$kit/agent/tabs/"*.kt); fi
# Run the installed view's virtual-structure and dataset routing against a retained Gecko field.
{
    echo 'package io.github.mymayankyadav.lemma.browser.session.autofilltest'
    echo 'import java.lang.ref.WeakReference'
    echo 'import java.util.WeakHashMap'
    echo 'internal class DriveGeckoView : GeckoView() {'
    sed -n '/^    internal var secureAutofillOnly/,/^    override fun dispatchTouchEvent/{ /override fun dispatchTouchEvent/!p; }' "$kit/agent/DriveGeckoView.kt"
    echo '}'
} > "$classes/DriveGeckoView.kt"
# Compile the actual payment callbacks independently of the Android UI around them.
{
    printf 'package io.github.mymayankyadav.lemma.browser.session\n\nimport org.lemma.browser.agent.payment.PaymentStatus\n'
    sed -En '/^    (internal|private) fun (resumeFromHost|cancelPaymentFromOwner|stopFromOwner|resumeToDrive)\(/,/^    }$/ {
        s/^    (internal|private) fun /internal fun PaymentBandStopFixture./
        p
    }' "$kit/approvals-ui/GeckoDriveSeat.kt"
    sed -n '/^    fun resolve(choice: PaymentStatus) {$/,/^    }$/ {
        s/^    fun resolve/internal fun PaymentBandCheckoutFixture.resolve/
        p
    }' "$kit/agent/payment/DrivePaymentBoundary.kt"
    sed -n '/^    internal fun resumeRetainedPage(): Boolean {$/,/^    }$/ {
        s/^    internal fun resumeRetainedPage/internal fun PaymentBandHostFixture.resumeRetainedPage/
        s/BrowserSecureFillBinding.current(activity)/currentBinding()/
        s/InstalledDriveRuntime.resumeSeat(seat)/seat.resumeFromHost()/
        p
    }' "$session_sources/GeckoKitSeat.kt"
} > "$classes/PaymentBandStop.kt"
"$JAVA_HOME/bin/javac" --release 17 -cp "$android:$LEMMA_JSON_JAR" -d "$classes/java" "${java_sources[@]}" \
    "$here/../src/main/java/io/github/mymayankyadav/lemma/browser/session/OwnerPaymentStopMonitor.java" "$here/DriveApprovalRefreshTest.java"
"$JAVA_HOME/bin/java" -cp "$classes/java:$LEMMA_JSON_JAR:$android" io.github.mymayankyadav.lemma.gateway.DriveApprovalRefreshTest
kotlinc -jvm-target 17 -cp "$classes/java:$LEMMA_JSON_JAR" -d "$classes/kotlin" "${rule_sources[@]}" "${tab_sources[@]}" \
    "$kit/agent/DriveStep.kt" "$kit/agent/DriveRulePolicy.kt" "$kit/agent/StepRunner.kt" "$kit/agent/RequestApprovalLease.kt" \
    "$kit/agent/approval/"*.kt "$kit/secure-fill/src/main/kotlin/"{SecureFill,SecureFillRun}.kt \
    "$kit/agent/payment/PaymentHandover.kt" "$classes/PaymentBandStop.kt" "$classes/DriveGeckoView.kt" "$here/OwnerAutofillTest.kt" \
    "$kit/agent/classify/"{ClassifiedDrivePolicy,DriveClassifier,ProviderOrigins}.kt \
    "$kit/agent/media/MediaSource.kt" \
    "$here/../src/kit/kotlin/org/lemma/browser/core/InstalledRuleEvaluation.kt" \
    "$session_sources/CommandRuleFence.kt" "$session_sources/SessionPage.kt" \
    "$session_sources/BrowserSessionTarget.kt" "$session_sources/RetainedSessionSeat.kt" \
    "$secure_fill_sources/"{SecureFillFrame,ApprovalAuditProof}.kt \
    "$here/"{CommandRuleFenceTest,RetainedSessionSeatTest,SecureFillCommandTest,PaymentBandStopTest}.kt
kotlin -cp "$classes/java:$classes/kotlin:$LEMMA_JSON_JAR:$kit/rules/src/main/resources" \
    io.github.mymayankyadav.lemma.browser.session.CommandRuleFenceTest
kotlin -cp "$classes/java:$classes/kotlin:$LEMMA_JSON_JAR:$kit/rules/src/main/resources" \
    io.github.mymayankyadav.lemma.browser.session.PaymentBandStopTest

kotlin -cp "$classes/kotlin" io.github.mymayankyadav.lemma.browser.session.autofilltest.OwnerAutofillTestKt
