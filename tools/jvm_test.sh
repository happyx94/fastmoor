#!/bin/bash
# Compile the platform-independent adb/ crypto+protocol code with JVM tests and run the self-test.
# Usage: tools/jvm_test.sh [selftest|oracle ...]   (runs anywhere the toolchain in tools/env.sh exists)
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
source "$ROOT/tools/env.sh"
OUT="$ROOT/build-jvm"; mkdir -p "$OUT"
SRC=("$ROOT"/app/src/main/java/com/lulabs/fastmoor/adb/{Spake2,Pairing,AdbKey,AdbConnection}.kt "$ROOT"/test/jvm/*.kt)
NEED=1
if [ -f "$OUT/tests.jar" ]; then
  NEWER=$(find "${SRC[@]}" -newer "$OUT/tests.jar" | wc -l); [ "$NEWER" = "0" ] && NEED=0
fi
if [ "$NEED" = "1" ]; then
  rm -f "$OUT/tests.jar"
  "$KOTLINC" -J-Xmx700m "${SRC[@]}" -jvm-target 1.8 -nowarn -d "$OUT/tests.jar" 2>&1 | grep -v '^warning' || true
fi
[ -f "$OUT/tests.jar" ] || { echo "compile failed"; exit 1; }
MODE="${1:-selftest}"; shift || true
exec java -cp "$OUT/tests.jar:$KSTDLIB" com.lulabs.fastmoor.test.JvmTestsKt "$MODE" "$@"
