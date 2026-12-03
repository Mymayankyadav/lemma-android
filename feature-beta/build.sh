#!/usr/bin/env bash
set -euo pipefail
if [[ $# != 2 ]] && [[ $# != 5 || "$3" != --appearance ]]; then
  printf 'Usage: bash feature-beta/build.sh PINNED_CORE_CHECKOUT OUTPUT_DIRECTORY [--appearance A15_CHECKOUT GRADLE_8_13]\n' >&2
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
appearance=false
artifact=Lemma-Feature-Canary
if [[ $# == 5 ]]; then
  appearance=true
  artifact=Lemma-Appearance-Canary
  a15=$(cat "$kit/appearance/a15.sha")
  test "$(git -C "$4" rev-parse HEAD)" = "$a15"
  mkdir -p "$stage/a15"
  git -C "$4" archive "$a15" app/theme res/font | tar -xf - -C "$stage/a15"
  theme="$stage/a15/app/theme"
  cp "$kit/appearance/theme/CanaryAppearanceView.kt" \
    "$theme/src/main/kotlin/io/github/mymayankyadav/lemma/theme/"
  "$5" --version | grep -Fx 'Gradle 8.13'
  python3 "$kit/appearance/variant.py" aar "$theme"
  "$5" -p "$theme" --no-daemon --dependency-verification strict :assembleDebug
  aar="$theme/build/outputs/aar/lemma-native-theme-debug.aar"
  digest=$(sha256sum "$aar" | cut -d' ' -f1)
fi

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
  if "$appearance"; then
    python3 "$kit/appearance/variant.py" source src
  fi
  npm ci --no-audit --no-fund
  node scripts/generate-icons.mjs
  node_modules/.bin/tsc -b
  node_modules/.bin/vite build --mode android --outDir dist-android/lemma --emptyOutDir
  python3 "$kit/configure.py" bundle dist-android/lemma/index.html
  node scripts/android-web.mjs
  if "$appearance"; then
    # Compile the pinned exporter/importer into the companion APK only.
    cp "$kit/appearance/test/"pad-fixture.{ts,config.mjs} .
    node_modules/.bin/vite build --config pad-fixture.config.mjs --outDir "$stage/pad-tests" --emptyOutDir
  fi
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
if "$appearance"; then
  python3 "$kit/appearance/variant.py" host "$app/android" "$theme"
  cp "$stage/pad-tests/pad-fixture.js" "$host/src/androidTest/assets/"
  mkdir -p "$host/libs"
  cp "$aar" "$host/libs/appearance.aar"
  printf '%s  %s\n' "$digest" "$host/libs/appearance.aar" | sha256sum --check
fi
if ! (cd "$app/android" && ./gradlew --no-daemon --dependency-verification strict \
    :app:lintDebug :app:assembleDebug :app:assembleDebugAndroidTest); then
  lint="$host/build/reports/lint-results-debug.html"
  if [[ -f "$lint" ]]; then cp "$lint" "$output/lint-results-debug.html"; fi
  exit 1
fi

apk="$host/build/outputs/apk/debug/app-debug.apk"
test_apk="$host/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
"$tools/aapt" dump badging "$apk" > "$stage/badging.txt"
"$ANDROID_HOME/cmdline-tools/latest/bin/apkanalyzer" manifest print "$apk" > "$stage/manifest.xml"
if "$appearance"; then
  python3 "$kit/appearance/variant.py" apk "$apk" "$stage/badging.txt" "$stage/manifest.xml" "$theme"
  (cd "$app/android" && ./gradlew --no-daemon --dependency-verification strict \
     :app:dependencies --configuration debugRuntimeClasspath) > "$output/runtime.txt"
else
  python3 "$kit/configure.py" apk "$apk"
  python3 "$verify" apk "$stage/badging.txt"
  python3 "$verify" manifest "$stage/manifest.xml"
fi
"$tools/apksigner" verify --print-certs "$apk" > "$stage/signer.txt"
"$tools/apksigner" verify --print-certs "$test_apk" > "$stage/test-signer.txt"
cmp "$stage/signer.txt" "$stage/test-signer.txt"

cp "$apk" "$output/$artifact.apk"
cp "$test_apk" "$output/$artifact-Test.apk"
cp "$stage/manifest.xml" "$stage/signer.txt" "$output/"
cp "$host/build/reports/lint-results-debug.html" "$output/"
printf '{\n  "android": "%s",\n  "androidBase": "%s",\n  "core": "%s"' \
  "$android" "$base" "$core" > "$output/sources.json"
if "$appearance"; then
  printf ',\n  "a15": "%s",\n  "a15AarSha256": "%s"' "$a15" "$digest" >> "$output/sources.json"
fi
printf '\n}\n' >> "$output/sources.json"
(cd "$output" && sha256sum "$artifact.apk" "$artifact-Test.apk" > SHA256SUMS && cat SHA256SUMS)
