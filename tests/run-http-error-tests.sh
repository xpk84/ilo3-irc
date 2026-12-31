#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
JDK8="${JDK8:-/Library/Java/JavaVirtualMachines/zulu-8.jdk/Contents/Home}"
source scripts/runtime.sh
ilo_find_runtime yes
BASE="${TMPDIR:-$HOME/.cache}"
mkdir -p "$BASE"
TEST_TMP=$(mktemp -d "${BASE%/}/ilo3-http-errors.XXXXXX")
trap 'rm -rf "$TEST_TMP"' EXIT
TEST_TMP=$(cd "$TEST_TMP" && pwd -P)
mkdir -p "$TEST_TMP/home" "$TEST_TMP/prefs"
"$JDK8/bin/keytool" -genkeypair -alias server -keystore "$TEST_TMP/fixture.jks" \
    -storetype JKS -storepass test-only -keypass test-only -dname CN=fixture.invalid \
    -keyalg RSA -keysize 2048 -validity 2 >/dev/null 2>&1
"$JDK8/bin/javac" -Xlint:all -encoding UTF-8 -d "$TEST_TMP" src/*.java tests/HttpErrorTest.java
"$JDK8/bin/java" -Djava.awt.headless=true -Dfile.encoding=UTF-8 \
    "-Duser.home=$TEST_TMP/home" "-Djava.util.prefs.userRoot=$TEST_TMP/prefs" \
    -cp "$TEST_TMP" HttpErrorTest "$TEST_TMP/fixture.jks" "$TEST_TMP"
