#!/usr/bin/env bash
set -euo pipefail
contract=${1:?Pass the published OS-L91 fixture Markdown}
json=${LEMMA_JSON_JAR:?Use the verified org.json:json:20240303 Android unit test library}
out=$(mktemp -d)
trap 'rm -rf -- "$out"' EXIT
pair=$(node - "$contract" <<'JS'
const assert = require('node:assert/strict')
const source = require('node:fs').readFileSync(process.argv[2], 'utf8')
const sample = source.match(/\x60{3}json\s*([^\n]+)\s*\x60{3}/)?.[1]
assert(sample)
const {task,run} = JSON.parse(sample)
assert(source.includes('/life?section=workflows&task=' + task + '&run=' + run))
process.stdout.write(sample)
JS
)
javac -cp "$json" -d "$out" android/app/src/main/java/io/github/mymayankyadav/lemma/bridge/SearchRunAdapter.java \
  tests/android/java/A48RunContract.java
java -cp "$out:$json" io.github.mymayankyadav.lemma.bridge.A48RunContract "$pair"
