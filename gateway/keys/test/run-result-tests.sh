#!/usr/bin/env bash
set -euo pipefail

: "${ANDROID_HOME:?Set ANDROID_HOME to an Android SDK with platform 36}"
: "${JAVA_HOME:?Set JAVA_HOME to a JDK with Java 17 support}"
if [[ $# -gt 1 ]]; then
    echo "Usage: $0 [<lemma-core-checkout>]" >&2
    exit 2
fi

fixture_root="$(cd "$(dirname "$0")" && pwd)"
platform="$ANDROID_HOME/platforms/android-36/android.jar"
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT

python3 "$fixture_root/verify-result-vectors.py" "$@" > "$work/results.tsv"
mapfile -d '' -t sources < <(find "$fixture_root/../src/main/java" -name '*.java' -print0 | sort -z)
"$JAVA_HOME/bin/javac" --release 17 -cp "$platform" -d "$work" "${sources[@]}" "$fixture_root/host/DeviceResultTest.java"
"$JAVA_HOME/bin/java" -cp "$work:$platform" io.github.mymayankyadav.lemma.gateway.keys.DeviceResultTest "$work/results.tsv"
