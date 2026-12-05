#!/usr/bin/env bash
set -euo pipefail

: "${JAVA_HOME:?Set JAVA_HOME to a JDK with Java 17 support}"
: "${KOTLIN_LIBS:?Set KOTLIN_LIBS to the directory with the pinned B11 Kotlin 2.2.21 compiler and runtime JARs}"
if [[ $# -lt 1 || $# -gt 2 ]]; then
    echo "Usage: $0 <lemma-browser-checkout> [<verified-native-prompt.log>]" >&2
    exit 2
fi

test_root="$(cd "$(dirname "$0")" && pwd)"
source_root="$test_root/../src/main/java/io/github/mymayankyadav/lemma/gateway/keys"
b11_head=b08f629240de79c58cddb958f903f3fddcdaf97d
stdlib="$KOTLIN_LIBS/kotlin-stdlib-2.2.21.jar"
vector="$test_root/vectors/rules-v1.properties"
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
mkdir "$work/host" "$work/browser"

git -C "$1" archive "$b11_head" rules/src | tar -x -C "$work/browser"
b11_sources="$work/browser/rules/src"
mapfile -d '' -t kotlin_sources < <(find "$b11_sources" -name '*.kt' -print0 | sort -z)

"$JAVA_HOME/bin/javac" --release 17 -d "$work/host" \
    "$source_root/LocalKeyRegistration.java" "$source_root/RulesRelaxationStatement.java" \
    "$test_root/host/RulesSignatureTest.java"
"$JAVA_HOME/bin/java" -cp "$work/host" io.github.mymayankyadav.lemma.gateway.keys.RulesSignatureTest "$vector"

"$JAVA_HOME/bin/java" -Djava.io.tmpdir="$work" -cp "$KOTLIN_LIBS/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
    -no-stdlib -no-reflect -jvm-target 17 -cp "$stdlib:$work/host" -d "$work/host" \
    "${kotlin_sources[@]}" "$test_root/host/B11Interop.kt"
classpath="$work/host:$stdlib:$b11_sources/main/resources:$b11_sources/test/resources"
"$JAVA_HOME/bin/java" -cp "$classpath" org.lemma.browser.rules.RuleEngineTest
"$JAVA_HOME/bin/java" -cp "$classpath" org.lemma.browser.rules.B11Interop "$vector" "${@:2}"
