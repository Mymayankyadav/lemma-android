#!/usr/bin/env bash
set -euo pipefail

fixture_root=$(cd "$(dirname "$0")" && pwd)
checkout=$(git -C "$fixture_root" rev-parse --show-toplevel)
stage=$(mktemp -d)
trap 'rm -rf -- "$stage"' EXIT

# Use the same app shell, Gradle wrapper, and locked Capacitor dependencies as the APK build.
git -C "$checkout" archive HEAD android app/browser capacitor.config.json package.json package-lock.json | tar -xf - -C "$stage"
cd "$stage"
npm ci

# Capacitor sync needs a web asset entry point to generate the plugin Gradle files.
mkdir -p dist-android/lemma
cat > dist-android/index.html <<'HTML'
<!doctype html><html lang="en"><head><meta charset="utf-8"><title>Life bridge contract tests</title></head><body></body></html>
HTML
cp dist-android/index.html dist-android/lemma/index.html
./node_modules/.bin/cap sync android

cd android
./gradlew --no-daemon --console=plain --init-script "$fixture_root/android-contract.init.gradle" \
    -Dlemma.life.checkout="$checkout" :app:testCommunityDebugUnitTest \
    --tests 'io.github.mymayankyadav.lemma.bridge.*'
