#!/usr/bin/env bash
set -euo pipefail

# Run the embedded and standalone asset tasks at the shipping Kit pin without an Android SDK.
: "${LEMMA_BROWSER_KIT_REPOSITORY:?Set this to a local checkout of the pinned lemma-browser}"
: "${GRADLE:?Set this to a Gradle 8.13 executable}"
test_dir=$(cd -- "$(dirname -- "$0")" && pwd)
fixture=$(mktemp -d "${TMPDIR:-/tmp}/a19-assets-XXXXXX")
trap 'rm -rf -- "$fixture"' EXIT
pin=$(< "$test_dir/../../kit.sha")
kit=$(bash "$test_dir/../prepare-kit.sh" "$fixture/kit-cache" --offline)
mkdir -p "$fixture"/{installed,upstream}/browser-core "$fixture/installed/guard-extension" "$fixture/tmp"
git -C "$LEMMA_BROWSER_KIT_REPOSITORY" archive "$pin" secure-fill guard-extension/pagemap     | tar -xf - -C "$fixture/upstream"
# A20's owner-open adapter has two page-map changes in the embedded host.
git -C "$fixture/upstream" apply \
    --include='guard-extension/pagemap/lemma-page-map/bridge.js' \
    --include='guard-extension/pagemap/lemma-page-map/owned-request.js' \
    "$test_dir/../kit-owner-open.patch"
ln -s "$kit/secure-fill" "$fixture/installed/secure-fill"
ln -s "$kit/guard-extension/pagemap" "$fixture/installed/guard-extension/pagemap"

for mode in installed upstream; do
    project="$fixture/$mode"
    printf "rootProject.name = '%s'\ninclude ':browser-core'\n" "$mode" > "$project/settings.gradle"
    # Standalone testing/sample configuration is unrelated to the asset task.
    if [[ $mode == upstream ]]; then
        sed '/^\/\/ BF2 registers/,$d' "$project/secure-fill/build.gradle" > "$project/secure-fill/asset-task.gradle"
        task_script=asset-task.gradle
    else
        task_script=build.gradle
    fi
    printf "apply from: rootProject.file('secure-fill/%s')\n" "$task_script" > "$project/browser-core/build.gradle"
    JAVA_OPTS="-Djava.io.tmpdir=$fixture/tmp" "$GRADLE" --offline --no-daemon --console=plain -g "$fixture/gradle-home" \
        "-Dorg.gradle.jvmargs=-Xmx128m -Djava.io.tmpdir=$fixture/tmp" -Dorg.gradle.vfs.watch=false \
        -p "$project" :browser-core:secureFillPageMapAssets
done

assets=browser-core/build/generated/b23/assets
diff -r "$fixture/installed/$assets" "$fixture/upstream/$assets"
count=$(find "$fixture/installed/$assets" -type f | wc -l)
printf 'Installed secure-fill assets match the pinned Kit with the owner-open adapter (%s files)\n' "$count"
