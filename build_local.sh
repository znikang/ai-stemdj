#!/usr/bin/env bash
# Builds the debug APK on your own computer (no GitHub Actions needed).
#   git clone https://github.com/znikang/ai-stemdj && cd ai-stemdj && ./build_local.sh
# Downloads the models into app/src/main/assets and builds with the Gradle
# wrapper (Gradle 8.11.1, downloaded on first run) on JDK 17 or 21.
# Installs to a USB-connected phone with --install.
set -euo pipefail
cd "$(dirname "$0")"
A=app/src/main/assets
mkdir -p "$A"
REL=https://github.com/znikang/ai-stemdj/releases/download/models
get() { [ -s "$A/$1" ] || { echo "下載 $1"; curl -fL --retry 3 -o "$A/$1" "$2"; }; }
get ggml-model-htdemucs-4s-f16.bin "https://huggingface.co/datasets/Retrobear/demucs.cpp/resolve/main/ggml-model-htdemucs-4s-f16.bin"
# htdemucs_6s was dropped (6 stems come from the Mac): don't package old copies
rm -f "$A"/htdemucs_6s*
for f in htdemucs_parts.txt tiny_npu_check.onnx; do get "$f" "$REL/$f"; done
for m in htdemucs; do
  for p in $(grep '^part ' "$A/${m}_parts.txt" | cut -d' ' -f2); do get "$p" "$REL/$p"; done
done
export ANDROID_HOME=${ANDROID_HOME:-$HOME/Library/Android/sdk}
[ -f local.properties ] || echo "sdk.dir=$ANDROID_HOME" > local.properties

# Gradle 8.11 + AGP 8.7 need JDK 17 or 21 (JDK 24+ fails, e.g. "A restricted
# method in java.lang.System has been called"). Pick one if JAVA_HOME isn't.
jdk_major() { "$1/bin/java" -version 2>&1 | head -1 | sed -E 's/.*version "([0-9]+).*/\1/'; }
ok_jdk() { [ -x "$1/bin/java" ] && case "$(jdk_major "$1")" in 17|21) return 0;; esac; return 1; }
if [ -z "${JAVA_HOME:-}" ] || ! ok_jdk "$JAVA_HOME"; then
  JAVA_HOME=""
  for c in "$(/usr/libexec/java_home -v 17 2>/dev/null)" "$(/usr/libexec/java_home -v 21 2>/dev/null)" \
           "/Applications/Android Studio.app/Contents/jbr/Contents/Home"; do
    if [ -n "$c" ] && ok_jdk "$c"; then JAVA_HOME="$c"; break; fi
  done
  if [ -z "$JAVA_HOME" ]; then
    echo "需要 JDK 17 或 21（找不到）。安裝：brew install --cask temurin@17 ，再執行一次。"
    exit 1
  fi
  export JAVA_HOME
fi
echo "JDK：$JAVA_HOME"
./gradlew assembleDebug
APK=app/build/outputs/apk/debug/app-debug.apk
echo "完成：$APK"
if [ "${1:-}" = "--install" ]; then "$ANDROID_HOME/platform-tools/adb" install -r "$APK"; fi
