#!/usr/bin/env bash
set -euo pipefail
: "${ANDROID_HOME:?Set ANDROID_HOME to the SDK with platform 36}"
: "${JAVA_HOME:?Set JAVA_HOME to a JDK with Java 17 support}"
: "${LEMMA_JSON_JAR:?Set LEMMA_JSON_JAR to org.json:json:20240303}"
here=$(cd "$(dirname "$0")" && pwd)
root=$(git -C "$here" rev-parse --show-toplevel)
classes=$(mktemp -d)
trap 'rm -rf -- "$classes"' EXIT
android_jar="$ANDROID_HOME/platforms/android-36/android.jar"
mapfile -d '' -t sources < <(find "$root/gateway/keys/src/main/java" "$root/gateway/src/main/java" "$here/../src/main/java" -name '*.java' -print0 | sort -z)
"$JAVA_HOME/bin/javac" --release 17 -cp "$android_jar:$LEMMA_JSON_JAR" -d "$classes" "${sources[@]}" "$here/LookupWindowTest.java"
"$JAVA_HOME/bin/java" -cp "$classes:$LEMMA_JSON_JAR:$android_jar" io.github.mymayankyadav.lemma.lookup.LookupWindowTest
python3 - "$here/../src/main/AndroidManifest.xml" <<'PY'
import sys
import xml.etree.ElementTree as ET
xml = ET.parse(sys.argv[1])
def android(name):
    return "{http://schemas.android.com/apk/res/android}" + name
permissions = {item.attrib[android("name")] for item in xml.findall("./uses-permission")}
assert permissions >= {"android.permission.FOREGROUND_SERVICE", "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
                       "android.permission.POST_NOTIFICATIONS"}
for element in xml.findall("./application/*"):
    assert element.attrib[android("exported")] == "false"
service = xml.find("./application/service")
assert service.attrib[android("foregroundServiceType")] == "specialUse"
assert service.find("property").attrib[android("name")] == "android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"
PY
