#!/usr/bin/env bash
# Puts the Node.js runtime into the APK sources: libnode.so (nodejs-mobile v18.20.4, armeabi-v7a) and
# libc++_shared.so from the Android NDK. Both are large and downloaded, so they are not in git.
set -euo pipefail
cd "$(dirname "$0")"
VER=v18.20.4
ZIP="nodejs-mobile-$VER-android.zip"
URL="https://github.com/nodejs-mobile/nodejs-mobile/releases/download/$VER/$ZIP"
SHA256=${NODEJS_MOBILE_SHA256:-bd7321eaa1a7602fbe0bb87302df2d79d87835cf4363fbdd17c350dbb485c2af}
LIBS=app/src/main/jniLibs/armeabi-v7a
CACHE="${NAKI_CACHE:-.cache}"
mkdir -p "$LIBS" "$CACHE"
if [ ! -f "$LIBS/libnode.so" ]; then
  [ -f "$CACHE/$ZIP" ] || curl -fL -o "$CACHE/$ZIP" "$URL"
  if [ -n "$SHA256" ]; then echo "$SHA256  $CACHE/$ZIP" | sha256sum -c -; fi
  unzip -q -o -j "$CACHE/$ZIP" "bin/armeabi-v7a/libnode.so" -d "$LIBS"
fi
if [ ! -f "$LIBS/libc++_shared.so" ]; then
  SDK="${ANDROID_HOME:-${LOCALAPPDATA:-$HOME}/Android/Sdk}"
  NDK="${ANDROID_NDK_HOME:-$(ls -d "$SDK"/ndk/* 2>/dev/null | sort -V | tail -1)}"
  CXXLIB=$(find "$NDK/toolchains/llvm/prebuilt" -path "*arm-linux-androideabi/libc++_shared.so" 2>/dev/null | head -1)
  [ -n "$CXXLIB" ] || { echo "libc++_shared.so not found: install the Android NDK or set ANDROID_NDK_HOME" >&2; exit 1; }
  cp "$CXXLIB" "$LIBS/"
fi
ls -la "$LIBS"
