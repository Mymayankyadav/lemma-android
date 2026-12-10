#!/usr/bin/env bash
set -euo pipefail

: "${ANDROID_HOME:?Set ANDROID_HOME to an Android SDK with API 36 platform and sources}"
: "${JAVA_HOME:?Set JAVA_HOME to a JDK with Java 17 support}"
if [[ $# -gt 1 ]]; then
    echo "Usage: $0 [<lemma-browser-checkout>]" >&2
    exit 2
fi

test_root="$(cd "$(dirname "$0")" && pwd)"
platform="$ANDROID_HOME/platforms/android-36/android.jar"
sources="$ANDROID_HOME/sources/android-36"
fixture_sources="$test_root/src/io/github/mymayankyadav/lemma/gateway/keys"
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT

python3 "$test_root/verify-approval-vectors.py" > "$work/approval.tsv"
mapfile -d '' -t main_sources < <(find "$test_root/../src/main/java" -name '*.java' -print0 | sort -z)

# Use the real Android JSON classes for host execution of the frame parser and registration transport.
"$JAVA_HOME/bin/javac" --release 17 -cp "$platform" -d "$work" "${main_sources[@]}" \
    "$sources/android/util/JsonReader.java" "$sources/android/util/JsonScope.java" \
    "$sources/android/util/JsonToken.java" "$sources/android/util/MalformedJsonException.java" \
    "$sources/android/ravenwood/annotation/RavenwoodKeepWholeClass.java" \
    "$sources/com/android/internal/util/StringPool.java" \
    "$sources"/org/json/{JSON,JSONArray,JSONException,JSONObject,JSONStringer,JSONTokener}.java \
    "$sources/android/annotation/SystemApi.java" "$sources/android/compat/annotation/UnsupportedAppUsage.java" \
    "$sources/libcore/api/IntraCoreApi.java" "$sources"/libcore/util/{NonNull,Nullable}.java \
    "$sources/android/security/keystore/UserNotAuthenticatedException.java" \
    "$fixture_sources"/*.java "$test_root/host/ApprovalTest.java"
"$JAVA_HOME/bin/java" -cp "$work:$platform" io.github.mymayankyadav.lemma.gateway.keys.ApprovalTest \
    "$work/approval.tsv"

if [[ $# == 1 ]]; then
    : "${KOTLIN_LIBS:?Set KOTLIN_LIBS to the directory with the pinned Kotlin 2.2.21 compiler and runtime JARs}"
    b25_head=fc7086b6cf50cb50f09cf4bf476f91c0f31a2468
    stdlib="$KOTLIN_LIBS/kotlin-stdlib-2.2.21.jar"
    mkdir "$work/browser"
    git -C "$1" archive "$b25_head" agent/approval \
        agent/DriveStep.kt agent/RequestApprovalLease.kt agent/StepRunner.kt rules/src/main \
        sample/src/test/resources/approval | tar -x -C "$work/browser"
    mapfile -d '' -t browser_sources < <(find "$work/browser" -name '*.kt' -print0 | sort -z)
    "$JAVA_HOME/bin/java" -Djava.io.tmpdir="$work" -cp "$KOTLIN_LIBS/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
        -no-stdlib -no-reflect -jvm-target 17 -cp "$stdlib:$work" -d "$work" \
        "${browser_sources[@]}" "$test_root/host/B25Interop.kt"
    "$JAVA_HOME/bin/java" -cp "$work:$platform:$stdlib:$work/browser/rules/src/main/resources" \
        io.github.mymayankyadav.lemma.gateway.keys.B25InteropKt \
        "$work/approval.tsv" "$work/browser/sample/src/test/resources/approval"
fi
