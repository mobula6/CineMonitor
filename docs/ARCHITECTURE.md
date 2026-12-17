# CineMonitor 技术架构文档

> **版本**：v0.3.0  
> **目标平台**：iPad Pro 10.5（`iPad7,3`，A10X Fusion ARM64，iOS 10.3.3，ProMotion 120Hz，4:3 `1112×834pt @2x`）  
> **受控源设备**：iPhone 13（Blackmagic Camera iOS 3.4+，Remote Camera 协议 v5.0）  
> **语言与技术栈**：纯 Objective-C (ARC) + C99 + Metal 1.2 + 极简 C 静态依赖（无 Swift、无 React Native、无 Google `libwebrtc`）
> **实机性能基线（v0.3.0 五分钟压测）**：`1920×1080` HEVC Main **`29.84 fps`**（中位 `30.0 fps`、`0` 丢包、`0` 坏帧、`0s` 完全冻结）、在线解码 `5.42 ms`、Metal 推显 `0.62 ms`、RSS `110.0→109.9 MB`（绝对零泄漏）、CPU `46.9%`（占三核总算力 ~15.6%）。

---

## 一、整体分层架构

CineMonitor 采用严格的五层单向依赖架构，核心设计原则是**「控制与媒体解耦、零多余内存拷贝、严格兼容 iOS 10.3.3 API 边界」**：

```mermaid
flowchart TB
    subgraph UI["UI 层 (CineMonitor/UI/)"]
        VC[CMMonitorViewController<br/>4:3 零遮挡主控 / 手势状态机]
        TOP[CMTopBarView<br/>28pt 遥测 + 76pt 参数与时间码]
        BOT[CMBottomToolbarView<br/>8 监看工具 + 双声道电平表]
        RAIL[CMRightControlRail<br/>REC 键 / 变焦 / 跟焦滚轮]
        WHEEL[CMParameterWheelView<br/>预设快选 + 120Hz 阻尼滚轮]
        SCOPE[CMScopeOverlayView<br/>直方图 / 波形 / 矢量安全框]
        CONN[CMConnectionSheetView<br/>Bonjour 列表 / 手动 IP / PIN]
    end

    subgraph APP["App 胶水层 (CineMonitor/App/)"]
        COORD[CMSessionCoordinator<br/>生命周期 / 1Hz 性能遥测 / SIGTERM 优雅退场]
    end

    subgraph PROTO["Protocol 层 (CineMonitor/Protocol/)"]
        DISC[CMBonjourDiscovery<br/>_bmd-cam-control._tcp]
        WS[CMWebSocketClient<br/>POSIX RFC 6455]
        AUTH[CMRemoteAuth<br/>SHA-256 双盐 + Keychain]
        PB[CMProtobufCodec<br/>纯 C99 Protobuf v5.0]
        CTRL[CMRemoteController<br/>状态机 / 心跳 / 写后回读 / 优雅退场]
        STATE[CMCameraState<br/>44 项实时属性与时间码]
    end

    subgraph MEDIA["Media & WebRTC 层 (CineMonitor/Media/)"]
        RTC[CMWebRTCEngine<br/>libjuice + mbedtls 2.28 + libsrtp2 + usrsctp]
        DEP[CMRTPDepacketizer<br/>RFC 7798 H.265 / RFC 6184 H.264 / Opus]
        VDEC[CMVideoDecoder<br/>FFmpeg 7.1.1 HEVC NEON + VT H.264]
        AUD[CMAudioEngine<br/>libopus + SPSC 环形缓冲 + AudioUnit + vDSP]
    end

    subgraph RENDER["Render 层 (CineMonitor/Render/)"]
        MTL[CMMetalRenderer<br/>CAMetalLayer / YUV420P 持久纹理池 / NV12 零拷贝]
        SHD[CMMetalShaders<br/>MSL 1.2 运行时编译: 3D LUT / 伪色 / 斑马 / 峰值 / Compute 示波器]
    end

    VC <--> COORD
    COORD <--> DISC
    COORD <--> CTRL
    CTRL <--> WS
    CTRL <--> AUTH
    CTRL <--> PB
    CTRL --> STATE
    CTRL <-->|CMWebRTCTransport| RTC
    RTC --> DEP
    DEP --> VDEC
    DEP --> AUD
    VDEC -->|YUV420P 3 平面 / NV12| MTL
    MTL --> SHD
    AUD -->|Peak/RMS dBFS| COORD
    COORD --> VC
```

### 各层模块与核心职责

| 目录 | 核心文件 | 职责 |
|---|---|---|
| `CineMonitor/App/` | `main.m`、`AppDelegate.h/.m`、`CMSessionCoordinator.h/.m` | 入口、横屏/ProMotion 配置、模块编排、1Hz 统一分桶性能日志、`SIGTERM` 500ms 优雅断连保护、退后台资源回收 |
| `CineMonitor/Protocol/` | `CMProtocolBridge.h`、`CMBonjourDiscovery.h/.m`、`CMWebSocketClient.h/.m`、`CMRemoteAuth.h/.m`、`CMProtobufCodec.h/.c`、`CMCameraState.h/.m`、`CMRemoteController.h/.m` | Bonjour 服务发现、明文 WS 信令、SHA-256 双盐挑战响应与上次相机记忆、纯 C99 Protobuf v5.0（通过 50,000 次 ASan/UBSan Fuzz）、真实帧率档位 `CMPreviewProfile`、写失败回读回滚与中文错误提示、防双重 LUT 属性暴露、150ms+100ms 优雅退场与指数退避重连 |
| `CineMonitor/Media/` | `CMMediaTypes.h`、`CMWebRTCEngine.h/.m`、`CMRTPDepacketizer.h/.c`、`CMVideoDecoder.h/.m`、`CMAudioEngine.h/.m` | 极简 C99 WebRTC 接收栈、二次 SDP 重协商、统一全链路分桶统计 `CMMediaPipelineStats`、RFC 7798 H.265 32 槽/20ms 乱序重排（通过 10,000 次 ASan/UBSan Fuzz）、`3T \| SLICE` 零帧排队延迟 FFmpeg NEON HEVC 软解、VideoToolbox H.264 硬解、Opus 立体声低延迟播放 + 独立监听音量 + `vDSP` 电平计算 |
| `CineMonitor/Render/` | `CMRenderConfig.h`、`CMMetalShaders.h`、`CMMetalRenderer.h/.m` | MSL 1.2 运行时着色器编译、NV12 与 YUV420P 双格式单 Pass 融合渲染（调色/3D LUT/伪色/斑马纹/Sobel 峰值对焦）、4×4 降采样 Compute Shader 直方图与波形图、按需交互 120Hz `CADisplayLink` 与退后台纹理池释放 |
| `CineMonitor/UI/` & `Resources/` | `CMLocalization.h/.m`、`CMDiagnosticLogger.h/.m`、`CMDiagnosticsViewController.h/.m`、`CMTheme.h/.m`、`CMVectorIcons.h/.m`、`CMTopBarView`、`CMBottomToolbarView`、`CMRightControlRail`、`CMParameterWheelView`、`CMScopeOverlayView`、`CMConnectionSheetView`、`CMMonitorViewController`、`zh-Hans.lproj`/`en.lproj` | 原生默认简体中文/实时英文切换、4:3 1112×834pt 零遮挡专业监看布局、矢量自绘图标、快捷设置抽屉（监听音量/iPad 亮度/录制防误触锁/自动重连）、500 条有界脱敏诊断中心与一键导出报告 |

---

## 二、端到端数据流与线程模型

### 2.1 连接、信令与媒体建链全流程

1. **发现与认证**：`CMBonjourDiscovery` 通过 `NSNetServiceBrowser` 发现 `_bmd-cam-control._tcp.local.`（默认端口 `2222`），解析 IPv4 与 TXT（`name` / `model_name` / `slate_name`）。`CMWebSocketClient` 建立明文 WebSocket，执行 `hello_request` → `hello_response` → `conn_request`（`SHA256(nonce64 || SHA256(PIN || SALT1) || SALT2)`）→ `conn_response(authorized)`。
2. **初始 DataChannel 建链**：iPhone 13 侧由 GStreamer `webrtcbin` 发起 `sdp_offer`（首次可能为空 Offer，需回复最小空 Answer；随后下发 `m=application` DataChannel Offer + ICE Candidates）。`CMWebRTCEngine` 通过 `libjuice` 完成 LAN ICE，随后经 `mbedtls 2.28` 完成 RSA DTLS 1.2 握手与 `usrsctp` SCTP 建链，打开 `signaling-channel` DataChannel（此后手机关闭 WS）。
3. **控制握手与属性同步**：`CMRemoteController` 发送 Protobuf `HelloRequest`（互操作标识 `Blackmagic Camera 3.5.0`），接收 `HelloResponse`（确认 `encoding_video_codecs`），启动 2s 心跳 / 12s 看门狗，并并发读取核心 `PropertyId` 同步 `CMCameraState`。
4. **预览流二次重协商**：`CMRemoteController` 发送 `StartPreviewRequest`（必填 `frame_rate`，针对 iPhone 13 选用 `VIDEO_CODEC_H265_MAIN`，`audio_num_channels_to_stream=2`）；手机经 DataChannel 下发 `WebRtcSdpRequest`（`BUNDLE application0 video1 audio2`，视频 `H265/90000` 带 `sprop-vps/sps/pps`，音频 `OPUS/48000/2` 带 `sprop-stereo=1`）；`CMWebRTCEngine` 生成递增 session version 的 Answer 经 `WebRtcSdpResponse` 回传，音视频 SRTP 媒体流立即启动。

### 2.2 线程与零阻塞并发模型

| 线程 / 队列 | 所属模块 | 职责与隔离原则 |
|---|---|---|
| **Main Thread (UIKit)** | `UI/`、`App/` | 仅负责手势、UI 布局与 HUD 状态刷新；绝不执行阻塞网络 I/O 或音视频解码 |
| `com.cinemonitor.ws.read` / `.write` | `CMWebSocketClient` | POSIX socket 阻塞读与加锁写，仅活跃于建链期 |
| `com.cinemonitor.protocol.state` | `CMRemoteController` | 串行管理会话状态机、Protobuf 编解码、心跳定时器与写后回读队列 |
| `libjuice` / `com.cinemonitor.webrtc` | `CMWebRTCEngine` | UDP 收包、DTLS-SRTP 解密、SCTP 收发、RTP 解包与乱序重排 |
| FFmpeg Worker Threads (×3) | `CMVideoDecoder` | 绑定 A10X 3 颗 Hurricane 性能核的 HEVC ARM64 NEON 切片/帧并行解码 |
| `com.cinemonitor.metal.render` | `CMMetalRenderer` | 持久 YUV420P / NV12 纹理上传与单 Pass Metal 1.2 渲染（实测单帧上传+推显 **0.60–0.71 ms**） |
| CoreAudio Real-Time Render Thread | `CMAudioEngine` | `AudioUnit RemoteIO` 实时回调，通过 C11 `stdatomic` 无锁 SPSC 环形缓冲读取 PCM，严禁加锁或内存分配 |

---

## 三、iOS 10.3.3 关键架构决策与真机排坑实录

### 3.1 为什么选择纯 Objective-C + C99（弃用 Swift / Rust / Google WebRTC）
- **工具链与内存约束**：开发机无完整 Xcode（仅 CommandLineTools + Apple clang 17 + `~/sdk/iPhoneOS10.3.3.sdk`）且内存仅 8GB。纯 ObjC + C99 支持毫秒级增量编译，最终全量 IPA 仅 **1.3 MB**，无 Swift 5 ABI 运行时体积负担，也无需为 iOS 10 维护过时的 Rust target 或 100MB+ 的旧版 `libwebrtc`（Google WebRTC 早已放弃 iOS 10 支持）。
- **Metal 1.2 运行时编译**：CommandLineTools 缺失离线 `metal`/`metallib` 编译器，因此将 MSL 1.2 源码内嵌于 `CMMetalShaders.h`，在真机首次启动通过 `newLibraryWithSource:` 由 `MTLCompilerService.xpc` 编译（冷启动 ~36ms，热缓存 0.2ms）。

### 3.2 为什么采用「精简 FFmpeg 7.1.1 `3T | SLICE` HEVC ARM64 NEON」方案（正式结案）
- **真机实证三重约束**：
  1. **iOS 10.3.3 硬解调查结案（详见 `调研/05-A10X-iOS10-HEVC硬解深度调查.md`）**：真机 `ioreg` 实测 `AppleD5500` 固件为 `REL_812.0_10_Deva (2016/03/23)` 仅宣告 H.264 能力；800MB `dyld_shared_cache_arm64` 中 `AppleD5500-135.4` 仅编译 `H264VideoDecoder`/`MPEG4VideoDecoder`，全系统**零公开/私有/越狱 HEVC 硬解路径**。
  2. **iPhone 13 Remote Camera 编码实证**：真机 `HelloResponse`（Blackmagic Cam `3.4.100022`）**仅宣告 HEVC**（`H265_MAIN_10 / H265_MAIN / H265_MAIN_422_10`），请求 `VIDEO_CODEC_H264` 直接返回 `START_PREVIEW_STATUS_FAILED`；且不支持 720p 预览（仅 `StartPreviewRequest.frame_rate` 可独立切换 24/30/60fps 而不改变本地录像帧率，详见 `调研/06-REST-SRT与监看档位实证.md`）。
  3. **REST + SRT 路线实证结案（详见 `调研/06-REST-SRT与监看档位实证.md`）**：SRT 推流编码强制跟随 iPhone 本地录像编码，**无法在不降级本地 HEVC/ProRes 录像画质的前提下独立输出 H.264**，且端口 4444 无密码认证、独占直播槽位。故 v0.3.0 坚持 Remote Camera WebRTC 主路线，REST+SRT 保留为 v1.1 可选双模。
- **离线 A10X 解码基准与 `3T | SLICE` 零排队延迟选型**：
  - 使用 `tools/bench_hevc_a10x.c` 在真机 A10X 上对真实 iPhone 13 1080p 码流跑全矩阵基准，实证 **`3T | SLICE`** 达 **`60.4 fps`**（Avg `16.30 ms` / P95 `20.20 ms` / `0` 坏帧），吞吐达 30fps 实时的 2 倍，且相比 `FF_THREAD_FRAME` 彻底消除 `66–100 ms` 帧级排队延迟！
  - 结合 `CMMetalRenderer` 的 2 槽持久 `R8Unorm` YUV420P 纹理池（实测上传+推显 `0.62 ms/帧`），在 5 分钟真机连续压测中跑出 **`29.84 fps`**（中位 `30.0 fps`）、在线解码 `5.42 ms`、RSS 全程锁定 **`110.0→109.9 MB`** 零泄漏。

### 3.3 真机实测攻克的 6 个关键协议与媒体根因
1. **DTLS MTU 与 `usrsctp` 分片静默丢包**：二次媒体 `WebRtcSdpResponse`（~1,220B）超过 DTLS 1200 MTU 单包有效载荷上限（~1130B）导致 `mbedtls_ssl_write` 静默丢包。设置 `SCTP_MAXSEG = 1000` + `SCTP_NODELAY = 1` 与 `mbedtls_ssl_set_mtu = 1380` 彻底打通。
2. **FFmpeg 异步解码缓冲竞态**：改用标准 `av_new_packet` + `memcpy` + `av_packet_unref`（自带 `AVBufferRef` 与 64B 尾部清零）消除花屏。
3. **帧边界丢包与背压破坏参考链（彻底根除 6–8 秒周期卡顿与右侧灰块）**：在 `CMRTPDepacketizer.c` 升级 **32 槽 / 20ms RTP 乱序重排环形缓冲**（5 分钟压测中 100% 无感恢复 441 个乱序包并平稳跨越 3 次 16-bit seq 回绕），修复帧边界 `delta > 1` 未置 `waiting_for_irap` 及背压丢 P 帧未调用 `cm_h265_depack_force_wait_irap()` 的根因，并建立统一全链路分桶统计 `CMMediaPipelineStats`（`udp`/`srtp`/`vRtp`/`gaps`/`reord`/`auOk`/`decOut`/`corrupt`/`pli`）。
4. **单控制器优雅退场（防 `-101` 锁死）**：`AppDelegate` 拦截 `SIGTERM`（500ms 退出窗口）配合 `CMRemoteController` 的 `DisconnectEvent` `150ms + 100ms` 分段 flush，实测连续 3× 断连重连 100% 2 秒内秒连、零 `-101`。
5. **摄影场景可靠性与诊断闭环**：参数写失败自动 `ReadPropertyRequest` 回滚并弹出中文原因；录制严格以相机回读为准（5s 防死锁看门狗 + 0.35s 防误触长按）；暴露 `cameraLutEnabled/cameraLutName` 防止双重 LUT 叠加；内置 500 条有界自动脱敏诊断中心（`CMDiagnosticLogger` + `CMDiagnosticsViewController`）支持一键复制与导出。
6. **iOS 10.3.3 API 门禁**：严格规避 `safeAreaInsets`、SF Symbols、`UIColor(named:)`、`simd_float*`（改用 `vector_float*`）、`copy*` ARC 属性前缀冲突，以及 `CAMetalLayer` 在 `drawableSize == 0` 时调用 `nextDrawable` 导致的 `AGXMetalA10` `SIGABRT`。

---

## 四、跨平台与高版本 iOS 演进建议

1. **iOS 11+ / macOS 扩展**：在 `CMVideoDecoder` 中按 `@available(iOS 11.0, *)` 条件启用 `CMVideoFormatDescriptionCreateFromHEVCParameterSets` + `VTDecompressionSession` HEVC 硬解，可直接跳过 FFmpeg 软解并将功耗再降 60%，同时 `CMMetalRenderer` 原生兼容 NV12 零拷贝无需改动上层。
2. **协议双模扩展（REST API + SRT）**：`Protocol/` 与 `Media/` 通过 `CMProtocolBridge.h` 与 `CMCameraState` 解耦，未来可无缝增加 `CMRESTController`（HTTPS `:4444`）+ `CMSRTReceiver`（`libsrt` + 200 行 MPEG-TS Demuxer）双模后端，支持在开启 REST API 且录制设为 H.264 时走 iOS 10 纯硬件解码路线。
3. **无密码硬编码安全规范**：连接 PIN 仅允许在运行时通过 UI 输入、iOS Keychain（`com.cinemonitor.remote-pin`）或临时调试环境变量传入，严禁写入源码、`Info.plist` 或 Git 提交。
