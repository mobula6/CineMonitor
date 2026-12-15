#!/bin/bash
# Serial cross-compilation of CineMonitor's 5 lightweight C99 WebRTC/Opus static libraries
# for iOS 10.3.3 ARM64 (8GB RAM safe: serial, -j2, sources cached in /tmp/cine_deps_src).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SDK="${IOS10_SDK:-$HOME/sdk/iPhoneOS10.3.sdk}"
PREFIX="$ROOT/third_party/ios-arm64"
SRC_CACHE="/tmp/cine_deps_src"
JOBS="${JOBS:-2}"

if [ ! -d "$SDK/System/Library/Frameworks/UIKit.framework" ]; then
  echo "ERROR: iPhoneOS10.3.sdk not found at $SDK" >&2
  exit 1
fi
if ! command -v cmake >/dev/null 2>&1; then
  echo "ERROR: cmake not found in PATH" >&2
  exit 1
fi

CC="$(xcrun --find clang)"
AR="$(xcrun --find ar)"
RANLIB="$(xcrun --find ranlib)"

COMMON_CFLAGS="-target arm64-apple-ios10.3 -miphoneos-version-min=10.3 -isysroot ${SDK} -O2 -fPIC -DNDEBUG"
COMMON_LDFLAGS="-target arm64-apple-ios10.3 -miphoneos-version-min=10.3 -isysroot ${SDK} -Wl,-ld_classic -Wl,-undefined,dynamic_lookup"

CMAKE_COMMON=(
  -DCMAKE_POLICY_VERSION_MINIMUM=3.5
  -DCMAKE_SYSTEM_NAME=Darwin
  -DCMAKE_OSX_ARCHITECTURES=arm64
  -DCMAKE_OSX_SYSROOT="${SDK}"
  -DCMAKE_OSX_DEPLOYMENT_TARGET=10.3
  -DCMAKE_TRY_COMPILE_TARGET_TYPE=STATIC_LIBRARY
  -DCMAKE_C_COMPILER="${CC}"
  -DCMAKE_AR="${AR}"
  -DCMAKE_RANLIB="${RANLIB}"
  -DCMAKE_EXE_LINKER_FLAGS="${COMMON_LDFLAGS}"
  -DCMAKE_SHARED_LINKER_FLAGS="${COMMON_LDFLAGS}"
  -DCMAKE_INSTALL_PREFIX="${PREFIX}"
)

mkdir -p "$PREFIX/include" "$PREFIX/lib" "$SRC_CACHE"

fetch_and_extract() {
  local name="$1"
  local url="$2"
  local dir="$3"
  local tarball="$SRC_CACHE/${name}.tar.gz"
  if [ ! -f "$tarball" ]; then
    echo "  -> Downloading $name..."
    curl -fL --retry 3 -o "$tarball" "$url"
  fi
  rm -rf "$SRC_CACHE/$dir"
  tar -xzf "$tarball" -C "$SRC_CACHE"
}

echo "=== [1/5] mbedtls 2.28.9 ==="
fetch_and_extract "mbedtls-2.28.9" \
  "https://github.com/Mbed-TLS/mbedtls/archive/refs/tags/v2.28.9.tar.gz" \
  "mbedtls-2.28.9"
(
  cd "$SRC_CACHE/mbedtls-2.28.9"
  python3 - <<'PY'
p = "include/mbedtls/config.h"
s = open(p).read()
for macro in ("MBEDTLS_SSL_DTLS_SRTP", "MBEDTLS_SSL_EXPORT_KEYS"):
    s = s.replace(f"//#define {macro}", f"#define {macro}")
open(p, "w").write(s)
PY
  cmake -B build-ios "${CMAKE_COMMON[@]}" \
    -DCMAKE_C_FLAGS="${COMMON_CFLAGS}" \
    -DENABLE_PROGRAMS=OFF \
    -DENABLE_TESTING=OFF \
    -DUSE_SHARED_MBEDTLS_LIBRARY=OFF \
    -DUSE_STATIC_MBEDTLS_LIBRARY=ON
  cmake --build build-ios -j"$JOBS"
  cmake --install build-ios
)

echo "=== [2/5] libjuice v1.5.2 ==="
fetch_and_extract "libjuice-1.5.2" \
  "https://github.com/paullouisageneau/libjuice/archive/refs/tags/v1.5.2.tar.gz" \
  "libjuice-1.5.2"
(
  cd "$SRC_CACHE/libjuice-1.5.2"
  if [ -n "${LIBJUICE_UDP_RCVBUF_BYTES:-}" ]; then
    echo "  -> Patching libjuice UDP SO_RCVBUF to ${LIBJUICE_UDP_RCVBUF_BYTES} bytes"
    python3 -c "p='src/udp.c'; s=open(p).read(); s=s.replace('1 * 1024 * 1024', '${LIBJUICE_UDP_RCVBUF_BYTES}'); open(p,'w').write(s)"
  fi
  cmake -B build-ios "${CMAKE_COMMON[@]}" \
    -DCMAKE_C_FLAGS="${COMMON_CFLAGS}" \
    -DBUILD_SHARED_LIBS=OFF \
    -DNO_TESTS=ON \
    -DNO_SERVER=ON
  cmake --build build-ios --target juice-static -j"$JOBS"
  cp build-ios/libjuice-static.a "$PREFIX/lib/libjuice-static.a"
  mkdir -p "$PREFIX/include/juice"
  cp include/juice/*.h "$PREFIX/include/juice/"
)

echo "=== [3/5] libsrtp v2.6.0 ==="
fetch_and_extract "libsrtp-2.6.0" \
  "https://github.com/cisco/libsrtp/archive/refs/tags/v2.6.0.tar.gz" \
  "libsrtp-2.6.0"
(
  cd "$SRC_CACHE/libsrtp-2.6.0"
  cmake -B build-ios "${CMAKE_COMMON[@]}" \
    -DCMAKE_C_FLAGS="${COMMON_CFLAGS}" \
    -DENABLE_OPENSSL=OFF \
    -DENABLE_MBEDTLS=OFF \
    -DENABLE_NSS=OFF \
    -DBUILD_SHARED_LIBS=OFF \
    -DTEST_APPS=OFF \
    -DLIBSRTP_TEST_APPS=OFF \
    -DBUILD_WITH_WARNINGS=OFF
  cmake --build build-ios --target srtp2 -j"$JOBS"
  cp build-ios/libsrtp2.a "$PREFIX/lib/libsrtp2.a"
  mkdir -p "$PREFIX/include/srtp2"
  cp include/srtp.h crypto/include/auth.h crypto/include/cipher.h crypto/include/crypto_types.h "$PREFIX/include/srtp2/"
)

echo "=== [4/5] usrsctp 0.9.5.0 ==="
fetch_and_extract "usrsctp-0.9.5.0" \
  "https://github.com/sctplab/usrsctp/archive/refs/tags/0.9.5.0.tar.gz" \
  "usrsctp-0.9.5.0"
(
  cd "$SRC_CACHE/usrsctp-0.9.5.0"
  cmake -B build-ios "${CMAKE_COMMON[@]}" \
    -DCMAKE_C_FLAGS="${COMMON_CFLAGS} -Wno-error -Wno-deprecated-declarations" \
    -Dsctp_build_shared_lib=OFF \
    -Dsctp_build_programs=OFF \
    -Dsctp_inet=OFF \
    -Dsctp_inet6=OFF \
    -Dsctp_debug=OFF \
    -Dsctp_werror=OFF
  cmake --build build-ios -j"$JOBS"
  cmake --install build-ios
)

echo "=== [5/5] libopus 1.5.2 ==="
fetch_and_extract "opus-1.5.2" \
  "https://downloads.xiph.org/releases/opus/opus-1.5.2.tar.gz" \
  "opus-1.5.2"
(
  cd "$SRC_CACHE/opus-1.5.2"
  cmake -B build-ios "${CMAKE_COMMON[@]}" \
    -DCMAKE_C_FLAGS="${COMMON_CFLAGS}" \
    -DBUILD_SHARED_LIBS=OFF \
    -DOPUS_BUILD_PROGRAMS=OFF \
    -DOPUS_BUILD_TESTING=OFF \
    -DOPUS_BUILD_SHARED_LIBRARY=OFF \
    -DOPUS_INSTALL_PKG_CONFIG_MODULE=OFF
  cmake --build build-ios -j"$JOBS"
  cmake --install build-ios
)

echo "=== [6/6] FFmpeg 7.1.1 (LGPL 2.1+, HEVC decoder/parser + ARM64 NEON only) ==="
FF_TAR="$SRC_CACHE/ffmpeg-7.1.1.tar.xz"
if [ ! -f "$FF_TAR" ]; then
  echo "  -> Downloading ffmpeg-7.1.1..."
  curl -fL --retry 3 -o "$FF_TAR" "https://ffmpeg.org/releases/ffmpeg-7.1.1.tar.xz"
fi
rm -rf "$SRC_CACHE/ffmpeg-7.1.1"
tar -xf "$FF_TAR" -C "$SRC_CACHE"
(
  cd "$SRC_CACHE/ffmpeg-7.1.1"
  ./configure \
    --prefix="$PREFIX" \
    --enable-cross-compile \
    --target-os=darwin \
    --arch=arm64 \
    --cc="${CC}" \
    --as="${CC}" \
    --ar="${AR}" \
    --ranlib="${RANLIB}" \
    --strip="$(xcrun --find strip)" \
    --extra-cflags="${COMMON_CFLAGS}" \
    --extra-ldflags="${COMMON_LDFLAGS}" \
    --disable-everything \
    --disable-programs \
    --disable-doc \
    --disable-debug \
    --disable-autodetect \
    --disable-iconv \
    --disable-avformat \
    --disable-avdevice \
    --disable-avfilter \
    --disable-swscale \
    --disable-swresample \
    --disable-postproc \
    --disable-network \
    --disable-videotoolbox \
    --disable-audiotoolbox \
    --disable-coreimage \
    --disable-appkit \
    --disable-avfoundation \
    --disable-securetransport \
    --disable-metal \
    --enable-static \
    --disable-shared \
    --enable-pic \
    --enable-pthreads \
    --enable-neon \
    --enable-asm \
    --enable-decoder=hevc \
    --enable-parser=hevc
  make -j"$JOBS"
  make install
)

echo "=== BUILD COMPLETE ==="
ls -lh "$PREFIX/lib/"*.a
