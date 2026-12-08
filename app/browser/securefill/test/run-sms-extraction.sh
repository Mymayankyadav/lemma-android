#!/usr/bin/env bash
set -euo pipefail

here=$(cd -- "$(dirname -- "$0")" && pwd)
classes=$(mktemp -d)
trap 'rm -rf -- "$classes"' EXIT
java=${JAVA_HOME:+$JAVA_HOME/bin/}java
compiler=("$java" com.sun.tools.javac.Main)
if command -v "${JAVA_HOME:+$JAVA_HOME/bin/}javac" >/dev/null; then
  compiler=("${JAVA_HOME:+$JAVA_HOME/bin/}javac")
fi

"${compiler[@]}" -source 17 -target 17 -encoding UTF-8 -d "$classes" \
  "$here/../../session/src/main/java/io/github/mymayankyadav/lemma/browser/securefill/SmsCodeExtractor.java" \
  "$here/SmsCodeExtractorTest.java"
"$java" -cp "$classes" io.github.mymayankyadav.lemma.browser.securefill.SmsCodeExtractorTest
