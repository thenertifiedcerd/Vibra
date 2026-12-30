#!/usr/bin/env bash
set -euo pipefail

# Offline reproducible APK builder for the Audio-to-Haptics demo app.
# Directly consumes ../android-kotlin/build/outputs/aar/audio-haptics-1.0.2.aar.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

ANDROID_SDK="${ANDROID_HOME:-/opt/android-sdk}"
BUILD_TOOLS="${BUILD_TOOLS:-$ANDROID_SDK/build-tools/36.0.0}"
ANDROID_JAR="${ANDROID_JAR:-$ANDROID_SDK/platforms/android-36/android.jar}"
GRADLE_LIB="${GRADLE_LIB:-/usr/share/gradle-8.8/lib}"
KOTLIN_STDLIB="${KOTLIN_STDLIB:-$GRADLE_LIB/kotlin-stdlib-1.9.22.jar}"

AAR_PATH="${AAR_PATH:-$SCRIPT_DIR/../android-kotlin/build/outputs/aar/audio-haptics-1.0.2.aar}"
if [[ ! -f "$AAR_PATH" ]]; then
  echo "ERROR: AAR not found at $AAR_PATH. Run ../android-kotlin/build-aar.sh first." >&2
  exit 1
fi

WORK="$SCRIPT_DIR/build/apk-staging"
OUT_DIR="$SCRIPT_DIR/build/outputs/apk"
KEYSTORE="$SCRIPT_DIR/debug.keystore"
APK_NAME="audio-haptics-demo-1.0.2.apk"

rm -rf "$WORK" "$OUT_DIR"
mkdir -p "$WORK/aar" "$WORK/res-flat" "$WORK/gen" "$WORK/classes" "$WORK/dex" "$OUT_DIR"

echo "==> 1. Extracting classes.jar from $(basename "$AAR_PATH")"
python3 - <<PY
import zipfile
with zipfile.ZipFile("$AAR_PATH", "r") as zf:
    zf.extract("classes.jar", "$WORK/aar")
PY

echo "==> 2. Compiling Android resources with aapt2"
"$BUILD_TOOLS/aapt2" compile \
  --dir src/main/res \
  -o "$WORK/res-flat/resources.zip"

echo "==> 3. Linking resources & generating R.java"
"$BUILD_TOOLS/aapt2" link \
  -I "$ANDROID_JAR" \
  --manifest src/main/AndroidManifest.xml \
  --min-sdk-version 26 \
  --target-sdk-version 36 \
  --java "$WORK/gen" \
  -o "$WORK/unsigned-base.apk" \
  "$WORK/res-flat/resources.zip"

echo "==> 4. Compiling R.java and demo Kotlin sources"
javac --release 17 -cp "$ANDROID_JAR" -d "$WORK/classes" \
  "$WORK/gen/com/audiohaptics/demo/R.java"

run_kotlinc() {
  if [[ -n "${KOTLINC:-}" ]]; then
    "$KOTLINC" "$@"
  elif command -v kotlinc >/dev/null 2>&1; then
    kotlinc "$@"
  else
    java -cp "$GRADLE_LIB/*:$GRADLE_LIB/plugins/*" \
      org.jetbrains.kotlin.cli.jvm.K2JVMCompiler "$@"
  fi
}

run_kotlinc \
  -cp "$ANDROID_JAR:$KOTLIN_STDLIB:$WORK/aar/classes.jar:$WORK/classes" \
  -jvm-target 17 \
  -no-stdlib \
  -module-name audio-haptics-demo \
  -d "$WORK/classes" \
  src/main/kotlin/com/audiohaptics/demo/MainActivity.kt \
  src/main/kotlin/com/audiohaptics/demo/PlaybackCaptureService.kt

jar cf "$WORK/app-classes.jar" -C "$WORK/classes" .

echo "==> 5. Dexing app + AAR + kotlin-stdlib with d8 (min-api 26)"
"$BUILD_TOOLS/d8" \
  --release \
  --min-api 26 \
  --lib "$ANDROID_JAR" \
  --output "$WORK/dex" \
  "$WORK/app-classes.jar" \
  "$WORK/aar/classes.jar" \
  "$KOTLIN_STDLIB"

echo "==> 6. Adding DEX file(s) into APK"
cp "$WORK/unsigned-base.apk" "$WORK/unsigned.apk"
python3 - <<PY
import zipfile
from pathlib import Path

dex_files = sorted(Path("$WORK/dex").glob("classes*.dex"))
if not dex_files:
    raise RuntimeError("No classes*.dex produced by d8")
with zipfile.ZipFile("$WORK/unsigned.apk", "a", compression=zipfile.ZIP_DEFLATED) as zf:
    for dex in dex_files:
        zf.write(dex, arcname=dex.name)
        print(f"   Added {dex.name} ({dex.stat().st_size} bytes)")
PY

echo "==> 7. Aligning APK with zipalign"
"$BUILD_TOOLS/zipalign" -f -p 4 "$WORK/unsigned.apk" "$WORK/aligned.apk"

if [[ ! -f "$KEYSTORE" ]]; then
  echo "==> 8. Generating debug signing keystore ($KEYSTORE)"
  keytool -genkeypair -v \
    -keystore "$KEYSTORE" \
    -storepass android \
    -alias androiddebugkey \
    -keypass android \
    -keyalg RSA \
    -keysize 2048 \
    -validity 10000 \
    -dname "CN=Audio Haptics Debug,O=Android,C=US" >/dev/null 2>&1
fi

echo "==> 9. Signing APK with apksigner (v1 + v2 + v3)"
"$BUILD_TOOLS/apksigner" sign \
  --ks "$KEYSTORE" \
  --ks-pass pass:android \
  --ks-key-alias androiddebugkey \
  --key-pass pass:android \
  --v1-signing-enabled true \
  --v2-signing-enabled true \
  --v3-signing-enabled true \
  --out "$OUT_DIR/$APK_NAME" \
  "$WORK/aligned.apk"

echo "==> 10. Writing SHA-256 checksum"
(cd "$OUT_DIR" && sha256sum "$APK_NAME" > "${APK_NAME}.sha256")

rm -rf "$WORK"

echo "==> Done! Signed APK ready at $OUT_DIR/$APK_NAME:"
ls -lh "$OUT_DIR"
