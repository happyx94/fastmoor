#!/bin/bash
# Engine JVM tests: compile the pure engine files (no android.*) + test/jvm/engine/EngineTests.kt and run them.
# Usage: bash tools/engine_test.sh      (runs anywhere the toolchain in tools/env.sh exists)
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
source "$ROOT/tools/env.sh"
OUT="$ROOT/build-jvm/engine"; mkdir -p "$OUT"
E="$ROOT/app/src/main/java/com/lulabs/fastmoor"
SRC=("$E/util/Json.kt" "$E"/engine/{Model,Registry,Coverage}.kt "$E"/engine/Pure*.kt "$ROOT"/test/jvm/engine/*.kt)  # Pure*.kt = Pure, PureP2Actions (actions lane), PureTriggers (triggers lane)
NEED=1
if [ -f "$OUT/tests.jar" ]; then
  NEWER=$(find "${SRC[@]}" -newer "$OUT/tests.jar" | wc -l); [ "$NEWER" = "0" ] && NEED=0
fi
if [ "$NEED" = "1" ]; then
  rm -f "$OUT/tests.jar"
  "$KOTLINC" -J-Xmx700m "${SRC[@]}" -jvm-target 1.8 -nowarn -d "$OUT/tests.jar" 2>&1 | grep -v '^warning' || true
fi
[ -f "$OUT/tests.jar" ] || { echo "compile failed"; exit 1; }
exec java -cp "$OUT/tests.jar:$KSTDLIB" com.lulabs.fastmoor.enginetest.EngineTestsKt "$@"
