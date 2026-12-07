#!/usr/bin/env bash
set -euo pipefail

if [[ $# != 1 ]]; then
    echo 'Usage: bash app/browser/siteaccess/test/run-os-l38-interop.sh <lemma-core-checkout>' >&2
    exit 2
fi
: "${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK with API 36 platform and sources}"

here=$(cd -- "$(dirname -- "$0")" && pwd)
root=$(git -C "$here" rev-parse --show-toplevel)
os_l38_head=a023972fccf5cf1fb855e5a44743138bd4eaed49
session="$root/app/browser/session/src/main/java/io/github/mymayankyadav/lemma"
a5_fixture="$root/app/browser/session/src/androidTest/java/io/github/mymayankyadav/lemma/gateway/keys/SiteAccessA5Fixture.java"
gateway="$root/gateway/src/main/java/io/github/mymayankyadav/lemma/gateway"
platform="$ANDROID_HOME/platforms/android-36/android.jar"
android_sources="$ANDROID_HOME/sources/android-36"
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
mkdir "$work/classes"
git -C "$1" archive "$os_l38_head" contracts/v2/site-access-{list,revoke,request}.fixtures.json | tar -xf - -C "$work"
mapfile -d '' -t keys < <(find "$root/gateway/keys/src/main/java" -name '*.java' -print0 | sort -z)

# Use the Android SDK implementations to exercise the real A5 result parser on the JVM.
java -m jdk.compiler/com.sun.tools.javac.Main -source 17 -target 17 -cp "$platform" -d "$work/classes" \
    "${keys[@]}" "$gateway/WireValues.java" "$gateway/keys/LifeDeviceEnrollment.java" \
    "$session/gateway/keys/SiteGrantSignatures.java" \
    "$session/browser/siteaccess/"{SiteGrant,SignedSiteGrant,SealedSiteGrantFile,SiteGrantStore,SiteAccessCoordinator}.java \
    "$session/browser/session/SiteAccessResultEnvelope.java" "$a5_fixture" "$here/SiteAccessResultContractTest.java" \
    "$android_sources/android/util/"{JsonReader,JsonScope,JsonToken,MalformedJsonException}.java \
    "$android_sources/android/ravenwood/annotation/RavenwoodKeepWholeClass.java" \
    "$android_sources/com/android/internal/util/StringPool.java" \
    "$android_sources/org/json/"{JSON,JSONArray,JSONException,JSONObject,JSONStringer,JSONTokener}.java \
    "$android_sources/android/annotation/SystemApi.java" "$android_sources/android/compat/annotation/UnsupportedAppUsage.java" \
    "$android_sources/libcore/api/IntraCoreApi.java" "$android_sources/libcore/util/"{NonNull,Nullable}.java

java -cp "$work/classes:$platform" io.github.mymayankyadav.lemma.browser.session.SiteAccessResultContractTest \
    "$work/contracts/v2"
