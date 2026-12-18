#!/bin/bash
# 媒体层测试脚本：
# 1) Host 单元测试（macOS clang）：cm_sdp.c（SDP Offer 解析/Answer 生成/sprop 提取）
#    与 CMRTPDepacketizer.c（RFC 7798 H.265 向量、乱序/回绕、丢包超时、重协商、模糊测试）。
# 2) 真机 loopback 自测：用 NDK clang 交叉编译 cm_device_selftest（链接全部 7 个静态库），
#    通过 adb 推送到 /data/local/tmp 运行，端到端验证 ICE/DTLS/SRTP/SCTP/DataChannel/H.265/Opus/PLI/重协商。
#
# 用法： ./scripts/build_media_tests.sh            # host 测试 + 构建设备自测
#        ./scripts/build_media_tests.sh --device   # 额外 adb 推送并在真机运行
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
TESTS="$ROOT/scripts/media_tests"
MEDIA="$ROOT/app/src/main/cpp/media"
TP="$ROOT/third_party/android-arm64"
BUILD="$ROOT/build/media_tests"
NDK="${ANDROID_NDK_HOME:-$HOME/Library/Android/sdk/ndk/27.3.13750724}"
CROSS="$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin"
DEVICE_SERIAL="${DEVICE_SERIAL:-}"
ADB="${ADB_BIN:-$HOME/.local/bin/adb}"

mkdir -p "$BUILD"

echo "=== [1/2] Host 单元测试（cm_sdp / CMRTPDepacketizer）==="
HOST_CC="$(xcrun --find clang)"
HOST_SDK="$(xcrun --show-sdk-path)"
"$HOST_CC" -isysroot "$HOST_SDK" -std=c99 -O2 -Wall -Wextra -Werror \
  "$TESTS/test_cm_sdp.c" "$MEDIA/cm_sdp.c" -I "$MEDIA" -o "$BUILD/test_cm_sdp"
"$BUILD/test_cm_sdp"
"$HOST_CC" -isysroot "$HOST_SDK" -std=c99 -O2 -Wall -Wextra -Werror \
  "$TESTS/test_rtp_depacketizer.c" "$MEDIA/CMRTPDepacketizer.c" -I "$MEDIA" -o "$BUILD/test_rtp_depacketizer"
"$BUILD/test_rtp_depacketizer"

echo "=== [2/2] 交叉编译设备端 loopback 自测（arm64-v8a / API 29）==="
CC="$CROSS/aarch64-linux-android29-clang"
OUT="$BUILD/cm_device_selftest"
"$CC" -std=c99 -O2 -fPIE -pie -Wall -Wextra -Wno-unused-parameter -Wno-unused-function \
  -I "$MEDIA" -I "$TP/include" \
  "$TESTS/cm_device_selftest.c" "$MEDIA/cm_webrtc_engine.c" "$MEDIA/cm_sdp.c" \
  "$MEDIA/cm_audio.c" "$MEDIA/CMRTPDepacketizer.c" \
  "$TP/lib/libsrtp2.a" "$TP/lib/libusrsctp.a" "$TP/lib/libopus.a" "$TP/lib/libjuice.a" \
  "$TP/lib/libmbedtls.a" "$TP/lib/libmbedx509.a" "$TP/lib/libmbedcrypto.a" \
  -laaudio -llog -lm -landroid -o "$OUT"
echo "built: $OUT ($(wc -c < "$OUT" | tr -d ' ') bytes)"

if [ "${1:-}" = "--device" ]; then
  if [ -z "$DEVICE_SERIAL" ]; then
    echo "ERROR: set DEVICE_SERIAL to the target adb serial for --device runs." >&2
    exit 1
  fi
  echo "=== [device] 推送并在真机运行 ==="
  "$ADB" -s "$DEVICE_SERIAL" push "$OUT" /data/local/tmp/cm_device_selftest >/dev/null
  "$ADB" -s "$DEVICE_SERIAL" shell chmod 755 /data/local/tmp/cm_device_selftest
  "$ADB" -s "$DEVICE_SERIAL" shell /data/local/tmp/cm_device_selftest
fi
