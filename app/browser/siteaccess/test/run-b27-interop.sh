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
b27=d3417a9042f16ad45fad49e7e3407c228c48e55e
installed=$(< "$test_root/../../kit.sha")
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
mkdir "$work/host"
java -m jdk.compiler/com.sun.tools.javac.Main -source 17 -target 17 -d "$work/host" \
    "$source_root/SiteGrant.java" "$source_root/SignedSiteGrant.java"
stdlib="$KOTLIN_LIBS/kotlin-stdlib-2.2.21.jar"

# Keep the original reviewed B27 run and exercise the same signed grants against the shipping Kit.
for target in b27 installed; do
    if [[ $target == b27 ]]; then revision=$b27; else revision=$installed; fi
    tree="$work/$target"
    mkdir -p "$tree/browser" "$tree/classes"
    git -C "$kit" archive "$revision" rules/src/main | tar -xf - -C "$tree/browser"
    mapfile -d '' -t sources < <(find "$tree/browser/rules/src/main/kotlin" -name '*.kt' -print0 | sort -z)
    java -Djava.io.tmpdir="$work" -cp "$KOTLIN_LIBS/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
        -no-stdlib -no-reflect -jvm-target 17 -cp "$stdlib:$work/host" -d "$tree/classes" \
        "${sources[@]}" "$adapter" "$test_root/A20B27Interop.kt"
    java -cp "$tree/classes:$work/host:$stdlib:$tree/browser/rules/src/main/resources" \
        io.github.mymayankyadav.lemma.browser.siteaccess.A20B27Interop "$target"
done
