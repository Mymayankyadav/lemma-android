#!/usr/bin/env bash
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
src="$root/src/main/java/io/github/mymayankyadav/lemma/gateway"
classes=$(mktemp -d)
trap 'rm -rf -- "$classes"' EXIT
# This state machine deliberately has no Android or JSON dependency.
javac --release 17 -d "$classes" "$src"/SiteAccessLease{,Client}.java "$root/test/SiteAccessLeaseClientTest.java"
java -cp "$classes" io.github.mymayankyadav.lemma.gateway.SiteAccessLeaseClientTest
