#!/usr/bin/env bash
# NarriCut 依赖与离线模型下载脚本
# 用法：在项目根目录执行  bash scripts/fetch_deps.sh
# 下载完成后直接执行  bash build.sh  即可打包（还需要自备 android.jar / Android build-tools / JDK 17+）
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
WORK="${TMPDIR:-/tmp}/narricut-deps"
mkdir -p "$WORK"

SHERPA_VER="2.0.4"
AAR_URL="https://github.com/k2-fsa/sherpa-onnx/releases/download/v${SHERPA_VER}/sherpa-onnx-${SHERPA_VER}.aar"
KOTLIN_URL="https://repo1.maven.org/maven2/org/jetbrains/kotlin/kotlin-stdlib/2.1.0/kotlin-stdlib-2.1.0.jar"

echo "==> 1/4 下载 sherpa-onnx AAR 与 Kotlin 标准库"
mkdir -p vendor/aar/jni/arm64-v8a
[ -f "$WORK/sherpa.aar" ] || curl -L --retry 3 -sS -o "$WORK/sherpa.aar" "$AAR_URL"
[ -f vendor/kotlin-stdlib-2.1.0.jar ] || curl -L --retry 3 -sS -o vendor/kotlin-stdlib-2.1.0.jar "$KOTLIN_URL"
unzip -oq "$WORK/sherpa.aar" classes.jar 'jni/arm64-v8a/libonnxruntime.so' 'jni/arm64-v8a/libsherpa-onnx-jni.so' -d "$WORK/aar"
cp "$WORK/aar/classes.jar" vendor/aar/classes.jar
cp "$WORK/aar/jni/arm64-v8a/libonnxruntime.so" vendor/aar/jni/arm64-v8a/
cp "$WORK/aar/jni/arm64-v8a/libsherpa-onnx-jni.so" vendor/aar/jni/arm64-v8a/

echo "==> 2/4 准备标准女声（MeloTTS 中文 int8，MIT）"
MELO_DIR="$WORK/vits-melo-tts-zh_en"
if [ ! -f "$MELO_DIR/model.int8.onnx" ] || [ ! -s "$MELO_DIR/model.int8.onnx" ]; then
  mkdir -p "$MELO_DIR"
  [ -f "$WORK/vits-melo-tts-zh_en.tar.bz2" ] || curl -L --retry 3 -sS -o "$WORK/vits-melo-tts-zh_en.tar.bz2" \
    "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-melo-tts-zh_en.tar.bz2"
  tar xjf "$WORK/vits-melo-tts-zh_en.tar.bz2" -C "$WORK"
  # 官方 tar 里的 model.int8.onnx 是 LFS 指针，真正权重需从 Hugging Face 镜像下载
  rm -f "$MELO_DIR/model.int8.onnx"
  curl -L --retry 3 -sS -o "$MELO_DIR/model.int8.onnx" \
    "https://hf-mirror.com/csukuangfj/vits-melo-tts-zh_en/resolve/main/model.int8.onnx"
fi
mkdir -p assets/tts/melo
cp "$MELO_DIR/model.int8.onnx" "$MELO_DIR/lexicon.txt" "$MELO_DIR/tokens.txt" \
   "$MELO_DIR/date.fst" "$MELO_DIR/number.fst" "$MELO_DIR/phone.fst" "$MELO_DIR/new_heteronym.fst" \
   "$MELO_DIR/LICENSE" assets/tts/melo/
[ -f assets/tts/melo/LICENSE.txt ] || cp assets/tts/melo/LICENSE assets/tts/melo/LICENSE.txt

echo "==> 3/4 准备沉稳男声（Piper Chaowen 中文 int8，CC0）"
CHAO_DIR="$WORK/vits-piper-zh_CN-chaowen-medium-int8"
if [ ! -f "$CHAO_DIR/zh_CN-chaowen-medium.onnx" ]; then
  [ -f "$WORK/vits-piper-zh_CN-chaowen-medium-int8.tar.bz2" ] || curl -L --retry 3 -sS -o "$WORK/vits-piper-zh_CN-chaowen-medium-int8.tar.bz2" \
    "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-zh_CN-chaowen-medium-int8.tar.bz2"
  tar xjf "$WORK/vits-piper-zh_CN-chaowen-medium-int8.tar.bz2" -C "$WORK"
fi
mkdir -p assets/tts/chaowen
cp "$CHAO_DIR/zh_CN-chaowen-medium.onnx" "$CHAO_DIR/lexicon.txt" "$CHAO_DIR/tokens.txt" \
   "$CHAO_DIR/date.fst" "$CHAO_DIR/number.fst" "$CHAO_DIR/phone.fst" assets/tts/chaowen/
[ -f "$CHAO_DIR/zh_CN-chaowen-medium.onnx.json" ] && cp "$CHAO_DIR/zh_CN-chaowen-medium.onnx.json" assets/tts/chaowen/ || true
[ -f "$CHAO_DIR/MODEL_CARD" ] && cp "$CHAO_DIR/MODEL_CARD" assets/tts/chaowen/MODEL_CARD.txt || true

echo "==> 3.1/4 准备甜美女声（Piper 小雅 中文 int8）与故事男声（vits-zh-hf-fanchen-wnj）"
XY_DIR="$WORK/vits-piper-zh_CN-xiao_ya-medium-int8"
if [ ! -f "$XY_DIR/zh_CN-xiao_ya-medium.onnx" ]; then
  [ -f "$WORK/vits-piper-zh_CN-xiao_ya-medium-int8.tar.bz2" ] || curl -L --retry 3 -sS -o "$WORK/vits-piper-zh_CN-xiao_ya-medium-int8.tar.bz2" \
    "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-zh_CN-xiao_ya-medium-int8.tar.bz2"
  tar xjf "$WORK/vits-piper-zh_CN-xiao_ya-medium-int8.tar.bz2" -C "$WORK"
fi
mkdir -p assets/tts/xiaoya
cp "$XY_DIR/zh_CN-xiao_ya-medium.onnx" "$XY_DIR/lexicon.txt" "$XY_DIR/tokens.txt" \
   "$XY_DIR/date.fst" "$XY_DIR/number.fst" "$XY_DIR/phone.fst" assets/tts/xiaoya/

KQ_DIR="$WORK/vits-zh-hf-fanchen-wnj"
if [ ! -f "$KQ_DIR/vits-zh-hf-fanchen-wnj.onnx" ]; then
  [ -f "$WORK/vits-zh-hf-fanchen-wnj.tar.bz2" ] || curl -L --retry 3 -sS -o "$WORK/vits-zh-hf-fanchen-wnj.tar.bz2" \
    "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-zh-hf-fanchen-wnj.tar.bz2"
  tar xjf "$WORK/vits-zh-hf-fanchen-wnj.tar.bz2" -C "$WORK"
fi
mkdir -p assets/tts/narrator
cp "$KQ_DIR/vits-zh-hf-fanchen-wnj.onnx" "$KQ_DIR/lexicon.txt" "$KQ_DIR/tokens.txt" \
   "$KQ_DIR/date.fst" "$KQ_DIR/number.fst" "$KQ_DIR/phone.fst" "$KQ_DIR/new_heteronym.fst" assets/tts/narrator/

echo "==> 4/4 准备离线语音识别模型（SenseVoice-Small 中英日韩粤 int8，2024-07-17）"
SV_DIR="$WORK/sensevoice-2024-07-17"
mkdir -p "$SV_DIR" assets/asr/sensevoice
if [ ! -s "$SV_DIR/model.int8.onnx" ]; then
  curl -L --retry 3 -sS -o "$SV_DIR/model.int8.onnx" \
    "https://hf-mirror.com/chris-cao/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17/resolve/main/model.int8.onnx"
fi
if [ ! -s "$SV_DIR/tokens.txt" ]; then
  curl -L --retry 3 -sS -o "$SV_DIR/tokens.txt" \
    "https://hf-mirror.com/chris-cao/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17/resolve/main/tokens.txt"
fi
cp "$SV_DIR/model.int8.onnx" "$SV_DIR/tokens.txt" assets/asr/sensevoice/

echo "==> 完成。请确认 build/android.jar 已存在（Android SDK platforms/android-34/android.jar），然后执行：bash build.sh"
