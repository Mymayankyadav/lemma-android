#!/usr/bin/env bash
set -euo pipefail

if [[ $# != 1 ]]; then
    echo 'Usage: bash app/browser/siteaccess/test/run-b27-interop.sh <lemma-browser-checkout>' >&2
    exit 2
fi
: "${KOTLIN_LIBS:?Set KOTLIN_LIBS to the existing Kotlin 2.2.21 compiler/runtime jar directory}"
test_root=$(cd -- "$(dirname -- "$0")" && pwd)
source_root="$test_root/../../session/src/main/java/io/github/mymayankyadav/lemma/browser/siteaccess"
adapter="$test_root/../../session/src/main/kotlin/io/github/mymayankyadav/lemma/browser/session/SiteAccessDependencyAdapter.kt"
kit=$(cd -- "$1" && pwd)
head=d3417a9042f16ad45fad49e7e3407c228c48e55e
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
mkdir "$work/browser" "$work/classes"
# The test always reads the reviewed B27 head. It never moves the installed Kit pin.
git -C "$kit" archive "$head" rules/src/main | tar -xf - -C "$work/browser"
java -m jdk.compiler/com.sun.tools.javac.Main -source 17 -target 17 -d "$work/classes" \
    "$source_root/SiteGrant.java" "$source_root/SignedSiteGrant.java"
mapfile -d '' -t sources < <(find "$work/browser/rules/src/main/kotlin" -name '*.kt' -print0 | sort -z)
stdlib="$KOTLIN_LIBS/kotlin-stdlib-2.2.21.jar"
java -Djava.io.tmpdir="$work" -cp "$KOTLIN_LIBS/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
    -no-stdlib -no-reflect -jvm-target 17 -cp "$stdlib:$work/classes" -d "$work/classes" \
    "${sources[@]}" "$adapter" "$test_root/A20B27Interop.kt"
java -cp "$work/classes:$stdlib:$work/browser/rules/src/main/resources" \
    io.github.mymayankyadav.lemma.browser.siteaccess.A20B27Interop
