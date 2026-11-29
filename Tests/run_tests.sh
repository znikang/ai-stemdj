#!/usr/bin/env bash
# Builds and runs the core tests on a desktop (Linux/macOS) with sanitizers.
set -euo pipefail
cd "$(dirname "$0")"
SRC="../Core/StemEngine.cpp ../Core/BeatTracker.cpp ../Core/WavIO.cpp ../Core/Resampler.cpp ../Core/Separator.cpp test_core.cpp"
FLAGS="-std=c++17 -O1 -g -Wall -Wextra -I../Core"
CXX=${CXX:-clang++}
mkdir -p build

echo "== ASan + UBSan"
$CXX $FLAGS -fsanitize=address,undefined -fno-omit-frame-pointer $SRC -o build/test_asan -lpthread
./build/test_asan

echo "== TSan"
$CXX $FLAGS -fsanitize=thread $SRC -o build/test_tsan -lpthread
./build/test_tsan
