# third_party/src

5 个依赖版本的源码压缩包（与 iPad 版相同版本），供 `scripts/build_deps_android.sh` 解压构建；
压缩包体积较大不纳入版本控制，脚本会在缺失时按下列上游地址自动下载：

| 文件 | 版本 | 用途 |
|---|---|---|
| `mbedtls-2.28.9.tar.gz` | 2.28.9 | DTLS 1.2（开启 `MBEDTLS_SSL_DTLS_SRTP`、`MBEDTLS_SSL_EXPORT_KEYS`） |
| `libjuice-1.5.2.tar.gz` | 1.5.2 | ICE/STUN（LAN，host 候选） |
| `libsrtp-2.6.0.tar.gz` | 2.6.0 | SRTP/SRTCP（内置 crypto） |
| `usrsctp-0.9.5.0.tar.gz` | 0.9.5.0 | SCTP / DataChannel（仅 `AF_CONN`） |
| `opus-1.5.2.tar.gz` | 1.5.2 | Opus 48kHz 立体声解码 |

| 文件 | 上游地址 |
|---|---|
| `mbedtls-2.28.9.tar.gz` | https://github.com/Mbed-TLS/mbedtls/archive/refs/tags/v2.28.9.tar.gz |
| `libjuice-1.5.2.tar.gz` | https://github.com/paullouisageneau/libjuice/archive/refs/tags/v1.5.2.tar.gz |
| `libsrtp-2.6.0.tar.gz` | https://github.com/cisco/libsrtp/archive/refs/tags/v2.6.0.tar.gz |
| `usrsctp-0.9.5.0.tar.gz` | https://github.com/sctplab/usrsctp/archive/refs/tags/0.9.5.0.tar.gz |
| `opus-1.5.2.tar.gz` | https://downloads.xiph.org/releases/opus/opus-1.5.2.tar.gz |

校验：`shasum -a 256 -c SHA256SUMS.txt`（GitHub 归档包校验值随上游打包可能变化，若不一致请以上游发布为准）。
FFmpeg 7.1.1 非必需（Android 用 MediaCodec 硬解）；如需软解兜底，另行下载 FFmpeg 源码单独构建。
