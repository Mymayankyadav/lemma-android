#!/bin/bash
# Run from the repository root using JDK 17+ and the project's existing test artifacts.
set -eu
pkg=io/github/mymayankyadav/lemma
canary=android/app/src/canary/java/$pkg/lifedata
unit=tests/android/canary/java/$pkg/lifedata
usage=usage/src/main/java/$pkg/usage
out=${A46_CLASSES:?Set A46_CLASSES to the temporary classes directory}
lib="${JUNIT_JAR:?}:${HAMCREST_JAR:?}:${LEMMA_JSON_JAR:?}"
mkdir -p "$out"
java -m jdk.compiler/com.sun.tools.javac.Main -source 17 -target 17 -Xlint:all,-options -Werror -cp "$lib" -d "$out" \
  "$usage"/{UsageHost,UsageSync,UsageEventWindow,ForegroundUsage,AppTotals}.java \
  "$canary/DeviceMeasures.java" "$unit/DeviceMeasuresTest.java" \
  usage/src/test/java/$pkg/usage/{ForegroundUsageTest,UsageEventWindowTest}.java
java -cp "$out:$lib" org.junit.runner.JUnitCore io.github.mymayankyadav.lemma.lifedata.DeviceMeasuresTest \
  io.github.mymayankyadav.lemma.usage.ForegroundUsageTest io.github.mymayankyadav.lemma.usage.UsageEventWindowTest
node --test tests/android/a46-device-measures.test.mjs
