#!/usr/bin/env bash
set -euo pipefail

if [[ $# != 2 ]]; then
  echo 'Usage: bash stage-mini-watch-assets.sh <prepared-kit-guard-extension> <generated-assets-directory>' >&2
  exit 2
fi

guard_extension=$1
output=$2
view="$guard_extension/view/lemma-view"
page_map="$guard_extension/pagemap/lemma-page-map"

mkdir -p -- "$output"
staging=$(mktemp -d "$output/.lemma-view-XXXXXX")
trap 'rm -rf -- "$staging"' EXIT

cp -R -- "$view" "$staging/lemma-view"
cp -- "$guard_extension/guard/src/main/assets/lemma-guard/guard.mjs" \
  "$page_map/privacy.js" "$page_map/page-map.js" "$staging/lemma-view/"

rm -rf -- "$output/lemma-view"
mv -- "$staging/lemma-view" "$output/lemma-view"
