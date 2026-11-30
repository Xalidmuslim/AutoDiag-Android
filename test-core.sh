#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
out=$(mktemp -d); trap 'rm -rf "$out"' EXIT
kotlinc core/src/main/kotlin/autodiag/*.kt core/src/test/kotlin/autodiag/*.kt -include-runtime -d "$out/tests.jar"
java -jar "$out/tests.jar"
