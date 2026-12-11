#!/usr/bin/env bash
set -euo pipefail
: "${ANDROID_HOME:?Set ANDROID_HOME to the SDK with platform 36}"
: "${JAVA_HOME:?Set JAVA_HOME to a JDK with Java 17 support}"
: "${LEMMA_JSON_JAR:?Set LEMMA_JSON_JAR to org.json:json:20240303, the existing app JVM test dependency}"
root=$(cd "$(dirname "$0")/.." && pwd)
classes=$(mktemp -d)
trap 'rm -rf -- "$classes"' EXIT
android_jar="$ANDROID_HOME/platforms/android-36/android.jar"
mapfile -d '' -t sources < <(find "$root/keys/src/main/java" "$root/src/main/java" -name '*.java' -print0 | sort -z)
mapfile -d '' -t tests < <(find "$root/test" -name '*.java' -print0 | sort -z)
"$JAVA_HOME/bin/javac" --release 17 -cp "$android_jar:$LEMMA_JSON_JAR" -d "$classes" "${sources[@]}" "${tests[@]}"
test_classpath="$classes:$LEMMA_JSON_JAR:$android_jar"
"$JAVA_HOME/bin/java" -cp "$test_classpath" io.github.mymayankyadav.lemma.gateway.CommandGatewayTest
"$JAVA_HOME/bin/java" -cp "$test_classpath" io.github.mymayankyadav.lemma.gateway.CoreTransportTest
"$JAVA_HOME/bin/java" -cp "$test_classpath" io.github.mymayankyadav.lemma.gateway.keys.LifeDeviceEnrollmentTest
"$JAVA_HOME/bin/java" -cp "$test_classpath" io.github.mymayankyadav.lemma.gateway.SiteAccessLeaseClientTest
