#!/usr/bin/env bash
# The two packages the signed-in walk installs: the debug walk build of the app, with the web app of the core checkout its
# server runs, and the instrumentation test APK that holds the walk's helpers (walk/signed-in/android).
#   bash walk/signed-in/apk.sh --core <core checkout> --out <folder>
# The app is built as scripts/build-community-android.sh --canary-debug builds it, from the same files. One thing differs:
# that script packs the web release named in android/artifacts.lock, which can be older than the server under test.
set -euo pipefail
core= out=
while (($#)); do
  case "$1" in
    --core) core=$(realpath -e -- "$2"); shift 2 ;;
    --out) out=$(realpath -m -- "$2"); shift 2 ;;
    *) echo 'usage: apk.sh --core <core checkout> --out <folder>' >&2; exit 2 ;;
  esac
done
[[ -n $core && -n $out ]] || { echo 'usage: apk.sh --core <core checkout> --out <folder>' >&2; exit 2; }
repo=$(git -C "$(dirname "$0")" rev-parse --show-toplevel)
helpers=$repo/walk/signed-in/android
stage=$(mktemp -d)
trap 'rm -rf -- "$stage"' EXIT

git -C "$core" archive HEAD | tar -xf - -C "$stage"
rm -rf -- "$stage/android"
# The list of scripts/build-community-android.sh (walk/signed-in/test/apk.test.mjs compares them).
git -C "$repo" archive HEAD android app/browser app/lookup gateway health usage mail bridge beta/host/src/main beta/web \
  capacitor.config.json package.json package-lock.json tests \
  scripts/android-icons.mjs scripts/android-web.mjs scripts/build-community-android.sh scripts/generate-icons.mjs \
  scripts/brand/android-colors.mjs scripts/brand/lemma-mark.mjs | tar -xf - -C "$stage"
printf '{\n  "schemaVersion": 1,\n  "sourceRevision": "%s",\n  "release": null\n}\n' "$(git -C "$core" rev-parse HEAD)" > "$stage/android/artifacts.lock"
kit=--online
[[ -z ${LEMMA_BROWSER_KIT_REPOSITORY:-} ]] || kit=--offline
bash "$stage/app/browser/session/prepare-kit.sh" "$stage/android/.gradle/browser-kit" "$kit" > /dev/null

cd "$stage"
npm ci --no-audit --no-fund
npm run build:android
cd android
# ${WALK_GRADLE_ARGS}: for a small machine, for example "--max-workers=2".
# shellcheck disable=SC2086
GITHUB_RUN_NUMBER=0 ./gradlew --no-daemon ${WALK_GRADLE_ARGS:-} -PlemmaCanaryDeviceFixtures=true "-PsignedInWalk=$helpers" \
  --init-script "$helpers/test-apk.init.gradle" :app:assembleCanaryDebug :app:assembleCanaryDebugAndroidTest

app=app/build/outputs/apk/canary/debug/app-canary-debug.apk
tests=app/build/outputs/apk/androidTest/canary/debug/app-canary-debug-androidTest.apk
# The helpers belong to the test APK alone.
if unzip -p "$app" 'classes*.dex' | grep -aq 'Lio/github/mymayankyadav/lemma/walk/'; then
  echo '::error::signed-in walk: the app contains the walk'"'"'s test helpers' >&2
  exit 1
fi
unzip -p "$tests" 'classes*.dex' | grep -aq 'Lio/github/mymayankyadav/lemma/walk/WalkProbe;' ||
  { echo '::error::signed-in walk: the test APK lacks the walk'"'"'s helpers' >&2; exit 1; }
mkdir -p "$out"
cp "$app" "$out/lemma-walk.apk"
cp "$tests" "$out/lemma-walk-tests.apk"
printf '{\n  "android": "%s",\n  "web": "%s"\n}\n' "$(git -C "$repo" rev-parse HEAD)" "$(git -C "$core" rev-parse HEAD)" > "$out/sources.json"
cat "$out/sources.json"
sha256sum "$out"/*.apk
