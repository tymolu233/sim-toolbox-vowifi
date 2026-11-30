#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
SDK_DIR="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [[ -z "$SDK_DIR" || ! -d "$SDK_DIR" ]]; then
  echo "ERROR: Set ANDROID_HOME or ANDROID_SDK_ROOT to your Android SDK directory." >&2
  exit 1
fi

BUILD_TOOLS="${SDK_DIR}/build-tools/34.0.0"
if [[ ! -d "$BUILD_TOOLS" ]]; then
  BUILD_TOOLS="$(ls -d "${SDK_DIR}/build-tools/"* | sort -V | tail -n 1)"
fi

ANDROID_JAR="${SDK_DIR}/platforms/android-34/android.jar"
if [[ ! -f "$ANDROID_JAR" ]]; then
  ANDROID_JAR="$(ls "${SDK_DIR}/platforms/android-"*/android.jar | sort -V | tail -n 1)"
fi

BUILD_DIR="${ROOT}/app/build"
RES_ZIP="${BUILD_DIR}/res.zip"
GEN_DIR="${BUILD_DIR}/generated/source/r"
CLASSES_DIR="${BUILD_DIR}/classes"
DEX_DIR="${BUILD_DIR}/dex"
UNALIGNED_APK="${BUILD_DIR}/unaligned.apk"
ALIGNED_APK="${BUILD_DIR}/aligned.apk"
OUT_DIR="${BUILD_DIR}/outputs/apk/debug"
FINAL_APK="${OUT_DIR}/sim-toolbox-debug.apk"
KEYSTORE="${BUILD_DIR}/debug.keystore"

rm -rf "$GEN_DIR" "$CLASSES_DIR" "$DEX_DIR" "$OUT_DIR" "$RES_ZIP" "$UNALIGNED_APK" "$ALIGNED_APK"
mkdir -p "$GEN_DIR" "$CLASSES_DIR" "$DEX_DIR" "$OUT_DIR"

echo "[1/6] Compiling resources with aapt2..."
"${BUILD_TOOLS}/aapt2" compile --dir "${ROOT}/app/src/main/res" -o "$RES_ZIP"

echo "[2/6] Linking resources and generating R.java..."
"${BUILD_TOOLS}/aapt2" link \
  -I "$ANDROID_JAR" \
  --manifest "${ROOT}/app/src/main/AndroidManifest.xml" \
  -R "$RES_ZIP" \
  --java "$GEN_DIR" \
  -o "$UNALIGNED_APK" \
  --auto-add-overlay

echo "[3/6] Compiling Java sources..."
mapfile -t JAVA_FILES < <(find "${ROOT}/app/src/main/java" "$GEN_DIR" -name "*.java")
mapfile -t LIB_JARS < <(find "${ROOT}/libs" -name "*.jar" 2>/dev/null || true)
CLASSPATH_ARG="$ANDROID_JAR"
for j in "${LIB_JARS[@]}"; do CLASSPATH_ARG="${CLASSPATH_ARG}:${j}"; done
javac -encoding UTF-8 -source 11 -target 11 -classpath "$CLASSPATH_ARG" -d "$CLASSES_DIR" "${JAVA_FILES[@]}"

echo "[4/6] Translating bytecode to DEX with d8..."
mapfile -t CLASS_FILES < <(find "$CLASSES_DIR" -name "*.class")
"${BUILD_TOOLS}/d8" --min-api 26 --lib "$ANDROID_JAR" --output "$DEX_DIR" "${CLASS_FILES[@]}" "${LIB_JARS[@]}"

echo "[5/6] Packaging classes.dex and aligning APK..."
python3 -c 'import zipfile, sys; z=zipfile.ZipFile(sys.argv[1],"a",zipfile.ZIP_DEFLATED); z.write(sys.argv[2],"classes.dex"); z.close()' \
  "$UNALIGNED_APK" "${DEX_DIR}/classes.dex"
"${BUILD_TOOLS}/zipalign" -p -f 4 "$UNALIGNED_APK" "$ALIGNED_APK"

if [[ ! -f "$KEYSTORE" ]]; then
  echo "Creating debug keystore..."
  keytool -genkey -v -keystore "$KEYSTORE" -storepass android -alias androiddebugkey \
    -keypass android -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=Android,C=US"
fi

echo "[6/6] Signing and verifying APK..."
"${BUILD_TOOLS}/apksigner" sign --ks "$KEYSTORE" --ks-pass pass:android \
  --key-pass pass:android --ks-key-alias androiddebugkey --out "$FINAL_APK" "$ALIGNED_APK"
"${BUILD_TOOLS}/apksigner" verify --verbose "$FINAL_APK"

echo "SUCCESS: ${FINAL_APK}"
ls -lh "$FINAL_APK"
