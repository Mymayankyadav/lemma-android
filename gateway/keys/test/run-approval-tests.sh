#!/usr/bin/env bash
set -euo pipefail

: "${ANDROID_HOME:?Set ANDROID_HOME to an Android SDK with API 36 platform and sources}"
: "${JAVA_HOME:?Set JAVA_HOME to a JDK with Java 17 support}"

test_root="$(cd "$(dirname "$0")" && pwd)"
platform="$ANDROID_HOME/platforms/android-36/android.jar"
sources="$ANDROID_HOME/sources/android-36"
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT

python3 "$test_root/verify-approval-vectors.py" > "$work/approval.tsv"
mapfile -d '' -t main_sources < <(find "$test_root/../src/main/java" -name '*.java' -print0 | sort -z)

# Compile the SDK's real streaming JSON reader for host-side execution of the production frame parser.
"$JAVA_HOME/bin/javac" --release 17 -cp "$platform" -d "$work" "${main_sources[@]}" \
    "$sources/android/util/JsonReader.java" "$sources/android/util/JsonScope.java" \
    "$sources/android/util/JsonToken.java" "$sources/android/util/MalformedJsonException.java" \
    "$sources/android/ravenwood/annotation/RavenwoodKeepWholeClass.java" \
    "$sources/com/android/internal/util/StringPool.java" "$test_root/host/ApprovalTest.java"
"$JAVA_HOME/bin/java" -cp "$work:$platform" io.github.mymayankyadav.lemma.gateway.keys.ApprovalTest \
    "$work/approval.tsv"
