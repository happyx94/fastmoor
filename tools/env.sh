#!/bin/bash
# Toolchain for the manual Fastmoor build. Override any of these from the environment.
#   JAVA_HOME   JDK 17                     (default: from PATH)
#   ANDROID_HOME  Android SDK with platforms;android-34 and build-tools;34.0.0
#   KOTLINC     kotlinc binary (Kotlin 1.9.22 or 2.x) (default: kotlinc on PATH)
#   KSTDLIB     kotlin-stdlib.jar           (default: next to kotlinc, ../lib/kotlin-stdlib.jar)
#   KANNOT      org.jetbrains annotations.jar (default: next to kotlinc, ../lib/annotations-13.0.jar)
if [ -n "${JAVA_HOME:-}" ]; then export PATH="$JAVA_HOME/bin:$PATH"; else JAVA_HOME="$(dirname "$(dirname "$(readlink -f "$(command -v java)")")")"; export JAVA_HOME; fi
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
BT="$SDK/build-tools/${BUILD_TOOLS:-34.0.0}"
KOTLINC="${KOTLINC:-$(command -v kotlinc)}"
KLIB="$(dirname "$(dirname "$(readlink -f "$KOTLINC")")")/lib"
KSTDLIB="${KSTDLIB:-$KLIB/kotlin-stdlib.jar}"
KANNOT="${KANNOT:-$KLIB/annotations-13.0.jar}"
