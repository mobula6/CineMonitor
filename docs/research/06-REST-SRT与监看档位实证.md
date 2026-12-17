# 06 - Blackmagic Camera 监看性能档位与 REST + SRT 路线实证报告

> **调研与实测时间**：2026-12-13  
> **实测真机**：iPhone 13（Blackmagic Camera `3.4.100022`，iOS `17.7`，局域网 `192.168.0.x:2222`）  
> **安全约束**：全篇不出现任何真实连接密码（均以 `<PIN>` 占位）。

---

## 一、Remote Camera 协议（Protobuf v5.0）监看性能档位实证

### 1.1 协议定义审计（`main_messages.proto` & `camera_control.proto`）

Blackmagic Camera Remote Protocol v5.0 中与预览流相关的消息仅有两处：

1. **`StartPreviewRequest`**（`ControllerMessage` field 7）：
   - `field 1`: `VideoCodec video_codec`（`H264=1 / H265_MAIN=2 / H265_MAIN_10=3 / H265_MAIN_422_10=4`）
   - `field 2`: `optional FrameRate frame_rate`（`{num, den}`，**必填**，缺省会导致手机 App 崩溃）
   - `field 3`: `uint32 audio_num_channels_to_stream`
   - **关键事实**：协议中**不存在 `resolution`（分辨率）字段，也不存在 `bitrate`（码率）字段**。
2. **`PreviewVisibilityProperty`**（`PropertyId = 23`）：
   - 枚举：`FEATURED(1)`、`NEXT_TO_FEATURED(2)`、`MULTIVIEW(3)`、`HIDDEN(4)`。

### 1.2 iPhone 13 真机实测验证（2026-12-13）

在 iPhone 13 本地录像帧率设为 **`60 fps`** 的状态下，依次执行 4 项真机测试（测试结束优雅发送 `DisconnectEvent` 释放连接）：

| 测试步骤 | 发送指令 | 手机响应 | 实测解码画面分辨率 | 实测接收帧率 | iPhone 本地录像帧率 |
|---|---|---|---|---|---|
| **Test 1** | `StartPreviewRequest(H265_MAIN, fps=30, audio=2)` | `START_PREVIEW_STATUS_OKAY` | `1920×1080` | `~23–30 fps` | **保持 `60 fps` 不变** |
| **Test 2** | `WriteProperty(PREVIEW_VISIBILITY = MULTIVIEW)` | `WRITE_PROPERTY_STATUS_OK` | **仍为 `1920×1080`**（未降为 720p） | `~23–30 fps` | **保持 `60 fps` 不变** |
| **Test 3** | 恢复 `FEATURED` → `StopPreviewRequest` | 正常停流 | — | — | **保持 `60 fps` 不变** |
| **Test 4** | `StartPreviewRequest(H265_MAIN, fps=60, audio=2)` | `START_PREVIEW_STATUS_OKAY` | `1920×1080` | **实测 `~60 fps`**（1.5s 收 94 帧） | **保持 `60 fps` 不变** |

### 1.3 监看性能档位诚实结论

- **720p 不可由协议指定**：Remote Camera v5.0 协议**不支持**请求 720p 预览流，也不支持调整预览码率；即使是 `PREVIEW_VISIBILITY_MULTIVIEW` 也不会把 iPhone 13 的输出分辨率降到 720p。**CineMonitor 严禁通过本地缩放伪造 720p 档位。**
- **帧率可由协议真实独立切换**：`StartPreviewRequest.frame_rate` 真实生效，且**完全不改变 iPhone 本地录像帧率**（即使 iPhone 本地录 4K60，监看流仍可锁定 1080p30 或 1080p24 以显著降低 A10X 软解压力与发热）。
- **v0.3.0 协议层对外暴露的真实档位（`CMPreviewProfile`）**：
  - `自动（跟随相机，上限 30fps）`（默认推荐：相机 ≤30fps 时跟随相机，相机 60fps 时自动封顶 30fps 保 A10X 流畅）
  - `1080p 24fps（省电/极稳）`
  - `1080p 30fps（标准监看）`
  - `1080p 60fps（高帧率/高负载，需注意 A10X 软解上限）`

---

## 二、REST API + SRT + H.264 硬件解码路线 9 项核心问题逐项实证

基于 `dantearaujo/bmonitor`（MIT）源码审计、Blackmagic Camera iOS 3.4/3.5 官方机制及 iPhone 13 局域网实测，逐项回答如下：

| # | 核心验证问题 | 实证结论 | 证据链与细节 |
|---|---|---|---|
| **1** | **REST API (`:4444`) 当前是否可用？** | **需用户额外手动开启**（当前默认关闭） | 实测 `https://192.168.0.x:4444/control/api/v1/system/product` 超时不可达；根据 `bmonitor/README.md:85-87`，需在 Blackmagic Camera 设置中**同时**开启 `Remote Camera Control = Remote Camera` 与 `Network Access → HTTP Server`。 |
| **2** | **SRT 能否局域网直连 iPad？** | **可以（技术上成立）** | iPad 本地跑 `libsrt`（UDP Listener，如 `:9000`），通过 REST `PUT /livestreams/customPlatforms/CineMonitor.xml` 写入 `srt://<ipad_ip>:9000`，再 `PUT /livestreams/0/activePlatform` + `PUT /livestreams/0/start` 让 iPhone 作 SRT Caller 局域网直推 MPEG-TS 至 iPad。 |
| **3** | **SRT 能否独立输出 H.264 而不降低用户本地录像画质？** | **❌ 不可以！（核心硬限制）** | 实证来自 `bmonitor/Sources/MonitorCore/TSDemuxer.swift:10` 注释：`H.264 em vez de HEVC: o iPhone transmite no codec da gravação quando ela é H.264`（**仅当 iPhone 本地录像编码设为 H.264 时，SRT 推流才会输出 H.264；若本地录像为 HEVC / Apple ProRes，SRT 仍输出 HEVC**）。且自定义 ATEM XML 仅可配置 `resolution`/`fps`/`bitrate`，无强制指定 H.264 编码字段。 |
| **4** | **SRT 推流期间能否正常录停/调参？** | **可以（但有若干 API 坑点）** | 可通过 HTTPS REST `/transports/0/record`、`/video/iso`、`/video/shutter`、`wss://:4444/control/api/v1/event/websocket` 正常录停与调参；但 iPhone 端存在已知差异（如 `/video/shutter` 角度须传度数、`/system/format` PUT 缺字段报 500、重复 PUT 同名 XML 弹窗 `Platforms Import Failed`）。 |
| **5** | **是否必须退出远程摄影机模式？** | **不需要退出**（两者可并存） | `bmonitor/README.md:86-87` 明确要求保持 `Remote Camera Control = Remote Camera` 并额外打开 `Network Access → HTTP Server`，不会强制退出远程摄影机模式；但会**独占 iPhone 的 Livestream（直播推流）槽位**。 |
| **6** | **发热、功耗与操作负担对比** | **操作负担明显更重，iPhone 发热更高** | ① 用户每次须在 iPhone 额外配置 HTTP Server 且关闭自动锁屏；② 异常闪退会污染 iPhone 的默认直播平台（须正常退出才能还原 `originalPlatform`）；③ iPhone 同时录像 + 8Mbps SRT 直播编码的额外编码负载不低于 WebRTC 预览。 |
| **7** | **端到端延迟对比** | **接近（约 200–300ms）** | `bmonitor` 在 Apple Silicon Mac 实测 SRT 玻璃到玻璃约 **~300 ms**（关闭 TSBPD 后约 150–250ms），与 `cineremote` WebRTC 的 ~200ms 处于同一量级。 |
| **8** | **局域网安全性对比** | **REST 无密码，安全性弱于 Remote Camera** | Port `4444` 仅用自签名 HTTPS，**无任何 PIN / Token 认证**，同 Wi-Fi 下任何设备均可直接控制录像与调参；Remote Camera `:2222` 采用 SHA-256 双盐 `<PIN>` 挑战响应认证。 |
| **9** | **综合立项结论** | **v0.3.0 不切换主路线，列为 v1.1 可选双模** | 由于 **硬限制 #3（SRT 无法在不牺牲本地 HEVC/ProRes 录像画质的前提下独立输出 H.264）**，REST+SRT 并不能作为“既保本地高画质又在 iOS 10 上免 HEVC 软解”的银弹。仅当用户主动接受“本地录像也用 H.264”时，SRT 路线才能发挥 iOS 10 VideoToolbox 100% 硬解 + 零 FFmpeg 的低功耗优势。 |

### 2.1 若 v1.1 立项双模时的独立后端接口预留

因 `CineMonitor` 架构已通过 `CMProtocolBridge.h` + `CMCameraState` 隔离协议层，未来 v1.1 仅需新增：
- `CMRESTCameraController`（复用 `CMCameraState` 与 `CMRemoteControllerDelegate`，底层走 `NSURLSession` + 自签名 Trust + `wss://:4444/control/api/v1/event/websocket`）
- `CMSRTStreamReceiver`（`libsrt` + 200 行 `CMTSDemuxer.c` → 当检测到 `streamType == 0x1B` 时直连 `CMVideoDecoder` 的 VideoToolbox H.264 硬解路径，检测 `0x24` 时回落 FFmpeg HEVC 软解）。
