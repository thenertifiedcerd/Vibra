#!/usr/bin/env bash
set -euo pipefail

# Offline, reproducible AAR packager using local Android SDK + Kotlin compiler.
# Outputs:
#   build/outputs/aar/<artifact>-<version>.aar
#   build/outputs/aar/<artifact>-<version>-sources.jar
#   build/outputs/aar/<artifact>-<version>.pom
#   build/outputs/aar/<artifact>-<version>.aar.sha256

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

read_prop() {
  local key="$1"
  local default="$2"
  local val
  val="$(grep -E "^${key}=" gradle.properties 2>/dev/null | head -n1 | cut -d'=' -f2- || true)"
  echo "${val:-$default}"
}

GROUP_ID="$(read_prop GROUP_ID com.audiohaptics)"
ARTIFACT_ID="$(read_prop ARTIFACT_ID audio-haptics)"
VERSION_NAME="$(read_prop VERSION_NAME 1.0.0)"
POM_NAME="$(read_prop POM_NAME 'Audio-to-Haptics Engine (Android)')"
POM_DESCRIPTION="$(read_prop POM_DESCRIPTION 'Real-time and offline music-to-haptics DSP engine and ERM/LRA VibrationEffect driver for Android.')"

ANDROID_SDK="${ANDROID_HOME:-/opt/android-sdk}"
ANDROID_JAR="${ANDROID_JAR:-$ANDROID_SDK/platforms/android-35/android.jar}"
GRADLE_LIB="${GRADLE_LIB:-/usr/share/gradle-8.8/lib}"
KOTLIN_STDLIB="${KOTLIN_STDLIB:-$GRADLE_LIB/kotlin-stdlib-1.9.22.jar}"

if [[ ! -f "$ANDROID_JAR" ]]; then
  echo "ERROR: android.jar not found at $ANDROID_JAR" >&2
  exit 1
fi
if [[ ! -f "$KOTLIN_STDLIB" ]]; then
  echo "ERROR: kotlin-stdlib not found at $KOTLIN_STDLIB" >&2
  exit 1
fi

BUILD_DIR="$SCRIPT_DIR/build/aar-staging"
OUT_DIR="$SCRIPT_DIR/build/outputs/aar"
CLASSES_DIR="$BUILD_DIR/classes"
AAR_DIR="$BUILD_DIR/aar"
SOURCES_DIR="$BUILD_DIR/sources"

rm -rf "$BUILD_DIR" "$OUT_DIR"
mkdir -p "$CLASSES_DIR" "$AAR_DIR/META-INF/com/android/build/gradle" "$AAR_DIR/res" "$SOURCES_DIR/com/audiohaptics" "$OUT_DIR"

SRC_FILES=(DspEngine.kt HapticDriver.kt AudioCapture.kt)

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

echo "==> Compiling Kotlin sources against $ANDROID_JAR"
run_kotlinc \
  -cp "$ANDROID_JAR:$KOTLIN_STDLIB" \
  -jvm-target 17 \
  -no-stdlib \
  -module-name "$ARTIFACT_ID" \
  -d "$CLASSES_DIR" \
  "${SRC_FILES[@]}"

echo "==> Packaging classes.jar"
jar cf "$AAR_DIR/classes.jar" -C "$CLASSES_DIR" .

echo "==> Preparing AAR manifest, R.txt, proguard.txt, and aar-metadata.properties"
# Inject package="com.audiohaptics" into the packaged AAR manifest for broad AGP/tool compatibility
# while keeping the source AndroidManifest.xml clean for AGP 8+.
python3 - <<PY
from pathlib import Path
manifest = Path("AndroidManifest.xml").read_text(encoding="utf-8")
if 'package="' not in manifest:
    manifest = manifest.replace(
        '<manifest xmlns:android="http://schemas.android.com/apk/res/android">',
        '<manifest xmlns:android="http://schemas.android.com/apk/res/android"\n    package="$GROUP_ID">',
        1,
    )
Path("$AAR_DIR/AndroidManifest.xml").write_text(manifest, encoding="utf-8")
PY

# Empty R.txt (library has no Android resources, required by AAR spec)
: > "$AAR_DIR/R.txt"

# Consumer R8/ProGuard rules use the filename proguard.txt inside the AAR archive
cp consumer-rules.pro "$AAR_DIR/proguard.txt"

cat > "$AAR_DIR/META-INF/com/android/build/gradle/aar-metadata.properties" <<EOF
aarFormatVersion=1.0
aarMetadataVersion=1.0
minCompileSdk=33
minCompileSdkExtension=0
minAndroidGradlePluginVersion=7.0.0
EOF

AAR_PATH="$OUT_DIR/${ARTIFACT_ID}-${VERSION_NAME}.aar"
SOURCES_JAR_PATH="$OUT_DIR/${ARTIFACT_ID}-${VERSION_NAME}-sources.jar"
POM_PATH="$OUT_DIR/${ARTIFACT_ID}-${VERSION_NAME}.pom"

echo "==> Assembling ${AAR_PATH}"
python3 - <<PY
import os
import zipfile
from pathlib import Path

aar_root = Path("$AAR_DIR")
aar_path = Path("$AAR_PATH")

with zipfile.ZipFile(aar_path, "w", compression=zipfile.ZIP_DEFLATED) as zf:
    for path in sorted(aar_root.rglob("*")):
        rel = path.relative_to(aar_root).as_posix()
        if path.is_dir():
            zf.writestr(rel + "/", "")
        else:
            zf.write(path, arcname=rel)
PY

echo "==> Assembling ${SOURCES_JAR_PATH}"
cp "${SRC_FILES[@]}" "$SOURCES_DIR/com/audiohaptics/"
jar cf "$SOURCES_JAR_PATH" -C "$SOURCES_DIR" .

echo "==> Generating Maven POM ${POM_PATH}"
cat > "$POM_PATH" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<project xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd"
         xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance">
  <modelVersion>4.0.0</modelVersion>
  <groupId>${GROUP_ID}</groupId>
  <artifactId>${ARTIFACT_ID}</artifactId>
  <version>${VERSION_NAME}</version>
  <packaging>aar</packaging>
  <name>${POM_NAME}</name>
  <description>${POM_DESCRIPTION}</description>
  <licenses>
    <license>
      <name>MIT License</name>
      <url>https://opensource.org/licenses/MIT</url>
    </license>
  </licenses>
  <dependencies>
    <dependency>
      <groupId>org.jetbrains.kotlin</groupId>
      <artifactId>kotlin-stdlib</artifactId>
      <version>1.9.22</version>
      <scope>compile</scope>
    </dependency>
  </dependencies>
</project>
EOF

echo "==> Writing SHA-256 checksum"
(cd "$OUT_DIR" && sha256sum "${ARTIFACT_ID}-${VERSION_NAME}.aar" > "${ARTIFACT_ID}-${VERSION_NAME}.aar.sha256")

rm -rf "$BUILD_DIR"

echo "==> Done! Artifacts in $OUT_DIR:"
ls -lh "$OUT_DIR"
