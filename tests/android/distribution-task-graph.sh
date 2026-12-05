#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")/../../android"
gradle_options=("$@")

task_graph() {
  local graph
  if ! graph=$(./gradlew --console=plain --dry-run "${gradle_options[@]}" "$@" 2>&1); then
    printf '%s\n' "$graph" >&2
    return 1
  fi
  printf '%s\n' "$graph"
}

assert_scheduled() {
  if ! grep -Fxq -- ":app:$2 SKIPPED" <<< "$1"; then
    printf 'Expected :app:%s in the Gradle task graph\n' "$2" >&2
    exit 1
  fi
}

aggregates=$(task_graph :app:assemble :app:assembleRelease :app:bundle :app:bundleRelease)
for task in assembleCommunityDebug assembleCommunityRelease bundleCommunityDebug bundleCommunityRelease; do
  assert_scheduled "$aggregates" "$task"
done
if grep -qE '^:app:[^ ]*Canary' <<< "$aggregates"; then
  printf 'An aggregate packaging task schedules the canary distribution\n' >&2
  exit 1
fi

for task in assembleCanaryRelease bundleCanaryRelease; do
  graph=$(task_graph ":app:$task")
  assert_scheduled "$graph" validateCanaryReleaseSigning
done

manifests=$(task_graph :app:checkDistributionManifests)
assert_scheduled "$manifests" processCommunityDebugMainManifest
assert_scheduled "$manifests" processCanaryReleaseMainManifest
if grep -Fxq ':app:validateCanaryReleaseSigning SKIPPED' <<< "$manifests"; then
  printf 'Manifest checks require canary signing credentials\n' >&2
  exit 1
fi

printf 'Android distribution task graph OK\n'
