<div align="center">

<img src="docs/assets/icon.png" width="120" height="120" alt="CineMonitor" />

# CineMonitor

面向 iPad Pro 10.5（iOS 10.3.3）与 Android 平板的 Blackmagic Camera 局域网监看与远程控制客户端。

- **iPad 版**（`CineMonitor/`）：纯 Objective-C + C99 + Metal 1.2，无 Xcode 工程，无 Swift，无 Google libwebrtc。
- **Android 版**（`android/`）：Kotlin + C99（NDK）+ OpenGL ES 3.0 + MediaCodec 硬解，目标 Huawei MatePad 10.4（Android 10 / API 29，arm64-v8a）。

[![Release](https://img.shields.io/github/v/release/mobula6/CineMonitor?style=flat-square&color=FF4F00)](https://github.com/mobula6/CineMonitor/releases)
[![License](https://img.shields.io/badge/License-MIT-34C759?style=flat-square)](LICENSE)
[![iOS](https://img.shields.io/badge/iOS-10.0%2B%20(arm64)-007AFF?style=flat-square)](#兼容性)
[![Android](https://img.shields.io/badge/Android-10%2B%20(API%2029%2C%20arm64--v8a)-3DDC84?style=flat-square)](#android-版)
[![Protocol](https://img.shields.io/badge/Protocol-Remote%20Camera%20v5.0-6B7280?style=flat-square)](#协议与媒体)

</div>

## iPad 0.5.14 · Android 0.3.13

**三指双击进入纯净监看，单击退出。** 纯净模式下单指长按对焦，三指长按开始或停止录制。录制时红框和计时保持可见。

[下载 iPad 版](https://github.com/mobula6/CineMonitor/releases/tag/v0.5.14) · [下载 Android 版](https://github.com/mobula6/CineMonitor/releases/tag/android-v0.3.13) · [完整更新与验证范围](CHANGELOG.md)

| iPad · 普通监看 | Android · 控制轨与录制提示 |
| --- | --- |
| ![iPad 监看界面](docs/assets/ipad-0.5.14.png) | ![Android 监看界面](docs/assets/android-0.3.13.png) |

以上截图取自实机手势测试，使用相同静帧与模拟相机状态。

## 早期版本界面预览

截图均取自 iPad Pro 10.5（iOS 10.3.3）实机，监看端连接同一局域网内运行 Blackmagic Camera 的 iPhone 13。

| 主界面 · 1080p HEVC 30fps 实时监看 | 右侧控制轨 · 镜头切换与相机变焦 |
| :---: | :---: |
| <img src="docs/screenshots/monitor-main.jpg" width="440" alt="主界面" /> | <img src="docs/screenshots/control-rail.jpg" width="440" alt="右侧控制轨" /> |
| 顶栏拍摄参数与时间码、底部 8 项监看辅助、双声道电平表 | 展开 88pt 右侧轨，画面自动缩为 1024×576pt，不遮挡 16:9 区域 |

| 顶部镜头条与变焦标尺 | 右侧纵向变焦标尺 |
| :---: | :---: |
| <img src="docs/screenshots/lens-bar.jpg" width="440" alt="顶部镜头条" /> | <img src="docs/screenshots/zoom-ruler.jpg" width="440" alt="纵向变焦标尺" /> |
| 超广角 / 广角 / 前置切换，光学倍率点与实时焦距提示 | 同一套变焦状态机驱动的纵向标尺，支持跨镜头无级变焦 |

| 离散拍摄帧率面板 | 连接与实时 HUD（英文界面） |
| :---: | :---: |
| <img src="docs/screenshots/shooting-fps.jpg" width="440" alt="拍摄帧率面板" /> | <img src="docs/screenshots/connect-hud.jpg" width="440" alt="连接与 HUD" /> |
| 24 / 25 / 30 / 50 / 60 及 23.976 / 29.97 / 59.94 离散档位 | 顶栏实时显示码率、帧率、连接状态与 HEVC / LUT 信息 |

## Android 版

`android/` 目录是功能对齐 iPad 版 v0.5.14 的原生 Android 实现：Kotlin + C99/NDK + GLES 3.0 单 Pass 渲染 + MediaCodec HEVC/H.264 硬解 + libopus，复用同一套 Blackmagic Remote Camera v5.0 协议与 WebRTC 接收栈，包含 8 项监看辅助、远程控制、诊断中心与中英实时切换。

<p align="center">
  <img src="android/docs/screenshots/34_rail.png" width="700" alt="CineMonitor Android 主界面" />
</p>

- **安装**：从 [Releases](https://github.com/mobula6/CineMonitor/releases) 下载 `CineMonitor-Android-0.3.13-debug.apk`（Android 10 / API 29 及以上，arm64-v8a）。
- **源码与构建**：见 [android/README.md](android/README.md)，包含架构、目录结构、构建步骤、调试钩子与许可说明。
- Android 0.3.13 已通过 335 项 JVM 单测，详见[更新记录](CHANGELOG.md)。

## 功能概览

- **局域网监看**：通过 Bonjour（`_bmd-cam-control._tcp`）发现相机或手动输入 IP，PIN 配对后经 WebRTC 接收 1080p HEVC 视频与 Opus 立体声。预览帧率支持 24 / 30 / 60 fps 热切换，不影响 iPhone 本地录像设置。
- **监看辅助**：峰值对焦、斑马纹、IRE 伪色、实时直方图、亮度波形图、辅助线、3D LUT、画面变换 8 项工具可独立开关；支持 `.cube` LUT 导入、画面局部放大平移（`1.0x–4.0x`）、纯净模式与一键重置。辅助管线在 Metal 单 Pass 中完成，示波器由降采样 Compute Shader 输出。
- **远程控制**：录制启停（可开启长按防误触）、ISO、白平衡与色调、快门速度 / 快门角度双模式、拍摄帧率、镜头切换、前后摄切换、无级变焦与跟焦。参数写入失败时回读相机真实状态并弹出中文提示。
- **原生简体中文界面**：面向 1112×834pt 4:3 横屏布局，16:9 画面上下各留 104pt 安全区容纳参数栏与工具栏，默认零遮挡；支持 App 内实时切换 English。
- **诊断中心**：500 条有界脱敏日志、全链路分桶统计（网络 / SRTP / 乱序 / 组装 / 解码 / 渲染 / 音频）与 CPU / RSS，可复制或导出分享。PIN 只保存在系统 Keychain，日志写入前自动脱敏。

## 安装

从 [Releases](https://github.com/mobula6/CineMonitor/releases) 下载 `CineMonitor-0.5.14-iOS10.3.3.ipa` 与 `SHA256SUMS.txt`，安装前校验：

```sh
shasum -a 256 -c SHA256SUMS.txt
```

- 适用于已越狱并安装 AppSync Unified 的 iPad Pro 10.5（`iPad7,3`，iOS 10.3.3），也可用 AltStore / Sideloadly 或个人证书重签安装。
- iPhone 端需运行 Blackmagic Camera 3.4 及以上，打开 **Remote Camera**，并与 iPad 处于同一局域网。
- 首次连接在 App 内选择相机并输入配对 PIN；之后会记住上次相机并自动重连。
- **Android 版**：从同一 Releases 页面下载 `CineMonitor-Android-0.3.13-debug.apk` 与 `SHA256SUMS.txt`，校验后 `adb install -r` 安装（Android 10 / API 29+，arm64-v8a）。

## 从源码构建

构建需要 macOS、Apple Command Line Tools（`clang`）、`cmake`、`ldid`、`zip`，以及 iPhoneOS 10.3 SDK（`IOS10_SDK` 指向包含 `System/Library/Frameworks/UIKit.framework` 的 SDK 目录）。

```sh
export IOS10_SDK="$HOME/sdk/iPhoneOS10.3.sdk"

./scripts/build_deps.sh   # 交叉编译 mbedtls / libjuice / libsrtp / usrsctp / libopus / FFmpeg 7.1.1
./scripts/build.sh        # 编译、链接、打包 build/CineMonitor.ipa
```

第三方源码与静态库位于 `third_party/`，由 `build_deps.sh` 从上游源码生成，不纳入版本控制。Android 版的构建步骤见 [android/README.md](android/README.md#4-构建测试与安装)。`scripts/build.sh --smoke` 只编译启动骨架，可用于检查工具链。`scripts/deploy.sh` 通过 `ideviceinstaller` 与 `idevicedebug` 将 IPA 安装到 USB 连接的设备并拉起。

## 测试

宿主机上可直接运行协议与 RTP 解包器的 ASan / UBSan 回归及 Fuzz：

```sh
clang -std=c99 -O2 -g -fsanitize=address,undefined -Wall -Wextra -Werror \
  -I CineMonitor/Protocol CineMonitor/Protocol/CMProtobufCodec.c \
  tools/test_protocol_fuzz.c -o /tmp/test_proto_fuzz && /tmp/test_proto_fuzz

clang -std=c99 -O2 -g -fsanitize=address,undefined -Wall -Wextra -Werror \
  -I CineMonitor/Media CineMonitor/Media/CMRTPDepacketizer.c \
  tools/test_rtp_depacketizer.c -o /tmp/test_rtp_depack && /tmp/test_rtp_depack
```

- `tools/test_protocol_fuzz.c`：Protobuf v5.0 编解码与 50,000 次畸形输入 Fuzz。
- `tools/test_rtp_depacketizer.c`：RFC 7798 H.265 乱序重排、序列回绕、丢包恢复与 10,000 次畸形包 Fuzz。
- `tools/probe_bmd.py`：局域网 Blackmagic Camera 协议探查（发现、认证、SDP、属性列表）。
- `tools/bench_hevc_a10x.c`：在真机上运行离线 HEVC 解码基准；`tools/analyze_perf_log.py` 汇总运行日志。

Android 版的 141 项 JVM 单测可通过 `cd android && ./gradlew :app:testDebugUnitTest` 运行（见 [android/README.md](android/README.md)）。

性能数据、真机验收记录与未解决事项分别见 [docs/BENCHMARKS.md](docs/BENCHMARKS.md)、[docs/DEVICE_TEST_REPORT.md](docs/DEVICE_TEST_REPORT.md) 和 [docs/KNOWN_ISSUES.md](docs/KNOWN_ISSUES.md)。各版本变更见 [CHANGELOG.md](CHANGELOG.md)。

## 兼容性

| 设备与系统 | 状态 | 说明 |
| --- | --- | --- |
| iPad Pro 10.5（`iPad7,3`）/ iOS 10.3.3 | 已实机验证 | 主力开发与测试设备，连接、监看、远程控制、录制中 60fps 预览与打包流程均已实测 |
| iPhone 13 / Blackmagic Camera 3.4+ | 已实机验证 | 协议与媒体流基线来源 |
| 其他 arm64 iPad / iOS 10.0 及以上 | 未验证 | 最低部署版本为 10.0，实际兼容性需在目标设备上确认 |
| iPhone / iPod touch | 不支持 | IPA 仅声明 iPad（`UIDeviceFamily = 2`），且布局按 iPad 横屏锁定 |
| 其他 iPhone 型号与系统版本 | 未验证 | 相机端行为可能随 Blackmagic Camera 版本变化 |
| Huawei MatePad 10.4（`BAH3-W09`）/ Android 10（API 29，arm64-v8a） | Android 版已实机验证（界面、渲染探针、媒体 loopback；未与 iPhone 相机端到端） | 见 [android/README.md](android/README.md#兼容性) |
| 其他 Android 10+（API 29+）`arm64-v8a` 设备 | 未验证 | Android 版最低 Android 10（`minSdk 29` / `targetSdk 35`），仅 `arm64-v8a`；Android 9 及以下、32 位/x86 不支持 |

## 协议与媒体

- **控制面**：明文 WebSocket（POSIX RFC 6455）+ SHA-256 双盐挑战响应；建链后经 WebRTC DataChannel 传输 Protobuf v5.0 指令，支持心跳、写后回读、失败回滚与优雅断连。
- **媒体面**：自研 C99 WebRTC 接收栈（libjuice ICE + mbedtls DTLS 1.2 + libsrtp2 + usrsctp SCTP），RTP 解包按 RFC 7798 / RFC 6184 处理 H.265 / H.264，Opus 音频经 AudioUnit 低延迟播放。
- **解码与渲染**：iOS 10.3.3 下 A10X 没有可用的 HEVC 硬解路径（离线固件取证见 [docs/research/07](docs/research/07-iOS10.3.3-AppleD5500-离线固件取证.md)），因此生产配置使用精简裁剪的 FFmpeg 7.1.1 LTS，以 `3T | SLICE` 方式做 HEVC NEON 软解；H.264 走 VideoToolbox。解码后的 YUV420P / NV12 直接送入 Metal 1.2 持久纹理池，运行时编译 MSL 1.2 着色器完成单 Pass 渲染与监看辅助。

分层结构、线程模型与关键协议细节见 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)。硬件 HEVC 的离线研究单独维护在 [mobula6/a10x-hevc](https://github.com/mobula6/a10x-hevc)。

## 已知限制

- 录制期间 Blackmagic Camera 会把监看预览自行提升到约 60fps，A10X 软解 CPU 占用约 70%，仍无掉帧；停止录制后恢复 30fps。
- 相机端同一时间只接受一个控制器。若 App 被系统强杀或 iPad 断电，未来得及发送断开指令，需要在 iPhone 上重新开关一次 Remote Camera。
- iOS 10.3.3 不支持延迟屏幕边缘手势，底部已留 18pt 非交互安全带；片场使用建议开启系统「引导式访问」。
- 30 分钟以上续航与温升、物理秒表端到端延迟、极端 Wi-Fi 漫游等项目尚未完成验收，完整清单见 [docs/KNOWN_ISSUES.md](docs/KNOWN_ISSUES.md)。

## 许可

源码基于 [MIT License](LICENSE) 开源。内置第三方库与参考项目的许可证说明见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)，其中 FFmpeg 7.1.1 为 LGPL 2.1+ 精简构建，`scripts/build_deps.sh` 可完整复现其编译过程。

Blackmagic Design、Blackmagic Camera 是 Blackmagic Design Pty. Ltd. 的商标。CineMonitor 为独立开发的第三方客户端，与 Blackmagic Design 无隶属、授权或合作关系。
