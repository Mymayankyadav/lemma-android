#!/usr/bin/env bash
# Run the Kit's report of the mini's surface on the host. mini-surface/ stands in for Android's views.
set -euo pipefail
kit=$(cd "${1:?Supply the prepared Kit checkout}" && pwd)
here=$(cd "$(dirname "$0")" && pwd)
classes=$(mktemp -d)
trap 'rm -rf -- "$classes"' EXIT
mini="$kit/browser-shell/mini/src/main/java/org/lemma/browser/shell/mini"
kotlinc -jvm-target 17 -nowarn -d "$classes" "$here/mini-surface/"*.kt "$here/A58MiniSurfaceTest.kt" \
    "$mini/MiniSurfaceReports.kt"
kotlin -cp "$classes" org.lemma.browser.shell.mini.A58MiniSurfaceTestKt
# The mini listens for its TextureView before GeckoView makes one.
grep -A1 -F 'MiniSurfaceReports.install(this)' "$mini/MiniBrowserView.kt" | grep -qF 'setViewBackend(GeckoView.BACKEND_TEXTURE_VIEW)' ||
    { echo 'MiniBrowserView does not wrap the listener of its TextureView' >&2; exit 1; }
