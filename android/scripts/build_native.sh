#!/bin/bash
# 构建 libcmcore.so 并拷贝到 app/src/main/jniLibs/arm64-v8a/。
# 使用 NDK 自带 ndk-build（本机 SDK 无 cmake/ninja 包），不依赖 Gradle externalNativeBuild。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
NDK="${ANDROID_NDK_HOME:-$HOME/Library/Android/sdk/ndk/27.3.13750724}"
JNI_DIR="$ROOT/app/src/main/jniLibs/arm64-v8a"
OUT_OBJ="$ROOT/build/native/obj"
OUT_LIBS="$ROOT/build/native/libs"

if [ ! -x "$NDK/ndk-build" ]; then
  echo "ERROR: ndk-build not found at $NDK/ndk-build (set ANDROID_NDK_HOME)" >&2
  exit 1
fi

mkdir -p "$JNI_DIR" "$OUT_OBJ" "$OUT_LIBS"
"$NDK/ndk-build" \
  -C "$ROOT/app/src/main" \
  NDK_PROJECT_PATH=. \
  APP_BUILD_SCRIPT=cpp/Android.mk \
  NDK_APPLICATION_MK=cpp/Application.mk \
  NDK_OUT="$OUT_OBJ" \
  NDK_LIBS_OUT="$OUT_LIBS" \
  -j4

cp -f "$OUT_LIBS/arm64-v8a/libcmcore.so" "$JNI_DIR/libcmcore.so"
ls -l "$JNI_DIR/libcmcore.so"
file "$JNI_DIR/libcmcore.so"
