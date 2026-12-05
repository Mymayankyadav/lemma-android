#!/usr/bin/env bash
set -euo pipefail

: "${ANDROID_HOME:?Set ANDROID_HOME to a local Android SDK with platform and build tools 36}"
: "${JAVA_HOME:?Set JAVA_HOME to a JDK with Java 17 support}"
if [[ $# != 1 ]]; then
    echo "Usage: $0 <empty-output-directory>" >&2
    exit 2
fi

fixture_root="$(cd "$(dirname "$0")" && pwd)"
public_key_source="$fixture_root/../src/main/java"
build_tools="$ANDROID_HOME/build-tools/36.0.0"
platform="$ANDROID_HOME/platforms/android-36/android.jar"
mkdir -p "$1"
output="$(cd "$1" && pwd)"
if [[ -n "$(find "$output" -mindepth 1 -maxdepth 1 -print -quit)" ]]; then
    echo "Use an empty output directory for disposable fixture material" >&2
    exit 2
fi

export PATH="$JAVA_HOME/bin:$PATH"
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
mkdir "$work/classes" "$work/dex"
mapfile -d '' -t sources < <(find "$public_key_source" "$fixture_root/src" -name '*.java' -print0 | sort -z)
"$JAVA_HOME/bin/javac" --release 17 -cp "$platform" -d "$work/classes" "${sources[@]}"
"$JAVA_HOME/bin/jar" -cf "$work/classes.jar" -C "$work/classes" .
"$build_tools/d8" --min-api 30 --lib "$platform" --output "$work/dex" "$work/classes.jar"
"$build_tools/aapt2" link -I "$platform" --manifest "$fixture_root/AndroidManifest.xml" \
    --min-sdk-version 30 --target-sdk-version 36 -o "$work/unsigned.apk"
(cd "$work/dex" && zip -q "$work/unsigned.apk" classes.dex)
"$build_tools/zipalign" -p -f 4 "$work/unsigned.apk" "$work/aligned.apk"

# This ephemeral signing identity installs the isolated test APK and is never a Lemma key.
"$JAVA_HOME/bin/keytool" -genkeypair -noprompt -keystore "$work/fixture.p12" -storepass fixture-only \
    -dname 'CN=Ephemeral Lemma A5 Fixture' -alias fixture -keyalg RSA -keysize 2048 -validity 2
"$build_tools/apksigner" sign --ks "$work/fixture.p12" --ks-pass pass:fixture-only \
    --out "$output/a5-fixture.apk" "$work/aligned.apk"
"$build_tools/apksigner" verify --verbose "$output/a5-fixture.apk"
