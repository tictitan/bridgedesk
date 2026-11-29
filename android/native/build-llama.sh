#!/usr/bin/env bash
# Builds Aria's offline engine: llama.cpp's llama-server, cross-compiled for arm64 Android as one
# static executable. It is shipped inside the APK as lib/arm64-v8a/libllama_server.so (Android only
# lets apps execute files from their native-library dir) and started on 127.0.0.1 by LocalLlm.java.
#
# Needs the Android NDK (ANDROID_NDK / ANDROID_NDK_HOME / ANDROID_NDK_LATEST_HOME, or $SDK/ndk/*),
# CMake and git. CI runs this once per llama.cpp tag and caches the result.
set -euo pipefail

LLAMA_TAG="${LLAMA_TAG:-b12845}"
HERE="$(cd "$(dirname "$0")" && pwd)"
SRC="$HERE/llama.cpp"
OUTLIB="$HERE/../jniLibs/arm64-v8a"
SDK="${ANDROID_SDK:-${ANDROID_HOME:-}}"

NDK="${ANDROID_NDK:-${ANDROID_NDK_HOME:-${ANDROID_NDK_LATEST_HOME:-}}}"
if [ -z "$NDK" ] && [ -n "$SDK" ]; then NDK="$(ls -d "$SDK"/ndk/*/ 2>/dev/null | sort -V | tail -1)"; NDK="${NDK%/}"; fi
[ -n "$NDK" ] && [ -f "$NDK/build/cmake/android.toolchain.cmake" ] || { echo "Android NDK not found (set ANDROID_NDK)"; exit 1; }
echo "NDK: $NDK   llama.cpp: $LLAMA_TAG"

if [ ! -d "$SRC/.git" ]; then
  git clone --depth 1 --branch "$LLAMA_TAG" https://github.com/ggml-org/llama.cpp "$SRC"
else
  ( cd "$SRC" && git fetch --depth 1 origin "refs/tags/$LLAMA_TAG:refs/tags/$LLAMA_TAG" && git checkout -q "$LLAMA_TAG" )
fi

# armv8.2-a+dotprod: every 64-bit Galaxy/Pixel since ~2019; much faster int8 matmul than baseline.
cmake -S "$SRC" -B "$SRC/build-android" \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-28 -DANDROID_STL=c++_static \
  -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=OFF \
  -DGGML_NATIVE=OFF -DGGML_CPU_ARM_ARCH=armv8.2-a+dotprod -DGGML_OPENMP=OFF -DGGML_LLAMAFILE=OFF \
  -DLLAMA_OPENSSL=OFF -DLLAMA_CURL=OFF \
  -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_EXAMPLES=OFF -DLLAMA_BUILD_SERVER=ON -DLLAMA_BUILD_TOOLS=ON
cmake --build "$SRC/build-android" --config Release --target llama-server -j "$(nproc 2>/dev/null || echo 4)"

BIN="$(find "$SRC/build-android" -type f -name llama-server | head -1)"
[ -n "$BIN" ] || { echo "llama-server was not produced"; exit 1; }
mkdir -p "$OUTLIB"
STRIP="$(ls "$NDK"/toolchains/llvm/prebuilt/*/bin/llvm-strip* 2>/dev/null | head -1)"
cp "$BIN" "$OUTLIB/libllama_server.so"
[ -n "$STRIP" ] && "$STRIP" --strip-unneeded "$OUTLIB/libllama_server.so" || true
ls -la "$OUTLIB/libllama_server.so"
