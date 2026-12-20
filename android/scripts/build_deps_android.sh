#!/bin/bash
# 为 Android arm64-v8a (API 29) 交叉编译 5 个原生依赖静态库 → third_party/android-arm64/{include,lib}
# 依赖：系统 cmake（/opt/homebrew/bin/cmake，本机 SDK 无 cmake/ninja 包）+ NDK r27 clang + Unix Makefiles。
# 用法：./scripts/build_deps_android.sh
# 说明：源码压缩包放在 third_party/src（sha256 见 third_party/src/SHA256SUMS.txt）；缺失时自动从上游下载。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
NDK="${ANDROID_NDK_HOME:-$HOME/Library/Android/sdk/ndk/27.3.13750724}"
CMAKE="${CMAKE_BIN:-/opt/homebrew/bin/cmake}"
JOBS="${JOBS:-4}"
TARS="$ROOT/third_party/src"
WORK="$ROOT/third_party/build"
SRCS="$WORK/src"
OUT="$ROOT/third_party/android-arm64"
TOOLCHAIN="$WORK/android-toolchain.cmake"
CROSS="$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin"
CC="$CROSS/aarch64-linux-android29-clang"
AR="$CROSS/llvm-ar"
RANLIB="$CROSS/llvm-ranlib"
NM="$CROSS/llvm-nm"

if [ ! -x "$CMAKE" ]; then echo "ERROR: cmake not found at $CMAKE" >&2; exit 1; fi
if [ ! -x "$CC" ]; then echo "ERROR: NDK clang not found at $CC" >&2; exit 1; fi

mkdir -p "$SRCS" "$OUT/lib" "$OUT/include"

cat > "$TOOLCHAIN" <<EOF
set(CMAKE_SYSTEM_NAME Android)
set(CMAKE_SYSTEM_VERSION 29)
set(CMAKE_ANDROID_ARCH_ABI arm64-v8a)
set(CMAKE_ANDROID_NDK $NDK)
set(CMAKE_C_COMPILER $CC)
set(CMAKE_AR $AR)
set(CMAKE_RANLIB $RANLIB)
set(CMAKE_TRY_COMPILE_TARGET_TYPE STATIC_LIBRARY)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
EOF

# 上游源码地址（与 iPad 版 scripts/build_deps.sh 相同的 5 个版本）
upstream_url() {
  case "$1" in
    mbedtls-2.28.9.tar.gz) echo "https://github.com/Mbed-TLS/mbedtls/archive/refs/tags/v2.28.9.tar.gz" ;;
    libjuice-1.5.2.tar.gz) echo "https://github.com/paullouisageneau/libjuice/archive/refs/tags/v1.5.2.tar.gz" ;;
    libsrtp-2.6.0.tar.gz)  echo "https://github.com/cisco/libsrtp/archive/refs/tags/v2.6.0.tar.gz" ;;
    usrsctp-0.9.5.0.tar.gz) echo "https://github.com/sctplab/usrsctp/archive/refs/tags/0.9.5.0.tar.gz" ;;
    opus-1.5.2.tar.gz)     echo "https://downloads.xiph.org/releases/opus/opus-1.5.2.tar.gz" ;;
    *) echo "" ;;
  esac
}

extract() { # tarball name -> $SRCS/<extracted>
  local tar="$1"
  if [ ! -d "$SRCS/$2" ]; then
    if [ ! -f "$TARS/$tar" ]; then
      local url; url="$(upstream_url "$tar")"
      if [ -z "$url" ]; then echo "ERROR: unknown tarball $tar" >&2; exit 1; fi
      echo "== download $tar"
      mkdir -p "$TARS"
      curl -fL --retry 3 -o "$TARS/$tar" "$url"
    fi
    echo "== extract $tar"
    tar -xf "$TARS/$tar" -C "$SRCS"
  fi
}

cm() { # cm <build_dir> <source_dir> [cmake args...]
  local build="$1"; local src="$2"; shift 2
  "$CMAKE" -S "$src" -B "$build" -G "Unix Makefiles" \
    -DCMAKE_TOOLCHAIN_FILE="$TOOLCHAIN" -DCMAKE_BUILD_TYPE=Release "-DCMAKE_C_FLAGS_RELEASE=-O3 -DNDEBUG -ffile-prefix-map=$ROOT=." \
    -DCMAKE_POLICY_VERSION_MINIMUM=3.5 -DCMAKE_INSTALL_PREFIX="$OUT" "$@"
}

copy_lib() { # copy_lib <found.a> <out-name.a>
  cp -f "$1" "$OUT/lib/$2"
  echo "   -> lib/$2 ($(wc -c < "$OUT/lib/$2" | tr -d ' ') bytes)"
}

# ---------------------------------------------------------------- 1) mbedtls 2.28.9
echo "== [1/5] mbedtls 2.28.9 (DTLS-SRTP + EXPORT_KEYS)"
extract mbedtls-2.28.9.tar.gz mbedtls-2.28.9
# 注意：官方 tarball 的 config.h 默认注释了 MBEDTLS_SSL_DTLS_SRTP（/tmp 旧缓存源码里是手工打开过的），
# 这里通过编译宏启用，不改动解压出的源码。MBEDTLS_SSL_EXPORT_KEYS 在 config.h 中已默认开启。
rm -rf "$WORK/build-mbedtls"
cm "$WORK/build-mbedtls" "$SRCS/mbedtls-2.28.9" \
  -DENABLE_PROGRAMS=OFF -DENABLE_TESTING=OFF \
  -DUSE_SHARED_MBEDTLS_LIBRARY=OFF -DUSE_STATIC_MBEDTLS_LIBRARY=ON \
  -DCMAKE_C_FLAGS="-DMBEDTLS_SSL_DTLS_SRTP -ffile-prefix-map=$ROOT=."
"$CMAKE" --build "$WORK/build-mbedtls" -j"$JOBS"
copy_lib "$WORK/build-mbedtls/library/libmbedtls.a" libmbedtls.a
copy_lib "$WORK/build-mbedtls/library/libmbedx509.a" libmbedx509.a
copy_lib "$WORK/build-mbedtls/library/libmbedcrypto.a" libmbedcrypto.a
cp -R "$SRCS/mbedtls-2.28.9/include/." "$OUT/include/"
# 同步公开头文件配置：与库的 -DMBEDTLS_SSL_DTLS_SRTP 一致，否则消费者 include ssl.h 时看不到 DTLS-SRTP 声明。
perl -pi -e 's|^//#define MBEDTLS_SSL_DTLS_SRTP\b|#define MBEDTLS_SSL_DTLS_SRTP|' "$OUT/include/mbedtls/config.h"
grep -q "^#define MBEDTLS_SSL_DTLS_SRTP" "$OUT/include/mbedtls/config.h" || { echo "ERROR: 无法在 third_party include config.h 中启用 MBEDTLS_SSL_DTLS_SRTP" >&2; exit 1; }
grep -q "^#define MBEDTLS_SSL_EXPORT_KEYS" "$OUT/include/mbedtls/config.h" || { echo "ERROR: MBEDTLS_SSL_EXPORT_KEYS 未启用" >&2; exit 1; }

# ---------------------------------------------------------------- 2) libjuice 1.5.2
echo "== [2/5] libjuice 1.5.2 (static, no tests/server)"
extract libjuice-1.5.2.tar.gz libjuice-1.5.2
cm "$WORK/build-libjuice" "$SRCS/libjuice-1.5.2" \
  -DNO_TESTS=ON -DNO_SERVER=ON -DWARNINGS_AS_ERRORS=OFF -DBUILD_SHARED_LIBS=OFF
"$CMAKE" --build "$WORK/build-libjuice" --target juice-static -j"$JOBS"
JUICE_A="$(find "$WORK/build-libjuice" -name 'libjuice*.a' | head -1)"
copy_lib "$JUICE_A" libjuice.a
cp -R "$SRCS/libjuice-1.5.2/include/." "$OUT/include/"

# ---------------------------------------------------------------- 3) libsrtp 2.6.0
echo "== [3/5] libsrtp 2.6.0 (内置 crypto，无 OpenSSL/MbedTLS/NSS)"
extract libsrtp-2.6.0.tar.gz libsrtp-2.6.0
cm "$WORK/build-libsrtp" "$SRCS/libsrtp-2.6.0" \
  -DENABLE_OPENSSL=OFF -DENABLE_MBEDTLS=OFF -DENABLE_NSS=OFF \
  -DLIBSRTP_TEST_APPS=OFF -DBUILD_SHARED_LIBS=OFF \
  -DENABLE_WARNINGS_AS_ERRORS=OFF -DENABLE_WARNINGS=OFF
"$CMAKE" --build "$WORK/build-libsrtp" -j"$JOBS"
copy_lib "$WORK/build-libsrtp/libsrtp2.a" libsrtp2.a
cp -R "$SRCS/libsrtp-2.6.0/include/." "$OUT/include/" 2>/dev/null || true

# ---------------------------------------------------------------- 4) usrsctp 0.9.5.0
echo "== [4/5] usrsctp 0.9.5.0 (仅 AF_CONN，关闭 inet/inet6)"
extract usrsctp-0.9.5.0.tar.gz usrsctp-0.9.5.0
cm "$WORK/build-usrsctp" "$SRCS/usrsctp-0.9.5.0" \
  -Dsctp_inet=OFF -Dsctp_inet6=OFF -Dsctp_build_shared_lib=OFF \
  -Dsctp_build_programs=OFF -Dsctp_werror=OFF -Dsctp_debug=OFF
"$CMAKE" --build "$WORK/build-usrsctp" -j"$JOBS"
USRSCTP_A="$(find "$WORK/build-usrsctp" -name 'libusrsctp.a' | head -1)"
copy_lib "$USRSCTP_A" libusrsctp.a
cp -f "$SRCS/usrsctp-0.9.5.0/usrsctplib/usrsctp.h" "$OUT/include/usrsctp.h"

# ---------------------------------------------------------------- 5) libopus 1.5.2
echo "== [5/5] libopus 1.5.2 (static)"
extract opus-1.5.2.tar.gz opus-1.5.2
cm "$WORK/build-opus" "$SRCS/opus-1.5.2" \
  -DOPUS_BUILD_SHARED_LIBRARY=OFF -DOPUS_BUILD_PROGRAMS=OFF -DOPUS_BUILD_TESTING=OFF
"$CMAKE" --build "$WORK/build-opus" -j"$JOBS"
copy_lib "$WORK/build-opus/libopus.a" libopus.a
cp -R "$SRCS/opus-1.5.2/include/." "$OUT/include/"

# ---------------------------------------------------------------- 验证
echo "== verify"
for f in libmbedtls.a libmbedx509.a libmbedcrypto.a libjuice.a libsrtp2.a libusrsctp.a libopus.a; do
  if [ ! -f "$OUT/lib/$f" ]; then echo "MISSING: $f" >&2; exit 1; fi
  file "$OUT/lib/$f" | sed 's/^/   /'
done
echo "-- libsrtp 关键符号（AES128_CM_HMAC_SHA1_80 为 srtp.h 内联宏，_32 为导出函数）:"
grep -q "define srtp_crypto_policy_set_aes_cm_128_hmac_sha1_80" "$OUT/include/srtp.h" && echo "   srtp.h: srtp_crypto_policy_set_aes_cm_128_hmac_sha1_80 宏存在"
"$NM" -g --defined-only "$OUT/lib/libsrtp2.a" 2>/dev/null | grep -E "srtp_crypto_policy_set_aes_cm_128_hmac_sha1_32|srtp_create|srtp_protect$|srtp_unprotect$" | sort -u | head -10 || true
echo "-- mbedtls DTLS-SRTP / export keys 符号:"
"$NM" -g --defined-only "$OUT/lib/libmbedtls.a" 2>/dev/null | grep -E "mbedtls_ssl_conf_dtls_srtp_protection_profiles|mbedtls_ssl_conf_export_keys_ext_cb|mbedtls_ssl_get_dtls_srtp_negotiation_result" | sort -u | head -10 || true
if ! "$NM" -g --defined-only "$OUT/lib/libmbedtls.a" 2>/dev/null | grep -q "mbedtls_ssl_conf_dtls_srtp_protection_profiles"; then
  echo "ERROR: libmbedtls.a 缺少 DTLS-SRTP 符号（MBEDTLS_SSL_DTLS_SRTP 未生效）" >&2
  exit 1
fi
echo "OK: 5 个依赖静态库已生成于 $OUT/lib"
