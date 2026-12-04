#!/usr/bin/env bash
set -euo pipefail

if [[ $# -lt 1 || $# -gt 2 || ($# == 2 && $2 != --checks) ]]; then
  echo "Usage: bash scripts/build-community-android.sh <output.apk> [--checks]" >&2
  exit 2
fi

repo=$(git -C "$(dirname "$0")" rev-parse --show-toplevel)
android_source=$(git -C "$repo" rev-parse HEAD)
upstream=8df847d5040d87ec4f8d7ce4cb77a10b8f888c2e
firebase_blob=40fa0092da0e3107953b8b7531ad1755fcc8d545
output=$(realpath -m "$1")
checks=${2:-}
stage=$(mktemp -d)
trap 'rm -rf -- "$stage"' EXIT

# Use the locked public web source and the Android files from the tested commit.
git -C "$stage" init -q
git -C "$stage" fetch --no-tags --depth=1 https://github.com/Mymayankyadav/lemma.git "$upstream"
test "$(git -C "$stage" rev-parse FETCH_HEAD)" = "$upstream"
git -C "$stage" checkout --detach --quiet "$upstream"
git -C "$stage" rm -r --quiet android
git -C "$repo" archive "$android_source" android artifacts.lock buildSrc gradle capacitor.config.json package.json package-lock.json \
  scripts/android-icons.mjs scripts/android-web.mjs scripts/generate-icons.mjs \
  scripts/brand/android-colors.mjs scripts/brand/lemma-mark.mjs | tar -xf - -C "$stage"

# Supply the upstream public Firebase client config only to the disposable build.
firebase_path=android/app/firebase.properties
test "$(git -C "$stage" rev-parse "$upstream:$firebase_path")" = "$firebase_blob"
git -C "$stage" cat-file blob "$firebase_blob" > "$stage/$firebase_path"

# The existing source checkout supplies the public Firebase config and the legacy bridge tests.
# A release pin replaces the web inputs to Gradle without changing those test fixtures.
read -r web_mode web_revision < <(cd "$stage" && node --input-type=module -e '
  import { readFileSync } from "node:fs";
  import { readLock } from "./buildSrc/lemma-artifacts.mjs";
  const { release, sourceRevision } = readLock(readFileSync("artifacts.lock", "utf8"));
  console.log(release ? "release" : "source", sourceRevision);
')
if [[ $web_mode == source && $web_revision != "$upstream" ]]; then
  echo "The bootstrap source pin does not match the community build source" >&2
  exit 1
fi

(
  cd "$stage"
  npm ci
  if [[ $checks == --checks ]]; then
    node --test buildSrc/lemma-artifacts.test.mjs android/app/src/test/js/bridge-compatibility.test.mjs
    ./node_modules/.bin/vitest run tests/unit/android --exclude tests/unit/android/android-shell.test.ts
  fi
  if [[ $web_mode == release ]]; then
    node scripts/generate-icons.mjs
    node scripts/brand/android-colors.mjs
    node scripts/android-icons.mjs
    # Sync generates native plugin metadata. Gradle takes the web assets from the verified release.
    install -D -m 0644 index.html dist-android/index.html
    ./node_modules/.bin/cap sync android
  else
    npm run build:android
  fi
  cd android
  tasks=()
  if [[ $checks == --checks ]]; then
    tasks+=(:app:testCommunityDebugUnitTest :app:lintCommunityDebug)
  fi
  GITHUB_RUN_NUMBER=0 ./gradlew --no-daemon "${tasks[@]}" :app:assembleCommunityDebug
)

mkdir -p "$(dirname "$output")"
if [[ $checks == --checks ]]; then
  mkdir -p "$output.reports/junit"
  cp "$stage/android/app/build/test-results/testCommunityDebugUnitTest/"TEST-*.xml "$output.reports/junit/"
  cp "$stage/android/app/build/reports/lint-results-communityDebug.html" "$output.reports/"
fi
cp "$stage/android/app/build/outputs/apk/community/debug/app-community-debug.apk" "$output"
printf '{\n  "android": "%s",\n  "upstreamWeb": "%s"\n}\n' "$android_source" "$web_revision" > "$output.sources.json"
printf 'Android source %s\nWeb source %s\n' "$android_source" "$web_revision"
sha256sum "$output"
