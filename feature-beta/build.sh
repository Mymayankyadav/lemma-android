#!/usr/bin/env bash
set -euo pipefail
if [[ $# != 2 ]]; then
  printf 'Usage: bash feature-beta/build.sh PINNED_CORE_CHECKOUT OUTPUT_DIRECTORY\n' >&2
  exit 2
fi

repo=$(git -C "$(dirname -- "$0")" rev-parse --show-toplevel)
android=$(git -C "$repo" rev-parse HEAD)
base=9068b54f82451843c454a6e5bdba966010bd7511
git -C "$repo" merge-base --is-ancestor "$base" "$android"
core_checkout=$(cd -- "$1" && pwd)
mkdir -p -- "$2"
output=$(cd -- "$2" && pwd)
: "${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK directory}"
tools="$ANDROID_HOME/build-tools/36.0.0"

stage=$(mktemp -d)
trap 'rm -rf -- "$stage"' EXIT
mkdir -p "$stage/packaging" "$stage/app"
git -C "$repo" archive "$android" feature-beta beta/verify.py beta/host/settings.gradle \
  android/gradle android/gradlew \
  | tar -xf - -C "$stage/packaging"
kit="$stage/packaging/feature-beta"
base_host="$stage/packaging/beta/host"
verify="$stage/packaging/beta/verify.py"
core=$(cat "$kit/core.sha")
[[ "$core" =~ ^[0-9a-f]{40}$ ]]
[[ $(git -C "$core_checkout" rev-parse HEAD) == "$core" ]]

# Stage tracked build inputs only. Core's web-service configuration is outside this archive.
git -C "$core_checkout" archive "$core" public scripts src supabase/functions/_shared \
  assets.manifest.json index.html package.json package-lock.json tsconfig.json vite.config.ts \
  android/build.gradle android/variables.gradle android/gradle.properties | tar -xf - -C "$stage/app"
app="$stage/app"
(
  cd "$app"
  for variable in "${!VITE_@}"; do unset "$variable"; done
  cp "$kit/web/canary-back.ts" src/platform/
  python3 "$kit/configure.py" source src
  npm ci --no-audit --no-fund
  node scripts/generate-icons.mjs
  node_modules/.bin/tsc -b
  node_modules/.bin/vite build --mode android --outDir dist-android/lemma --emptyOutDir
  python3 "$kit/configure.py" bundle dist-android/lemma/index.html
  node scripts/android-web.mjs
)

host="$app/android/app"
assets="$host/src/main/assets"
mkdir -p "$assets"
cp -R "$stage/packaging/android/gradle" "$app/android/"
cp "$stage/packaging/android/gradlew" "$app/android/gradlew"
cp "$base_host/settings.gradle" "$app/android/settings.gradle"
cp "$kit/host/build.gradle" "$host/build.gradle"
cp -R "$kit/host/src/." "$host/src/"
cp "$kit/host/capacitor.config.json" "$assets/"
printf '[]\n' > "$assets/capacitor.plugins.json"
mv "$app/dist-android" "$assets/public"
if ! (cd "$app/android" && ./gradlew --no-daemon :app:lintDebug :app:assembleDebug :app:assembleDebugAndroidTest); then
  lint="$host/build/reports/lint-results-debug.html"
  if [[ -f "$lint" ]]; then cp "$lint" "$output/lint-results-debug.html"; fi
  exit 1
fi

apk="$host/build/outputs/apk/debug/app-debug.apk"
test_apk="$host/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
python3 "$kit/configure.py" apk "$apk"
"$tools/aapt" dump badging "$apk" > "$stage/badging.txt"
python3 "$verify" apk "$stage/badging.txt"
"$ANDROID_HOME/cmdline-tools/latest/bin/apkanalyzer" manifest print "$apk" > "$stage/manifest.xml"
python3 "$verify" manifest "$stage/manifest.xml"
"$tools/apksigner" verify --print-certs "$apk" > "$stage/signer.txt"
"$tools/apksigner" verify --print-certs "$test_apk" > "$stage/test-signer.txt"
cmp "$stage/signer.txt" "$stage/test-signer.txt"

cp "$apk" "$output/Lemma-Feature-Canary.apk"
cp "$test_apk" "$output/Lemma-Feature-Canary-Test.apk"
cp "$stage/manifest.xml" "$stage/signer.txt" "$output/"
cp "$host/build/reports/lint-results-debug.html" "$output/"
printf '{\n  "android": "%s",\n  "androidBase": "%s",\n  "core": "%s"\n}\n' \
  "$android" "$base" "$core" > "$output/sources.json"
(cd "$output" && sha256sum Lemma-Feature-Canary.apk Lemma-Feature-Canary-Test.apk > SHA256SUMS && cat SHA256SUMS)
