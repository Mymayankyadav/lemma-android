#!/usr/bin/env bash
set -euo pipefail

usage() {
  echo "Usage: bash scripts/build-community-android.sh <output.apk> [--canary | --canary-debug | --release] [--checks]" >&2
  exit 2
}

[[ $# -ge 1 && -n $1 && $1 != --* ]] || usage
output_arg=$1
shift
canary=false
canary_debug=false
release=false
checks=false
for option in "$@"; do
  case "$option" in
    --canary) [[ $canary == false && $canary_debug == false && $release == false ]] || usage; canary=true ;;
    # The phone walk (.github/workflows/phone-walk.yml): Canary sources, debuggable and debug-signed, so the WebView can be driven.
    --canary-debug) [[ $canary == false && $canary_debug == false && $release == false ]] || usage; canary_debug=true ;;
    --release) [[ $canary == false && $canary_debug == false && $release == false ]] || usage; release=true ;;
    --checks) [[ $checks == false ]] || usage; checks=true ;;
    *) usage ;;
  esac
done
[[ $canary_debug == true && $checks == true ]] && usage

variant=CommunityDebug
reports_variant=communityDebug
apk_path=community/debug/app-community-debug.apk
signing_target=
production_digest=fcd9af06d1e48061346f73a6009f6ef8f127c46a667e0e8f80414e38236b5196
if [[ $canary == true ]]; then
  variant=CanaryRelease
  reports_variant=canaryRelease
  apk_path=canary/release/app-canary-release.apk
  signing_target=Canary
elif [[ $canary_debug == true ]]; then
  variant=CanaryDebug
  reports_variant=canaryDebug
  apk_path=canary/debug/app-canary-debug.apk
elif [[ $release == true ]]; then
  variant=CommunityRelease
  reports_variant=communityRelease
  apk_path=community/release/app-community-release.apk
  signing_target='Community release'
fi

if [[ -n $signing_target ]]; then
  missing=()
  for name in ANDROID_KEYSTORE_FILE ANDROID_KEYSTORE_PASSWORD ANDROID_KEY_ALIAS ANDROID_KEY_PASSWORD; do
    [[ -n ${!name:-} ]] || missing+=("$name")
  done
  if ((${#missing[@]})); then
    for name in "${missing[@]}"; do
      printf '%s signing requires %s\n' "$signing_target" "$name" >&2
    done
    exit 2
  fi
  if [[ ! ${GITHUB_RUN_NUMBER:-} =~ ^0*[1-9][0-9]*$ ]]; then
    printf 'GITHUB_RUN_NUMBER must be a positive integer for %s builds\n' "${signing_target,,}" >&2
    exit 2
  fi
  if [[ ! -f $ANDROID_KEYSTORE_FILE || ! -r $ANDROID_KEYSTORE_FILE ]]; then
    echo 'ANDROID_KEYSTORE_FILE must be a readable keystore file' >&2
    exit 2
  fi
  signing_file=$(realpath -e -- "$ANDROID_KEYSTORE_FILE")
  signing_store_password=$ANDROID_KEYSTORE_PASSWORD
  signing_alias=$ANDROID_KEY_ALIAS
  signing_key_password=$ANDROID_KEY_PASSWORD
fi
# Pass signing credentials only to tools that need them. The debug checks assemble an unsigned release.
unset ANDROID_KEYSTORE_FILE ANDROID_KEYSTORE_PASSWORD ANDROID_KEY_ALIAS ANDROID_KEY_PASSWORD

if [[ -n $signing_target ]]; then
  if ! expected_digest=$(
    ANDROID_KEYSTORE_PASSWORD="$signing_store_password" \
      "${JAVA_HOME:+$JAVA_HOME/bin/}keytool" -exportcert -keystore "$signing_file" \
      -storepass:env ANDROID_KEYSTORE_PASSWORD -alias "$signing_alias" | sha256sum
  ); then
    printf 'Could not read the requested %s signing certificate\n' "${signing_target,,}" >&2
    exit 1
  fi
  expected_digest=${expected_digest%% *}
  if [[ $release == true && $expected_digest != "$production_digest" ]]; then
    echo 'Community release signing certificate does not match the pinned production certificate' >&2
    exit 1
  fi

  sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
  apksigner=
  if [[ -n $sdk ]]; then
    while IFS= read -r -d '' candidate; do
      if [[ -f $candidate && -x $candidate ]]; then
        apksigner=$candidate
        break
      fi
    done < <(printf '%s\0' "$sdk"/build-tools/*/apksigner | sort -zVr)
  fi
  if [[ -z $apksigner ]] && ! apksigner=$(command -v apksigner); then
    printf '%s verification requires apksigner from the Android SDK build-tools\n' "$signing_target" >&2
    exit 2
  fi
fi

repo=$(git -C "$(dirname "$0")" rev-parse --show-toplevel)
android_source=$(git -C "$repo" rev-parse HEAD)
upstream=8df847d5040d87ec4f8d7ce4cb77a10b8f888c2e
firebase_blob=40fa0092da0e3107953b8b7531ad1755fcc8d545
output=$(realpath -m -- "$output_arg")
stage=$(mktemp -d)
trap 'rm -rf -- "$stage"' EXIT

# Use the locked public web source and the Android files from the tested commit.
git -C "$stage" init -q
git -C "$stage" fetch --no-tags --depth=1 https://github.com/Mymayankyadav/lemma.git "$upstream"
test "$(git -C "$stage" rev-parse FETCH_HEAD)" = "$upstream"
git -C "$stage" checkout --detach --quiet "$upstream"
git -C "$stage" rm -r --quiet android
git -C "$repo" archive "$android_source" android app/browser app/lookup gateway health usage mail bridge beta/host/src/main beta/web \
  capacitor.config.json package.json package-lock.json tests \
  scripts/android-icons.mjs scripts/android-web.mjs scripts/build-community-android.sh scripts/generate-icons.mjs \
  scripts/brand/android-colors.mjs scripts/brand/lemma-mark.mjs | tar -xf - -C "$stage"
# The session host embeds current Kit; retain compatibility with archived pre-AF1 sources.
kit_preparer="$stage/app/browser/session/prepare-kit.sh"
[[ -f $kit_preparer ]] || kit_preparer="$stage/app/browser/prepare-kit.sh"
bash "$kit_preparer" "$stage/android/.gradle/browser-kit" --online > /dev/null

# The upstream public Firebase client config is for the community app.
if [[ $canary == false && $canary_debug == false ]]; then
  firebase_path=android/app/firebase.properties
  test "$(git -C "$stage" rev-parse "$upstream:$firebase_path")" = "$firebase_blob"
  git -C "$stage" cat-file blob "$firebase_blob" > "$stage/$firebase_path"
fi

(
  cd "$stage"
  npm ci
  if [[ $checks == true ]]; then
    ./node_modules/.bin/vitest run tests/unit/android --exclude tests/unit/android/android-shell.test.ts
    node mail/check-i9.mjs
  fi
  npm run build:android
  cd android
  tasks=()
  if [[ $checks == true ]]; then
    tasks+=(":app:test${variant}UnitTest" ":app:lint${variant}" :app:checkDistributionManifests)
    if [[ $canary == false ]]; then
      # Exercise the installed AF2 hosts without requiring a Canary signing key.
      tasks+=(:app:testCanaryReleaseUnitTest :app:lintCanaryRelease)
    fi
    tasks+=(:health:testDebugUnitTest :health:lintDebug :usage:testDebugUnitTest :usage:lintDebug
      :mail:testDebugUnitTest :mail:lintDebug)
    if [[ -z $signing_target ]]; then
      tasks+=(:app:assembleCommunityRelease)
    fi
  fi
  tasks+=(":app:assemble${variant}")
  if [[ -n $signing_target ]]; then
    ANDROID_KEYSTORE_FILE="$signing_file" ANDROID_KEYSTORE_PASSWORD="$signing_store_password" \
      ANDROID_KEY_ALIAS="$signing_alias" ANDROID_KEY_PASSWORD="$signing_key_password" \
      GITHUB_RUN_NUMBER="$GITHUB_RUN_NUMBER" ./gradlew --no-daemon "${tasks[@]}"
  elif [[ $canary_debug == true ]]; then
    # The canaryDebug variant exists only with the A24 device-fixture property; it adds no sources.
    GITHUB_RUN_NUMBER=0 ./gradlew --no-daemon -PlemmaCanaryDeviceFixtures=true "${tasks[@]}"
  else
    GITHUB_RUN_NUMBER=0 ./gradlew --no-daemon "${tasks[@]}"
  fi
)

apk="$stage/android/app/build/outputs/apk/$apk_path"
if [[ -n $signing_target ]]; then
  if ! verification=$("$apksigner" verify --print-certs "$apk"); then
    printf '%s APK signature verification failed\n' "$signing_target" >&2
    exit 1
  fi
fi
if [[ $release == true ]]; then
  # Keep one entry per APK signer. A source stamp certificate is separate from APK signing.
  mapfile -t signer_digests < <(
    sed -nE '/^Source Stamp Signer[: ]/d; s/^.+ certificate SHA-256 digest: (.*)$/\1/p' <<< "$verification"
  )
  if [[ ${#signer_digests[@]} != 1 || ${signer_digests[0],,} != "$production_digest" ]]; then
    echo 'Community release APK must have exactly one signer with the pinned production certificate' >&2
    exit 1
  fi
  printf 'Signer #1 certificate SHA-256 digest: %s\n' "$production_digest"
elif [[ $canary == true ]]; then
  # apksigner prints each signing certificate as "<signer> certificate DN: …" and "<signer> certificate SHA-256 digest: …".
  # Build-tools 36 and earlier name the signer "Signer #1"; build-tools 37 names it by scheme ("V3.0 Signer:",
  # "V2 Signer #2:", "V3.1 Signer …"). Read every signer line in either form: the APK passes only when no signer is a
  # debug certificate and every certificate digest is the requested key's.
  if grep -qiE '^.+ certificate DN: .*CN=Android Debug([,+]|$)' <<< "$verification"; then
    echo 'Canary APK was signed with an Android debug certificate' >&2
    exit 1
  fi
  certificate_digest=$(
    sed -nE 's/^.+ certificate SHA-256 digest: ([[:xdigit:]]{64})$/\1/p' <<< "$verification" | tr '[:upper:]' '[:lower:]' | sort -u
  )
  if [[ $certificate_digest != "$expected_digest" ]]; then
    echo 'Canary APK certificate does not match the requested signing key' >&2
    exit 1
  fi
  printf 'Signer #1 certificate SHA-256 digest: %s\n' "$certificate_digest"
fi

if [[ $checks == true ]]; then
  browser_expectation=--expect-disabled
  if [[ $canary == true ]]; then
    browser_expectation=--expect-enabled
  fi
  bash "$stage/app/browser/test/check.sh" --apk "$apk" "$browser_expectation"
fi

# Read the archived lock used by Gradle to identify the web assets in the APK.
web_source=$(
  cd "$stage"
  node --input-type=module -e '
    import { readFileSync } from "node:fs";
    import { readLock } from "./android/buildSrc/lemma-artifacts.mjs";
    const { release, sourceRevision } = readLock(readFileSync("android/artifacts.lock", "utf8"));
    console.log(release ? sourceRevision : process.argv[1]);
  ' "$upstream"
)

mkdir -p "$(dirname "$output")"
if [[ $checks == true ]]; then
  mkdir -p "$output.reports/junit"
  cp "$stage/android/app/build/test-results/test${variant}UnitTest/"TEST-*.xml "$output.reports/junit/"
  cp "$stage/android/app/build/reports/lint-results-${reports_variant}.html" "$output.reports/"
  for module in health usage mail; do
    mkdir -p "$output.reports/$module/junit"
    cp "$stage/$module/build/test-results/testDebugUnitTest/"TEST-*.xml "$output.reports/$module/junit/"
    cp "$stage/$module/build/reports/lint-results-debug.html" "$output.reports/$module/"
  done
  if [[ $canary == false ]]; then
    mkdir -p "$output.reports/canary/junit"
    cp "$stage/android/app/build/test-results/testCanaryReleaseUnitTest/"TEST-*.xml "$output.reports/canary/junit/"
    cp "$stage/android/app/build/reports/lint-results-canaryRelease.html" "$output.reports/canary/"
  fi
fi
cp "$apk" "$output"
printf '{\n  "android": "%s",\n  "upstreamWeb": "%s"\n}\n' "$android_source" "$web_source" > "$output.sources.json"
printf 'Android source %s\nWeb source %s\n' "$android_source" "$web_source"
sha256sum "$output"
