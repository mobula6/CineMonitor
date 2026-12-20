# Changelog

## iPad v0.5.14 · Android v0.3.13 — 2026-12-20

### 纯净监看与录制

- 在普通监看或调参时，用三根手指同时轻点两次进入纯净模式。每次都要抬起全部手指，两次间隔约 0.3 秒以内。单击退出。
- 在纯净模式下，单指长按对焦，三指长按开始或停止录制。录制时保留红框和计时。拖动、四指触碰或取消手势不会触发三指双击。
- 重新布局顶部参数栏和侧边控制轨。调整快门角度或速度、ISO、白平衡、镜头和变焦时，参数栏在原位展开。改进不同屏幕比例下的取景区域、辅助线和安全框。

### 连接与相机控制

- 连接页显示连接阶段，支持取消、超时提示和重试。改进局域网发现、端口变化后的重连及多台监看设备之间的交接。切换设备时先断开当前监看，稍等后从新设备的发现列表连接。
- 修正部分小米相机的镜头倍率换算、帧率列表截断及属性回读问题。连续调整参数时合并写入，失败时回滚。改进音频电平的平滑和峰值保持，默认静音，屏幕亮度跟随系统。

### 安装与验证

iPad 0.5.14（构建 25）提供 IPA，主要测试平台为 iPad Pro 10.5、iOS 10.3.3。Android 0.3.13（构建 17）提供 Android 10 及以上 arm64-v8a 调试版 APK。下载对应安装包和同页的 SHA256SUMS.txt 即可校验。

Android 335 项 JVM 单测通过。iPad 通过协议、RTP、取景布局、辅助线、动画及电平测试。手势验证使用实机隔离测试包和模拟触点，未验证真人多指与系统手势的冲突，也未用新手势实际启停相机录像。Android 发布包已重新构建以移除本机路径，签名证书与原调试包一致，未重新上机测试。

## Android v0.1.0 — 2026-12-18

- 新增原生 Android 版 CineMonitor（`android/`），面向 Android 平板的 Blackmagic Camera 局域网监看与远程控制客户端，功能对齐 iPad 版 v0.4.4：WebRTC 接收栈（libjuice / mbedtls DTLS-SRTP / usrsctp SCTP / libopus）、MediaCodec HEVC/H.264 硬解、GLES 3.0 单 Pass 渲染与 8 项监看辅助、远程控制、诊断中心、中英实时切换。
- 目标设备 Huawei MatePad 10.4（`BAH3-W09`，Android 10 / API 29，arm64-v8a）；发布 debug APK 到 Releases。
- 验证范围：141 项 JVM 单测通过，真机安装/渲染/交互及媒体/渲染探针已验证；与 iPhone 13 Blackmagic Camera 的端到端连接仍待实测，详见 [android/README.md](android/README.md)。

## v0.4.4 — 2026-12-15

- 升级 FFmpeg 到 7.1.1 LTS（LGPL 2.1+ 精简构建，`-O2`），离线 A10X `3T | SLICE` 解码吞吐从 70.8 fps 提升到 85.8 fps；真机 30P 解码均值降至 4.77 ms，录制期间 60fps 预览达到均值 59.6 fps。
- 完成 iOS 10.3.3 AppleD5500 驱动的离线固件取证，确认该版本没有 HEVC 硬解路径。
- 新增 `tools/lzssdec.py`（Apple `complzss` kernelcache 解压工具）。
- 完整记录：[docs/releases/v0.4.4.md](docs/releases/v0.4.4.md)

## v0.4.3 — 2026-12-15

- 修复开始录制后监看持续卡顿：录制时相机把预览流提高到 60fps，旧的 `pending >= 4` 立即丢帧策略会触发自维持的 4fps 丢帧循环。背压阈值调整为 12，并要求连续 3 个非关键帧超阈值才丢弃；RTP 重排缓冲扩大到 64 槽 / 40ms。
- 真机录制 15 秒复测：平均 58.2 fps，中位数 60 fps，背压丢弃与 PLI 均为 0。
- 新增录制诊断环境变量（`CM_REC_DIAG` / `CM_DEBUG_RECORD_DIAG`）与 `tools/analyze_perf_log.py`。
- 完整记录：[docs/releases/v0.4.3.md](docs/releases/v0.4.3.md)

## v0.4.2 — 2026-12-13

- 修复 `StopPreview → StartPreview` 热切换失败：SDP 协商改为按 Unified Plan 1:1 应答全部 `m=` 节，24P / 30P / 60P 可连续切换。
- 新增快门速度与快门角度双模式，以及 23.976 / 24 / 25 / 29.97 / 30 / 50 / 59.94 / 60 离散拍摄帧率面板。
- 新增 28Hz 双向跨镜头变焦与 120Hz 变焦标尺，统一顶部弹窗、右侧纵向标尺和快捷按钮的状态机。
- 完整记录：[docs/releases/v0.4.2.md](docs/releases/v0.4.2.md)

## v0.4.1 — 2026-12-13

- 重构跨镜头变焦控制：`< 0.97x` 切超广角、`>= 1.00x` 切回主摄，切镜期间只发送 `ACTIVE_CAM`，等待镜头稳定窗口后再提交目标倍率，消除「参数值超出范围」。
- 变焦标尺改用 `UIScrollView` 与预构建 `CAShapeLayer`，拖动期间不再 `drawRect:` 或重建视图；顶部标尺实时显示倍率、镜头和焦距。
- 完整记录：[docs/releases/v0.4.1.md](docs/releases/v0.4.1.md)

## v0.4.0 — 2026-12-13

- 重构镜头、前后摄切换与无级变焦，修复切到 `1x` 时误切前置摄像头的问题。
- 新增预览画质档位、从 `Documents/LUTs/` 导入 `.cube` LUT、14 个尺寸的 AppIcon。
- 完整记录：[docs/releases/v0.4.0.md](docs/releases/v0.4.0.md)

## v0.3.0 — 2026-12-13

- 修复帧边界丢包未置 `waiting_for_irap` 和背压误丢 P 帧导致的周期性卡顿与参考灰块；RTP 重排升级为 32 槽 / 20ms，HEVC 解码改为 `3T | SLICE`。
- 五分钟真机压测：平均 29.84 fps、中位数 30.0 fps、零冻结、零坏帧、RSS 110.0 → 109.9 MB。
- 默认简体中文界面，加入快捷设置、诊断中心和 `.lproj` 双语打包。
- 完整记录见 v0.4.0 之前的 README / git 历史。

## v0.2.0 — 2026-12-13

- 首版完整链路：Bonjour 发现、WebSocket 认证、Protobuf v5.0、WebRTC 媒体接收、HEVC NEON 软解、Metal 1.2 渲染、监看辅助与远程控制 UI 全部接通。
