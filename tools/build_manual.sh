#!/bin/bash
# Fastmoor — manual build without Gradle: aapt2 -> kotlinc -> d8 -> zipalign -> apksigner.
# Stages:  res      aapt2 compile+link (local, x86)            -> build-manual/base.apk, build-manual/gen/R.java
#          kotlin   kotlinc (heavy, ~1.4 GB heap)              -> build-manual/classes.jar
#          package  d8 + zip + zipalign + sign (local)          -> dist/Fastmoor-<VNAME>.apk
#          all      res, kotlin (all local), package
# Env: VCODE (default 1), VNAME (default 0.1.0)
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
source "$ROOT/tools/env.sh"
SRC="$ROOT/app/src/main"
BUILD_REL="${BUILD_REL:-build-manual}"   # lanes use e.g. build-manual/lane-ui to avoid clobbering
BUILD="$ROOT/$BUILD_REL"
VCODE="${VCODE:-1}"
VNAME="${VNAME:-0.1.0}"
ANDROID_JAR="$SDK/platforms/android-34/android.jar"
STAGE="${1:-all}"

stage_res() {
  # Build into a temp dir and swap only on success, so a failed res stage never leaves a lane without R.java.
  local T="$BUILD/.res-tmp"
  rm -rf "$T"; mkdir -p "$T/compiled" "$T/gen"
  "$BT/aapt2" compile --dir "$SRC/res" -o "$T/compiled/res.zip"
  [ -s "$T/compiled/res.zip" ] || { echo "RES FAILED (empty res.zip)"; exit 1; }
  "$BT/aapt2" link -o "$T/base.apk" -I "$ANDROID_JAR" --manifest "$SRC/AndroidManifest.xml" \
    --java "$T/gen" --min-sdk-version 30 --target-sdk-version 34 \
    --version-code "$VCODE" --version-name "$VNAME" -0 png "$T/compiled/res.zip"
  [ -s "$T/base.apk" ] && [ -s "$T/gen/com/lulabs/fastmoor/R.java" ] || { echo "RES FAILED (link output missing)"; exit 1; }
  rm -rf "$BUILD/compiled" "$BUILD/gen" "$BUILD/base.apk"
  mv "$T/compiled" "$BUILD/compiled"; mv "$T/gen" "$BUILD/gen"; mv "$T/base.apk" "$BUILD/base.apk"; rm -rf "$T"
  echo "RES OK"
}

stage_kotlin() {
  rm -rf "$BUILD/classes" "$BUILD/classes.jar"; mkdir -p "$BUILD/classes"
  mapfile -t KT < <(find "$SRC/java" -name '*.kt' | sort)
  "$KOTLINC" "-J-Xmx${KOTLIN_HEAP:-1400m}" "${KT[@]}" "$BUILD/gen/com/lulabs/fastmoor/R.java" \
    -classpath "$ANDROID_JAR:$KANNOT" -jvm-target 1.8 -nowarn -d "$BUILD/classes" 2>&1 | grep -v '^warning:' | tee "$BUILD/kotlinc.log" || true
  [ -f "$BUILD/classes/com/lulabs/fastmoor/MainActivity.class" ] || { echo "KOTLIN COMPILE FAILED"; exit 1; }
  (cd "$BUILD/classes" && "$JAVA_HOME/bin/jar" cf "$BUILD/classes.jar" .)
  echo "KOTLIN OK $(find "$BUILD/classes" -name '*.class' | wc -l) classes"
}


stage_package() {
  rm -rf "$BUILD/dex"; mkdir -p "$BUILD/dex" "$ROOT/dist"
  "$BT/d8" --release --min-api 30 --lib "$ANDROID_JAR" --output "$BUILD/dex" "$BUILD/classes.jar" "$KSTDLIB" "$KANNOT"
  cp "$BUILD/base.apk" "$BUILD/unsigned.apk"
  python3 -c 'import sys,zipfile,glob,os; z=zipfile.ZipFile(sys.argv[1],"a",zipfile.ZIP_DEFLATED); [z.write(f,os.path.basename(f)) for f in sorted(glob.glob(sys.argv[2]+"/classes*.dex"))]; z.close()' "$BUILD/unsigned.apk" "$BUILD/dex"
  "$BT/zipalign" -f -p 4 "$BUILD/unsigned.apk" "$BUILD/aligned.apk"
  local OUT="$ROOT/dist/Fastmoor-$VNAME.apk"
  # Signing: set KS (keystore path), KS_PASS, KS_ALIAS (and optionally KS_KEY_PASS) for a release key; otherwise a local debug key is made.
  if [ -z "${KS:-}" ]; then
    KS="$BUILD/debug.keystore"; export KS_PASS="android"; KS_ALIAS="androiddebugkey"
    [ -f "$KS" ] || keytool -genkeypair -keystore "$KS" -storepass "$KS_PASS" -keypass "$KS_PASS" -alias "$KS_ALIAS" \
      -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
  fi
  # KS_KEY_PASS is optional (defaults to KS_PASS, as in a PKCS12 keystore).
  local KEYPASS=(); [ -n "${KS_KEY_PASS:-}" ] && KEYPASS=(--key-pass env:KS_KEY_PASS)
  "$BT/apksigner" sign --ks "$KS" --ks-pass env:KS_PASS "${KEYPASS[@]}" --ks-key-alias "${KS_ALIAS:?set KS_ALIAS}" --out "$OUT" "$BUILD/aligned.apk"
  "$BT/apksigner" verify --verbose "$OUT" | sed -n 1,4p
  "$BT/aapt2" dump badging "$OUT" | sed -n 1,3p
  ls -la "$OUT"; sha256sum "$OUT"
  echo "BUILD OK -> $OUT"
}

case "$STAGE" in
  res) stage_res ;;
  kotlin) stage_kotlin ;;
  package) stage_package ;;
  check) stage_res; stage_kotlin ;;
  all) stage_res; stage_kotlin; stage_package ;;
  *) echo "unknown stage $STAGE"; exit 2 ;;
esac
