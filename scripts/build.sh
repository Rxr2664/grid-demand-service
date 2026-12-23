#!/usr/bin/env bash
# Builds and tests without Gradle. Needs kotlinc on PATH and the dependency jars in $LIB.
set -euo pipefail
cd "$(dirname "$0")/.."
LIB=${LIB:?set LIB to the directory holding the dependency jars}
CP=$(find "$LIB" -name '*.jar' | sort | paste -sd:)
rm -rf out && mkdir -p out/main out/test
kotlinc src/main/kotlin -cp "$CP" -d out/main -jvm-target 21 -Werror
cp -r src/main/resources/. out/main/
kotlinc src/test/kotlin -cp "$CP:out/main" -Xfriend-paths=out/main -d out/test -jvm-target 21
KOTLIN=$(dirname "$(readlink -f "$(command -v kotlinc)")")/../lib/kotlin-stdlib.jar
echo "$CP:$PWD/out/main:$PWD/out/test:$KOTLIN" > out/classpath
java -cp "$(cat out/classpath)" org.junit.platform.console.ConsoleLauncher --scan-classpath out/test --disable-banner --details="${DETAILS:-tree}"
