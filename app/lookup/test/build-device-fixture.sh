#!/usr/bin/env bash
set -euo pipefail
: "${ANDROID_HOME:?Set ANDROID_HOME to the SDK with platform and build tools 36}"
: "${JAVA_HOME:?Set JAVA_HOME to a JDK with Java 17 support}"
if [[ $# -ne 1 ]]; then
    echo "Usage: $0 <output.apk>" >&2
    exit 2
fi
here=$(cd "$(dirname "$0")" && pwd)
root=$(git -C "$here" rev-parse --show-toplevel)
output=$(realpath -m "$1")
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
mkdir "$work/classes" "$work/dex"
tools="$ANDROID_HOME/build-tools/36.0.0"
platform="$ANDROID_HOME/platforms/android-36/android.jar"
export PATH="$JAVA_HOME/bin:$PATH"
mapfile -d '' -t sources < <(find "$root/gateway/keys/src/main/java" "$root/gateway/src/main/java" \
    "$here/../src/main/java" "$here/../src/androidTest/java" -name '*.java' -print0 | sort -z)
javac --release 17 -cp "$platform" -d "$work/classes" "${sources[@]}"
jar -cf "$work/fixture.jar" -C "$work/classes" .
"$tools/d8" --min-api 30 --lib "$platform" --output "$work/dex" "$work/fixture.jar"

python3 - "$here/../src/main/AndroidManifest.xml" "$work/AndroidManifest.xml" <<'PY'
import sys
import xml.etree.ElementTree as ET
android = "http://schemas.android.com/apk/res/android"
ET.register_namespace("android", android)
tree = ET.parse(sys.argv[1])
root = tree.getroot()
target = "io.github.mymayankyadav.lemma.lookup.fixture"
root.set("package", target)
root.insert(0, ET.Element("uses-permission", {f"{{{android}}}name": "android.permission.POST_NOTIFICATIONS"}))
ET.SubElement(root, "instrumentation", {
    f"{{{android}}}name": "io.github.mymayankyadav.lemma.lookup.LookupNotificationInstrumentation",
    f"{{{android}}}targetPackage": target,
})
tree.write(sys.argv[2], encoding="utf-8", xml_declaration=True)
PY

"$tools/aapt2" link -I "$platform" --manifest "$work/AndroidManifest.xml" --min-sdk-version 30 \
    --target-sdk-version 36 -o "$work/unpacked.apk"
(cd "$work/dex" && zip -q "$work/unpacked.apk" classes.dex)
"$tools/zipalign" -f 4 "$work/unpacked.apk" "$work/aligned.apk"
# This signer is generated for the disposable fixture.
keytool -genkeypair -noprompt -keystore "$work/fixture.p12" -storepass fixture-only \
    -dname 'CN=Ephemeral Lemma Lookup Fixture' -alias fixture -keyalg RSA -keysize 2048 -validity 2
"$tools/apksigner" sign --ks "$work/fixture.p12" --ks-pass pass:fixture-only --out "$output" "$work/aligned.apk"
"$tools/apksigner" verify "$output"
