#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
java -m jdk.compiler/com.sun.tools.javac.Main -source 17 -target 17 -Xlint:-options -d "$out" \
    app/src/main/java/dev/studyfirst/Policy.java \
    app/src/test/java/dev/studyfirst/PolicyChecks.java
java -cp "$out" dev.studyfirst.PolicyChecks
# These in-memory stand-ins never enter the production or instrumentation APK.
java -m jdk.compiler/com.sun.tools.javac.Main -proc:none -cp "$out" -d "$out" \
    $(find test/simulated -name '*.java') \
    app/src/main/java/dev/studyfirst/{Anki,Plan,Password}.java
java -cp "$out" dev.studyfirst.BridgeChecks
