#!/usr/bin/env bash
set -euo pipefail
if [[ $# != 1 ]]; then
    echo 'Usage: run-provenance-policy.sh <lemma-browser git checkout>' >&2
    exit 2
fi
: "${KOTLIN_LIBS:?Kotlin 2.2.21 compiler and runtime jars}"
: "${ANDROID_API_JAR:?Android compile-time API classes, e.g. android-all}"
: "${LEMMA_JSON_JAR:?org.json 20240303 runtime jar}"
: "${JUNIT_JAR:?JUnit 4.13.2 jar}"
: "${HAMCREST_JAR:?Hamcrest Core jar used with JUnit 4}"
here=$(cd -- "$(dirname -- "$0")" && pwd)
root=$(git -C "$here" rev-parse --show-toplevel)
browser="$root/app/browser"
session="$browser/session/src/main/java"
packages=io/github/mymayankyadav/lemma
sources="$session:$root/gateway/keys/src/main/java:$root/gateway/src/main/java:$root/bridge/native/src/main/java"
tests="$root/tests/android/canary/java/$packages/browser"
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
mkdir -p "$work/kit" "$work/java" "$work/kotlin"
pin=$(< "$browser/kit.sha")
git -C "$1" archive "$pin" rules/src/main lookups/src/recipes/kotlin \
    guard-extension/guard/src/policy/kotlin | tar -xf - -C "$work/kit"

java -m jdk.compiler/com.sun.tools.javac.Main -source 17 -target 17 -cp "$ANDROID_API_JAR" \
    -sourcepath "$sources" -d "$work/java" "$session/$packages/browser/session/BrowserRuleSnapshot.java" \
    "$session/$packages/gateway/CompanionGrantReads.java" "$root/gateway/src/main/java/$packages/gateway/SiteAccessLease.java" \
    "$tests/siteaccess/ProvenanceGrantFixture.java"
mapfile -d '' -t kit_sources < <(find "$work/kit/rules/src/main/kotlin" "$work/kit/lookups/src/recipes/kotlin" \
    "$work/kit/guard-extension/guard/src/policy/kotlin" -name '*.kt' -print0 | sort -z)
stdlib="$KOTLIN_LIBS/kotlin-stdlib-2.2.21.jar"
java -Djava.io.tmpdir="$work" -cp "$KOTLIN_LIBS/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
    -no-stdlib -no-reflect -jvm-target 17 -cp "$stdlib:$work/java:$ANDROID_API_JAR" -d "$work/kotlin" \
    "${kit_sources[@]}" "$browser/src/canary/java/$packages/browser/features/BrowserProvenancePolicy.kt"
# Match the app's unit-test compile surface: the Kit is a browser-host implementation dependency.
cp -r "$work/kotlin/io" "$work/java/"
classpath="$work/java:$stdlib:$JUNIT_JAR:$HAMCREST_JAR"
java -m jdk.compiler/com.sun.tools.javac.Main -source 17 -target 17 -cp "$classpath:$ANDROID_API_JAR" -d "$work/java" \
    "$tests/session/ProvenancePolicyTest.java"
java -Djava.io.tmpdir="$work" -cp "$classpath:$work/kotlin:$LEMMA_JSON_JAR:$ANDROID_API_JAR:$work/kit/rules/src/main/resources" \
    org.junit.runner.JUnitCore io.github.mymayankyadav.lemma.browser.session.ProvenancePolicyTest
