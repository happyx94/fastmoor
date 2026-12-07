#!/bin/bash
# Install the pinned Fastmoor build toolchain on a GitHub Actions ubuntu runner (JDK 17 comes from actions/setup-java).
# Exports ANDROID_HOME and KOTLINC into $GITHUB_ENV for later steps.
#   Android SDK: platforms;android-34 + build-tools;34.0.0 via the runner's preinstalled sdkmanager
#   Kotlin compiler: 1.9.22 (the version the release builds and tests are run with), checksum-verified
set -euo pipefail
KOTLIN_VERSION=1.9.22
KOTLIN_SHA256=88b39213506532c816ff56348c07bbeefe0c8d18943bffbad11063cf97cac3e6

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:?no Android SDK on this runner}}"
SDKMANAGER="$SDK/cmdline-tools/latest/bin/sdkmanager"
yes | "$SDKMANAGER" --licenses >/dev/null || true
"$SDKMANAGER" --install "platforms;android-34" "build-tools;34.0.0" >/dev/null
test -x "$SDK/build-tools/34.0.0/aapt2" && test -f "$SDK/platforms/android-34/android.jar"

DEST="${RUNNER_TEMP:-/tmp}"
curl -fsSLo "$DEST/kotlinc.zip" "https://github.com/JetBrains/kotlin/releases/download/v$KOTLIN_VERSION/kotlin-compiler-$KOTLIN_VERSION.zip"
echo "$KOTLIN_SHA256  $DEST/kotlinc.zip" | sha256sum -c -
rm -rf "$DEST/kotlinc"; unzip -q "$DEST/kotlinc.zip" -d "$DEST"; rm "$DEST/kotlinc.zip"
"$DEST/kotlinc/bin/kotlinc" -version 2>&1 | tail -1

if [ -n "${GITHUB_ENV:-}" ]; then
  echo "ANDROID_HOME=$SDK" >> "$GITHUB_ENV"
  echo "KOTLINC=$DEST/kotlinc/bin/kotlinc" >> "$GITHUB_ENV"
fi
