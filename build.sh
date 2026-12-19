#!/usr/bin/env bash
# NarriCut · 本地影视解说 · 手动打包脚本 (Termux / aarch64, 无 Gradle)
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
cd "$ROOT"

BUILD="$ROOT/build"
JAR="$BUILD/android.jar"
OUT="$BUILD/out"
APK_NAME="NarriCut.apk"

VENDOR="$ROOT/vendor"
AAR_CLASSES="$VENDOR/aar/classes.jar"
KOTLIN_JAR="$VENDOR/kotlin-stdlib-2.1.0.jar"
LIBS_DIR="$VENDOR/aar/jni/arm64-v8a"

if [ ! -f "$JAR" ]; then
  echo "!! 缺少 $JAR"
  exit 1
fi
for f in "$AAR_CLASSES" "$KOTLIN_JAR" "$LIBS_DIR/libonnxruntime.so" "$LIBS_DIR/libsherpa-onnx-jni.so"; do
  if [ ! -f "$f" ]; then
    echo "!! 缺少 $f"
    exit 1
  fi
done

echo "==> 清理"
rm -rf "$BUILD/classes" "$BUILD/dex" "$BUILD/gen" "$BUILD/res.zip" "$OUT"
mkdir -p "$BUILD/classes" "$BUILD/dex" "$BUILD/gen" "$OUT/lib/arm64-v8a"

echo "==> 1/7 编译资源（含内置离线配音模型）"
aapt2 compile --dir res -o "$BUILD/res.zip"

echo "==> 2/7 链接资源 + 生成 R.java"
aapt2 link \
  -o "$OUT/base.apk" \
  -I "$JAR" \
  --manifest AndroidManifest.xml \
  -A assets \
  --java "$BUILD/gen" \
  --min-sdk-version 26 \
  --target-sdk-version 34 \
  "$BUILD/res.zip"

echo "==> 3/7 编译 Java（含 sherpa-onnx / Kotlin 运行时）"
find java "$BUILD/gen" -name '*.java' > "$BUILD/sources.txt"
if ! javac -d "$BUILD/classes" \
  -source 8 -target 8 -encoding UTF-8 \
  -classpath "$JAR:$AAR_CLASSES:$KOTLIN_JAR" \
  @"$BUILD/sources.txt" 2> "$BUILD/javac.log"; then
  echo "!! javac 编译失败:"; cat "$BUILD/javac.log"; exit 1
fi
grep -v -e "bootstrap class path" -e "source value 8" -e "target value 8" -e "^Note:" -e "warning:" -e "^[0-9]* warnings\?$" -e "^  \^" -e "classfile for org.jetbrains" -e "Cannot find annotation method" "$BUILD/javac.log" || true

echo "==> 4/7 转 Dex"
find "$BUILD/classes" -name '*.class' > "$BUILD/classes.txt"
d8 --lib "$JAR" --min-api 26 --release \
  --output "$BUILD/dex" \
  @"$BUILD/classes.txt" "$AAR_CLASSES" "$KOTLIN_JAR"
if [ ! -f "$BUILD/dex/classes.dex" ]; then
  echo "!! d8 没有产出 classes.dex"; exit 1
fi

echo "==> 5/7 组装 APK（dex + arm64 原生库）"
cp "$OUT/base.apk" "$OUT/unsigned.apk"
( cd "$BUILD/dex" && zip -q -j "$OUT/unsigned.apk" classes.dex )
cp "$LIBS_DIR/libonnxruntime.so" "$OUT/lib/arm64-v8a/"
cp "$LIBS_DIR/libsherpa-onnx-jni.so" "$OUT/lib/arm64-v8a/"
( cd "$OUT" && zip -q -r unsigned.apk lib )

echo "==> 6/7 签名"
KS="$BUILD/filmtalk.keystore"
if [ ! -f "$KS" ]; then
  keytool -genkeypair -keystore "$KS" -alias filmtalk \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass filmtalk -keypass filmtalk \
    -dname "CN=FilmTalk, OU=Lab, O=Antigem, L=CN, C=CN" >/dev/null 2>&1
fi

apksigner sign \
  --ks "$KS" --ks-pass pass:filmtalk --key-pass pass:filmtalk \
  --min-sdk-version 26 \
  --out "$ROOT/$APK_NAME" \
  "$OUT/unsigned.apk"

echo "==> 7/7 校验"
apksigner verify --min-sdk-version 26 "$ROOT/$APK_NAME"
echo "==> 完成: $ROOT/$APK_NAME"
ls -lh "$ROOT/$APK_NAME"
