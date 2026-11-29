#!/usr/bin/env bash
# Builds the debug APK on your own computer (no GitHub Actions needed).
#   git clone https://github.com/znikang/ai-stemdj && cd ai-stemdj && ./build_local.sh
# Needs: JDK 17 and the Android SDK + NDK (Android Studio installs both; set
# ANDROID_HOME if it isn't ~/Library/Android/sdk), and Gradle 8.11 (or open the
# project in Android Studio and press Run instead of the last step).
# Installs to a USB-connected phone with --install.
set -euo pipefail
cd "$(dirname "$0")"
A=app/src/main/assets
mkdir -p "$A"
REL=https://github.com/znikang/ai-stemdj/releases/download/models
get() { [ -s "$A/$1" ] || { echo "下載 $1"; curl -fL --retry 3 -o "$A/$1" "$2"; }; }
get ggml-model-htdemucs-4s-f16.bin "https://huggingface.co/datasets/Retrobear/demucs.cpp/resolve/main/ggml-model-htdemucs-4s-f16.bin"
for f in htdemucs_parts.txt htdemucs_6s_parts.txt tiny_npu_check.onnx; do get "$f" "$REL/$f"; done
for m in htdemucs htdemucs_6s; do
  for p in $(grep '^part ' "$A/${m}_parts.txt" | cut -d' ' -f2); do get "$p" "$REL/$p"; done
done
export ANDROID_HOME=${ANDROID_HOME:-$HOME/Library/Android/sdk}
[ -f local.properties ] || echo "sdk.dir=$ANDROID_HOME" > local.properties
if command -v gradle >/dev/null; then
  gradle assembleDebug
else
  echo "找不到 gradle：用 Android Studio 打開這個資料夾按 Run，或 brew install gradle 後再執行一次。"
  exit 1
fi
APK=app/build/outputs/apk/debug/app-debug.apk
echo "完成：$APK"
if [ "${1:-}" = "--install" ]; then "$ANDROID_HOME/platform-tools/adb" install -r "$APK"; fi
