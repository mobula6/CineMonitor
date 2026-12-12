# CineMonitor Media 第三方 C 依赖编译清单（iOS 10.3.3 ARM64）

> **目标读者**：`ios10-researcher`（Build & Device Engineer）  
> **宿主机约束**：8GB RAM，无完整 Xcode（仅 CommandLineTools Apple clang 17 + `~/sdk/iPhoneOS10.3.sdk`）  
> **编译纪律**：**严格串行逐库编译**，每库 `-j2`（或最高 `-j4`），所有产物统一安装至：
> `./third_party/ios-arm64/`（含 `include/` 与 `lib/*.a`）。

---

## 一、推荐版本与开源许可证总览

| 库名 | 推荐版本 | 语言标准 | 用途 | 预估 `.a` 体积 | 开源许可证 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **`mbedtls`** | **`2.28.9` LTS** | 纯 C99 | DTLS 1.2 + `DTLS_SRTP` 密钥导出 + RSA 证书 | ~450 KB | **Apache-2.0** |
| **`libjuice`** | **`v1.5.2`** | 纯 C99 | 轻量 ICE / STUN 连通性（零外部依赖） | ~60 KB | **MPL-2.0** |
| **`libsrtp`** | **`v2.6.0`** | 纯 C99 | SRTP / SRTCP 加解密（内置 AES-GCM/CM） | ~220 KB | **BSD-3-Clause** |
| **`usrsctp`** | **`0.9.5.0`**（或最新 master） | 纯 C99 | SCTP over DTLS（WebRTC DataChannel `signaling-channel`） | ~450 KB | **BSD-3-Clause** |
| **`libopus`** | **`1.5.2`** | 纯 C89/C99 | 48kHz 立体声 Opus 音频解码 | ~320 KB | **BSD-3-Clause** |
| **`FFmpeg`（极致精简）** | **`6.1.2` LTS** | C99 + ARM64 NEON ASM | iOS 10.3.3 HEVC 8-bit 1080p30 低延迟软解（仅 `hevc` decoder + parser） | ~3–5 MB | **LGPL 2.1+**（禁 GPL/nonfree） |

> **为什么选 `mbedtls 2.28.9 LTS` 而非 3.6？**  
> `CMWebRTCEngine.m` 直接对接了 `mbedtls 2.28 LTS` 的稳定 API（`mbedtls_ssl_conf_curves`、`mbedtls_ssl_set_export_keys_cb`、`mbedtls_sha256_ret`、`mbedtls_ssl_set_mtu`），且 2.28 LTS 无需 Python `jinja2`/`jsonschema` 生成代码，在纯 CommandLineTools 环境下零依赖一键编过。

---

## 二、统一交叉编译环境变量（iOS 10.3.3 ARM64 + CLT）

在开始串行编译前，先导出以下环境变量（适配本机无 Xcode 场景）：

```bash
export SDKROOT="$HOME/sdk/iPhoneOS10.3.sdk"
export PREFIX="./third_party/ios-arm64"
export CC="$(xcrun --find clang)"
export AR="$(xcrun --find ar)"
export RANLIB="$(xcrun --find ranlib)"

export COMMON_CFLAGS="-target arm64-apple-ios10.3 -isysroot ${SDKROOT} -O2 -fPIC -DNDEBUG"
export COMMON_LDFLAGS="-target arm64-apple-ios10.3 -isysroot ${SDKROOT} -Wl,-ld_classic"

mkdir -p "${PREFIX}/include" "${PREFIX}/lib"
```

---

## 三、逐库编译指令（串行执行，每次 `-j2`）

### 1. `mbedtls 2.28.9`（务必开启 `MBEDTLS_SSL_DTLS_SRTP` 与 `MBEDTLS_SSL_EXPORT_KEYS`）

```bash
# 下载源码: https://github.com/Mbed-TLS/mbedtls/archive/refs/tags/v2.28.9.tar.gz
cd mbedtls-2.28.9

# 开启 DTLS-SRTP 与密钥导出宏（WebRTC 必需）
python3 - <<'EOF'
p = "include/mbedtls/config.h"
s = open(p).read()
for macro in ("MBEDTLS_SSL_DTLS_SRTP", "MBEDTLS_SSL_EXPORT_KEYS"):
    s = s.replace(f"//#define {macro}", f"#define {macro}")
open(p, "w").write(s)
EOF

cmake -B build-ios \
  -DCMAKE_SYSTEM_NAME=Darwin \
  -DCMAKE_OSX_ARCHITECTURES=arm64 \
  -DCMAKE_OSX_SYSROOT="${SDKROOT}" \
  -DCMAKE_C_COMPILER="${CC}" \
  -DCMAKE_C_FLAGS="${COMMON_CFLAGS}" \
  -DCMAKE_INSTALL_PREFIX="${PREFIX}" \
  -DENABLE_PROGRAMS=OFF \
  -DENABLE_TESTING=OFF \
  -DUSE_SHARED_MBEDTLS_LIBRARY=OFF \
  -DUSE_STATIC_MBEDTLS_LIBRARY=ON

cmake --build build-ios -j2
cmake --install build-ios
```
- **预期产物**：`libmbedtls.a`、`libmbedx509.a`、`libmbedcrypto.a` + `include/mbedtls/*.h`。

---

### 2. `libjuice v1.5.2`

```bash
# 下载源码: https://github.com/paullouisageneau/libjuice/archive/refs/tags/v1.5.2.tar.gz
cd libjuice-1.5.2

cmake -B build-ios \
  -DCMAKE_SYSTEM_NAME=Darwin \
  -DCMAKE_OSX_ARCHITECTURES=arm64 \
  -DCMAKE_OSX_SYSROOT="${SDKROOT}" \
  -DCMAKE_C_COMPILER="${CC}" \
  -DCMAKE_C_FLAGS="${COMMON_CFLAGS}" \
  -DCMAKE_INSTALL_PREFIX="${PREFIX}" \
  -DBUILD_SHARED_LIBS=OFF \
  -DNO_TESTS=ON \
  -DNO_SERVER=ON

cmake --build build-ios -j2
cmake --install build-ios
```
- **预期产物**：`libjuice-static.a`（或 `libjuice.a`）+ `include/juice/juice.h`。

---

### 3. `libsrtp v2.6.0`（纯内置加密，无 OpenSSL 依赖）

```bash
# 下载源码: https://github.com/cisco/libsrtp/archive/refs/tags/v2.6.0.tar.gz
cd libsrtp-2.6.0

cmake -B build-ios \
  -DCMAKE_SYSTEM_NAME=Darwin \
  -DCMAKE_OSX_ARCHITECTURES=arm64 \
  -DCMAKE_OSX_SYSROOT="${SDKROOT}" \
  -DCMAKE_C_COMPILER="${CC}" \
  -DCMAKE_C_FLAGS="${COMMON_CFLAGS}" \
  -DCMAKE_INSTALL_PREFIX="${PREFIX}" \
  -DENABLE_OPENSSL=OFF \
  -DENABLE_MBEDTLS=OFF \
  -DENABLE_NSS=OFF \
  -DBUILD_SHARED_LIBS=OFF \
  -DTEST_APPS=OFF \
  -DBUILD_WITH_WARNINGS=OFF

cmake --build build-ios -j2
cmake --install build-ios
```
- **预期产物**：`libsrtp2.a` + `include/srtp2/srtp.h`。

---

### 4. `usrsctp 0.9.5.0`

```bash
# 下载源码: https://github.com/sctplab/usrsctp/archive/refs/tags/0.9.5.0.tar.gz
cd usrsctp-0.9.5.0

cmake -B build-ios \
  -DCMAKE_SYSTEM_NAME=Darwin \
  -DCMAKE_OSX_ARCHITECTURES=arm64 \
  -DCMAKE_OSX_SYSROOT="${SDKROOT}" \
  -DCMAKE_C_COMPILER="${CC}" \
  -DCMAKE_C_FLAGS="${COMMON_CFLAGS} -Wno-error" \
  -DCMAKE_INSTALL_PREFIX="${PREFIX}" \
  -Dsctp_build_shared_lib=OFF \
  -Dsctp_build_programs=OFF \
  -Dsctp_inet=OFF \
  -Dsctp_inet6=OFF \
  -Dsctp_debug=OFF \
  -Dsctp_werror=OFF

cmake --build build-ios -j2
cmake --install build-ios
```
- **说明**：关闭 `sctp_inet` / `sctp_inet6` 仅保留 `AF_CONN`（SCTP-over-DTLS），体积最小且避免 iOS 10 私有 socket 头文件冲突。
- **预期产物**：`libusrsctp.a` + `include/usrsctp.h`。

---

### 5. `libopus 1.5.2`

```bash
# 下载源码: https://downloads.xiph.org/releases/opus/opus-1.5.2.tar.gz
cd opus-1.5.2

cmake -B build-ios \
  -DCMAKE_SYSTEM_NAME=Darwin \
  -DCMAKE_OSX_ARCHITECTURES=arm64 \
  -DCMAKE_OSX_SYSROOT="${SDKROOT}" \
  -DCMAKE_C_COMPILER="${CC}" \
  -DCMAKE_C_FLAGS="${COMMON_CFLAGS}" \
  -DCMAKE_INSTALL_PREFIX="${PREFIX}" \
  -DBUILD_SHARED_LIBS=OFF \
  -DOPUS_BUILD_PROGRAMS=OFF \
  -DOPUS_BUILD_TESTING=OFF \
  -DOPUS_BUILD_SHARED_LIBRARY=OFF \
  -DOPUS_INSTALL_PKG_CONFIG_MODULE=OFF

cmake --build build-ios -j2
cmake --install build-ios
```
- **预期产物**：`libopus.a` + `include/opus/opus.h`。

---

### 6. `FFmpeg 6.1.2 LTS`（极致精简 LGPL 2.1+，仅 `hevc` 解码器 + ARM64 NEON）

```bash
# 下载源码: https://ffmpeg.org/releases/ffmpeg-6.1.2.tar.xz
cd ffmpeg-6.1.2

./configure \
  --target-os=darwin \
  --arch=arm64 \
  --cc="${CC}" \
  --sysroot="${SDKROOT}" \
  --enable-cross-compile \
  --disable-gpl \
  --disable-nonfree \
  --disable-programs \
  --disable-doc \
  --disable-debug \
  --disable-autodetect \
  --disable-everything \
  --disable-avdevice \
  --disable-avformat \
  --disable-avfilter \
  --disable-swscale \
  --disable-swresample \
  --disable-postproc \
  --disable-network \
  --disable-videotoolbox \
  --disable-audiotoolbox \
  --enable-avcodec \
  --enable-avutil \
  --enable-decoder=hevc \
  --enable-parser=hevc \
  --enable-neon \
  --enable-asm \
  --enable-pthreads \
  --enable-pic \
  --enable-static \
  --disable-shared \
  --extra-cflags="-target arm64-apple-ios10.3 -isysroot ${SDKROOT} -O2 -fPIC" \
  --extra-ldflags="-target arm64-apple-ios10.3 -isysroot ${SDKROOT} -Wl,-ld_classic" \
  --prefix="${PREFIX}"

make -j2 && make install
```
- **预期产物**：`libavcodec.a` + `libavutil.a` + `include/libavcodec/avcodec.h`、`include/libavutil/*.h`。
- **合规备注**：关闭全部 GPL/nonfree 组件，遵循 LGPL 2.1+；个人自用静态链接无限制，若未来对外分发可改为动态链接 Embedded Framework 并附带 LGPL 声明与源码链接。

---

## 四、主工程 `scripts/build.sh` 链接参数参考

当上述 5 个库编译完成后，在 `scripts/build.sh` 中增加：

- **编译头文件路径**：`-I"third_party/ios-arm64/include"`
- **静态库链接顺序**（注意被依赖库放后面）：
  ```bash
  -L"third_party/ios-arm64/lib" \
  -ljuice-static \
  -lusrsctp \
  -lsrtp2 \
  -lmbedtls -lmbedx509 -lmbedcrypto \
  -lopus \
  -lavcodec -lavutil \
  -lz -lbz2 -liconv
  ```
- **所需 Apple 系统框架**（Media 层）：
  ```bash
  -framework VideoToolbox \
  -framework CoreMedia \
  -framework CoreVideo \
  -framework AVFoundation \
  -framework AudioToolbox \
  -framework Accelerate
  ```

> **优雅降级编译保护**：`CMWebRTCEngine.m` 与 `CMAudioEngine.m` 均使用 `__has_include(...)` 条件编译保护。在 `third_party/ios-arm64/` 尚未编译就绪前，整个 `Media/` 目录依然可以零报错通过 clang 编译，便于前期先跑通 UIKit + Metal 骨架真机验证；一旦 5 个库落盘，无需修改业务代码即可自动激活完整 WebRTC + Opus 媒体管线。
