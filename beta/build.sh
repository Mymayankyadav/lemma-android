#!/usr/bin/env bash
set -euo pipefail
if [[ $# != 2 ]]; then
  printf 'Usage: %s UPSTREAM_CHECKOUT OUTPUT_DIRECTORY\n' "$0" >&2
  exit 2
fi
beta=$(cd -- "$(dirname -- "$0")" && pwd)
source_checkout=$(cd -- "$1" && pwd)
mkdir -p -- "$2"
output=$(cd -- "$2" && pwd)
pin=$(cat "$beta/upstream.sha")
money=8df847d5040d87ec4f8d7ce4cb77a10b8f888c2e
[[ "$pin" =~ ^[0-9a-f]{40}$ ]]
[[ $(git -C "$source_checkout" rev-parse HEAD) == "$pin" ]]
git -C "$source_checkout" merge-base --is-ancestor "$money" "$pin"
python3 "$beta/verify.py" web "$beta/web"

: "${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK directory}"
tools="$ANDROID_HOME/build-tools/36.0.0"
build=$(mktemp -d)
trap 'rm -rf -- "$build"' EXIT
# Read tracked files from the verified commit, independently of its worktree state.
git -C "$source_checkout" archive "$pin" package.json package-lock.json android/build.gradle \
  android/variables.gradle android/gradle.properties android/gradle android/gradlew | tar -x -C "$build"
(cd "$build" && npm ci --ignore-scripts --omit=dev --no-audit --no-fund)

app="$build/android/app"
assets="$app/src/main/assets"
mkdir -p "$assets/public/lemma"
cp "$beta/host/settings.gradle" "$build/android/settings.gradle"
cp "$beta/host/build.gradle" "$app/build.gradle"
cp -R "$beta/host/src/." "$app/src/"
cp "$beta/host/capacitor.config.json" "$assets/capacitor.config.json"
printf '[]\n' > "$assets/capacitor.plugins.json"
cp -R "$beta/web/." "$assets/public/lemma/"
# Capacitor's extensionless /lemma/ request serves public/index.html.
cp "$beta/web/index.html" "$assets/public/index.html"
(cd "$build/android" && ./gradlew --no-daemon :app:assembleDebug)

apk="$app/build/outputs/apk/debug/app-debug.apk"
python3 "$beta/verify.py" assets "$apk"
"$tools/aapt" dump badging "$apk" > "$build/badging.txt"
python3 "$beta/verify.py" apk "$build/badging.txt"
"$ANDROID_HOME/cmdline-tools/latest/bin/apkanalyzer" manifest print "$apk" > "$build/manifest.xml"
python3 "$beta/verify.py" manifest "$build/manifest.xml"
cp "$build/manifest.xml" "$output/manifest.xml"
"$tools/apksigner" verify --print-certs "$apk" > "$output/signer.txt"
cp "$apk" "$output/Lemma-Canary-Beta1.apk"
printf '%s\n' "$pin" > "$output/upstream.sha"
(cd "$output" && sha256sum Lemma-Canary-Beta1.apk > SHA256SUMS)
