#!/usr/bin/env bash
set -euo pipefail

here=$(cd -- "$(dirname -- "$0")" && pwd)
root=$(git -C "$here" rev-parse --show-toplevel)
sources="$root/app/browser/session/src/main/java/io/github/mymayankyadav/lemma"
keys="$root/gateway/keys/src/main/java/io/github/mymayankyadav/lemma/gateway/keys"
test_sources="$root/tests/android/canary/java/io/github/mymayankyadav/lemma"
tests="$test_sources/browser/siteaccess"
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT

# These are production classes, with only Android view/Keystore providers excluded.
# The tests supply cryptographic keys and clocks at those external boundaries.
java -m jdk.compiler/com.sun.tools.javac.Main -source 17 -target 17 -d "$work" \
    "$keys/LocalKeyRegistration.java" "$keys/RulesRelaxationStatement.java" \
    "$sources/gateway/keys/SiteGrantSignatures.java" \
    "$sources/gateway/keys/SiteGrantPromptFocus.java" \
    "$sources/browser/siteaccess/SiteGrant.java" \
    "$sources/browser/siteaccess/SignedSiteGrant.java" \
    "$sources/browser/siteaccess/SiteGrantSigner.java" \
    "$sources/browser/siteaccess/SealedSiteGrantFile.java" \
    "$sources/browser/siteaccess/SiteGrantStore.java" \
    "$sources/browser/siteaccess/SiteAccessCoordinator.java" \
    "$sources/browser/siteaccess/SiteAccessApprovalDecision.java" \
    "$test_sources/gateway/keys/SiteGrantPromptFocusTest.java" \
    "$tests/SiteAccessApprovalDecisionTest.java" \
    "$tests/SiteGrantStoreTest.java" \
    "$tests/SiteAccessCoordinatorTest.java"

python3 "$here/verify-api-floor.py" "$work"

java -Djava.io.tmpdir="$work" -cp "$work" \
    io.github.mymayankyadav.lemma.browser.siteaccess.SiteAccessApprovalDecisionTest
java -Djava.io.tmpdir="$work" -cp "$work" \
    io.github.mymayankyadav.lemma.gateway.keys.SiteGrantPromptFocusTest
java -Djava.io.tmpdir="$work" -cp "$work" \
    io.github.mymayankyadav.lemma.browser.siteaccess.SiteGrantStoreTest "$here/vectors/b27-site-grant-v1.properties"
java -Djava.io.tmpdir="$work" -cp "$work" \
    io.github.mymayankyadav.lemma.browser.siteaccess.SiteAccessCoordinatorTest
