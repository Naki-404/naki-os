#!/usr/bin/env bash
# Builds libnakinode.so (the JNI bridge) for armeabi-v7a with the Android NDK.
# Needs: ANDROID_NDK_HOME (or the NDK under $ANDROID_HOME/ndk/<version>) and libnode.so from
# nodejs-mobile in app/src/main/jniLibs/armeabi-v7a (link/fetch-node.sh puts it there).
# The output is committed, so only someone changing nakinode.cpp needs to run this.
set -euo pipefail
cd "$(dirname "$0")/.."
SDK="${ANDROID_HOME:-${LOCALAPPDATA:-$HOME}/Android/Sdk}"
NDK="${ANDROID_NDK_HOME:-$(ls -d "$SDK"/ndk/* 2>/dev/null | sort -V | tail -1)}"
[ -d "$NDK" ] || { echo "Android NDK not found; set ANDROID_NDK_HOME" >&2; exit 1; }
HOST=$(ls "$NDK/toolchains/llvm/prebuilt" | head -1)
BIN="$NDK/toolchains/llvm/prebuilt/$HOST/bin"
CXX="$BIN/armv7a-linux-androideabi26-clang++"
[ -x "$CXX" ] || CXX="$CXX.cmd"
LIBS=app/src/main/jniLibs/armeabi-v7a
[ -f "$LIBS/libnode.so" ] || { echo "Run link/fetch-node.sh first (needs libnode.so)" >&2; exit 1; }
"$CXX" -shared -fPIC -O2 -std=c++17 -Wall -o "$LIBS/libnakinode.so" native/nakinode.cpp \
    -L"$LIBS" -lnode -llog -Wl,--no-undefined -Wl,-z,max-page-size=16384
"$BIN/llvm-strip" --strip-unneeded "$LIBS/libnakinode.so"
echo "built $LIBS/libnakinode.so ($(wc -c < "$LIBS/libnakinode.so") bytes)"
