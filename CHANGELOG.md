# Changelog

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
