#!/usr/bin/env bash
set -euo pipefail
here=$(cd -- "$(dirname -- "$0")" && pwd)
root=$(git -C "$here" rev-parse --show-toplevel)
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
session="$root/app/browser/session/src/main/java"
keys="$root/gateway/keys/src/main/java"
java -m jdk.compiler/com.sun.tools.javac.Main -source 17 -target 17 -d "$work" \
    -sourcepath "$session:$keys" "$root/tests/android/canary/java/io/github/mymayankyadav/lemma/browser/siteaccess/ProvenanceAuditChecks.java"
java -cp "$work" io.github.mymayankyadav.lemma.browser.siteaccess.ProvenanceAuditChecks "$work"
