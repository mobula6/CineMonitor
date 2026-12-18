# Third-Party Notices

CineMonitor 通过 `scripts/build_deps.sh` 从上游源码交叉编译以下 C/C99 静态库（目标 `arm64-apple-ios10.3`），版本与许可证如下。构建产物不纳入版本控制。

## 静态链接库

| 组件 | 版本 | 许可证 | 用途与构建选项 |
| --- | --- | --- | --- |
| [Mbed TLS](https://github.com/Mbed-TLS/mbedtls) | 2.28.9 LTS | Apache-2.0 | WebRTC RSA DTLS 1.2 握手与 DTLS-SRTP 密钥导出（启用 `MBEDTLS_SSL_DTLS_SRTP`、`MBEDTLS_SSL_EXPORT_KEYS`） |
| [libjuice](https://github.com/paullouisageneau/libjuice) | v1.5.2 | MPL-2.0 | ICE / STUN 候选协商与 UDP 传输（未修改源码） |
| [libsrtp](https://github.com/cisco/libsrtp) | v2.6.0 | BSD-3-Clause | SRTP / SRTCP 解密与认证 |
| [usrsctp](https://github.com/sctplab/usrsctp) | 0.9.5.0 | BSD-3-Clause | DTLS 之上的用户态 SCTP，承载 WebRTC DataChannel（仅启用 `AF_CONN`） |
| [libopus](https://github.com/xiph/opus) | 1.5.2 | BSD-3-Clause | 48 kHz 立体声 Opus 解码 |
| [FFmpeg](https://ffmpeg.org/) | 7.1.1 LTS | LGPL 2.1 or later | 仅启用 `hevc` 解码器与解析器、ARM64 NEON 与 `avcodec`/`avutil`；关闭 GPL、nonfree、编码器、`avformat`、`avfilter`、`swscale`、`swresample` |

各库的完整许可证文本随上游源码分发，可在 `scripts/build_deps.sh` 下载的源码包中查阅。FFmpeg 采用 `-O2` 构建，未启用任何 GPL 或 nonfree 组件；如需重新链接，可修改 `scripts/build_deps.sh` 与 `scripts/build.sh` 后从官方源码重建。

## 协议与实现参考

调研阶段参考了以下公开项目，仅用于核对 Blackmagic Remote Camera 协议字段与互操作行为：

| 项目 | 许可证 | 使用方式 |
| --- | --- | --- |
| [jimmyvegas29/cineremote](https://github.com/jimmyvegas29/cineremote) | MIT | 核对 Remote Camera v5.0 线级字段号、SHA-256 认证流程与 GStreamer `webrtcbin` 兼容性；CineMonitor 的 `CMProtobufCodec.c`、`CMRemoteAuth.m`、`CMRemoteController.m` 为独立实现 |
| [dantearaujo/bmonitor](https://github.com/dantearaujo/bmonitor) | MIT | 对比 REST API + SRT 路线，未复用代码 |
| [budi641/Blackmagic-Camera-Control-Center](https://github.com/budi641/Blackmagic-Camera-Control-Center) | 无 LICENSE | 仅交叉核对公开 REST API 文档路径，未复制代码 |

## Android 版

Android 版（`android/`）复用上表相同的 5 个 C 库版本（Mbed TLS 2.28.9、libjuice 1.5.2、libsrtp 2.6.0、usrsctp 0.9.5.0、libopus 1.5.2，目标 `arm64-v8a` / API 29），由 `android/scripts/build_deps_android.sh` 从上游源码构建，不链接 FFmpeg；另依赖 AndroidX Core KTX 1.17.0 与 Kotlin Coroutines Android 1.10.2（均为 Apache-2.0）。详见 [android/README.md](android/README.md)。

## 商标

Blackmagic Design、Blackmagic Camera 及相关名称与标识归 Blackmagic Design Pty. Ltd. 所有。本项目为独立开发的第三方局域网监看客户端，与 Blackmagic Design 无隶属、授权或官方背书关系。
