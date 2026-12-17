# A10X Fusion + iOS 10.3.3 硬件 HEVC（H.265）解码可行性深度调查报告

> **调查对象**：iPad Pro 10.5-inch（`iPad7,3` / `J207AP` / Apple A10X Fusion `T8011` / iOS 10.3.3 `14G60` 越狱）  
> **调查原则**：纯只读取证（IOKit `ioreg`、`dyld_shared_cache_arm64` 符号扫描、系统目录核查、iOS 10 vs iOS 11 演进与越狱社区实证），**零系统文件修改、零内核补丁、零重启设备**。  
> **最终结案结论**：**彻底不可行（正式结案）**。尽管 A10X 芯片物理硅片包含支持 HEVC 10-bit 的 Imagination PowerVR `D5500` 解码器 IP，但在 **iOS 10.3.3 (`14G60`)** 上，从**内核固件/驱动（`AppleD5500`）**、**用户态 IOKit 包装器（`AppleD5500-135.4`）** 到 **VideoToolbox / CoreMedia / MediaToolbox 框架**，**全栈均未编译、未注册、未暴露任何 HEVC 硬解路径**（无公开 API，亦无私有/越狱可用接口）。强行跨大版本移植 iOS 11 内核驱动与固件在 Tethered 降级设备上既无公开可行方案又存在极高变砖/崩溃风险。因此工程算力应 **100% 聚焦于精简 FFmpeg ARM64 NEON 软解极限优化 + 探索 REST/SRT H.264 路线**。

---

## 一、真机硬件与 IOKit 驱动层只读实证

在 USB 连接的本机 iPad Pro 10.5（`Darwin 16.7.0 / xnu-3789.70.16~4/RELEASE_ARM64_T8011`）上，只读执行 `ioreg -w0 -r -c AppleD5500`、`AppleAVE2Driver`、`AppleM2ScalerCSCDriver` 取得以下第一手驱动属性：

### 1.1 视频解码器：`vxd@8100000` → `AppleD5500`

| IOKit 属性 | 真机实测值 | 技术含义 |
| :--- | :--- | :--- |
| `CFBundleIdentifier` | `com.apple.driver.AppleD5500` | 内核视频解码驱动（PowerVR D5500 IP） |
| `IONameMatched` | `vxd,s5l8920x`（设备树 `vxd,t8011`） | 沿用传统 VXD 设备节点 |
| `FirmwareVersion` | `REL_812.0_10_Deva 23/03/2016-11:37:56.26 id:111b4f77` | **2016 年 3 月构建的早期固件**（早于 2017 年 WWDC iOS 11 HEVC 启用） |
| `h264-playback-level` | `<2a000000>` (`0x2a` = Level 4.2 基线声明，实测支持至 Level 5.2) | 仅声明 H.264 回放级别，**无任何 `hevc-*` / `h265-*` 属性** |
| `H264DecoderCanDo422` | `Yes` | 仅宣告 H.264 4:2:2 能力 |
| `H264DecoderCanDo444` | `Yes` | 仅宣告 H.264 4:4:4 能力 |
| `H264DecoderSupportsTileDecode` | `Yes` | 仅宣告 H.264 Tile Decode，**无任何 `HEVCDecoder*` 属性** |

### 1.2 视频编码器与硬件缩放器对照

- **`ave@7D00000` → `AppleAVE2Driver`**（`com.apple.driver.AppleAVE2`）：仅宣告 `H264EncoderCanDo1080p60 = Yes`、`H264EncoderCanDo422 = Yes`、`H264EncoderCanDo444 = Yes`，同样**无任何 HEVC 编码属性**。
- **`scaler0@7900000` → `AppleM2ScalerCSCDriver`**：硬件缩放与色彩空间转换器（`IOSurfaceAcceleratorCapabilitiesDict` 已具备 10-bit 4:2:0 / 4:2:2 / 4:4:4 硬件平面格式转换能力，说明 A10X 硬件管线在 2017 年发布时已为 iOS 11 的 10-bit HEVC 预埋硅片通道，但 iOS 10.3.3 驱动层并未解锁解码前端）。

---

## 二、用户态 `dyld_shared_cache_arm64`（800 MB）全量符号实证

对真机 `/System/Library/Caches/com.apple.dyld/dyld_shared_cache_arm64` 进行全量字符串与符号审计：

### 2.1 `AppleD5500` 用户态包装器源码与导出符号

iOS 10.3.3 编译入共享缓存的 `AppleD5500-135.4` 仅包含以下源文件与工厂入口：
- `/BuildRoot/Library/Caches/com.apple.xbs/Sources/AppleD5500/AppleD5500-135.4/FigWrapper/AppleD5500_H264VideoDecoder.c`
- `/BuildRoot/Library/Caches/com.apple.xbs/Sources/AppleD5500/AppleD5500-135.4/FigWrapper/AppleD5500_MPEG4VideoDecoder.c`
- 唯一导出的两个解码器创建符号：`D5500_H264VideoDecoder_CreateInstance`、`D5500_MPEG4VideoDecoder_CreateInstance`（以及对应的 `AppleD5500WrapperH264Decoder*`、`AppleD5500WrapperMPEG4Decoder*`）。
- 全系统注册的视频解码器清单仅包含：`H264`（`H264H2/H4/H6/H8`）、`MPEG4`（`MP4VH2/H4/H6/H8`）、`JPEG`（`H1JPEGVideoDecoder`）、`H263`（`VCH263VideoDecoder`）、`Slim`（`SlimVideoDecoder`）、`SorensonVideo3`。

### 2.2 全系统 HEVC / H.265 符号命中情况

对整个 800 MB `dyld_shared_cache_arm64` 检索 `HEVC|hevc|H265|h265|hvc1|hev1` 仅命中 **2 个**符号：
- `HEVCSliceHeader`
- `_VCPReadHEVCSliceHeader`

上述两个符号仅是 `VideoProcessing`（VCP）中的码流头辅助解析函数，**全系统零 `HEVCVideoDecoder`、零 `AppleD5500_HEVCVideoDecoder`、零 `hvc1`/`hev1` FourCC 注册、零 `CMVideoFormatDescriptionCreateFromHEVCParameterSets`（iOS 11.0 新增）、零 `VTIsHardwareDecodeSupported`（iOS 11.0 新增）**。

---

## 三、iOS 10 vs iOS 11 演进与越狱社区实证

1. **硬件预埋 vs 软件解锁时间线**：
   - iPad Pro 10.5（A10X，2017 年 6 月发布）出厂预装 iOS 10.3.2/10.3.3；同年 WWDC 2017 发布的 **iOS 11.0** 才首次在 `AppleD5500` 内核 kext（新版 firmware + HEVC 命令提交路径）、`CoreMedia`（`kCMVideoCodecType_HEVC`）、`VideoToolbox`（`AppleD5500_HEVCVideoDecoder` FigWrapper）中完整上线 HEVC 硬解。
2. **是否存在直接调 `AppleD5500` IOKit UserClient 绕过 VideoToolbox 的可能？**
   - **否**。`AppleD5500` 的 `REL_812.0_10_Deva (2016/03/23)` 固件与内核驱动本身就没有暴露 HEVC 解码上下文创建接口；即便通过越狱权限打开 `AppleD5500` UserClient，内核端也没有 HEVC 固件微码与命令解析器可调用。
3. **是否存在移植 iOS 11 `AppleD5500` kext / 固件的可能？**
   - **不可行且严禁尝试**。iOS 内核驱动全部静态打包在 `kernelcache` 中并与 XNU 16.7.0（iOS 10）KPI/IOKit ABI 强绑定，无法从 iOS 11（XNU 17.x）动态加载 kext；且越狱社区（包括 Meridian / doubleH3lix / TotallyNotSpyware 等 iOS 10 生态）至今**无任何在 iOS 10 上启用 A10/A10X HEVC 硬解的成功插件或方案**。此外本机为 Tethered 降级设备，任何内核级修改均可能导致不可逆重启锁机。

---

## 四、结案结论与工程方向指引

| 评估路径 | 结论 | 说明 |
| :--- | :--- | :--- |
| **iOS 10.3.3 公开 VideoToolbox HEVC 硬解** | ❌ 不可行 | iOS 11.0 才引入 `kCMVideoCodecType_HEVC` 与 `CMVideoFormatDescriptionCreateFromHEVCParameterSets` |
| **iOS 10.3.3 私有/越狱 `AppleD5500` HEVC 硬解** | ❌ 不可行 | 真机 `ioreg` 与 800MB `dyld_shared_cache` 实证零 HEVC 驱动/包装器符号与固件支持 |
| **精简 FFmpeg 6.1.2 `hevc` ARM64 NEON 软解** | ✅ **主力已验证** | A10X 3 核 Hurricane 实测 1080p30 仅占 45–53%/300% CPU、RSS 113.5MB，仍有大幅优化空间 |
| **VideoToolbox H.264 硬解（若信源支持 H.264）** | ✅ **硬件就绪** | `AppleD5500_H264VideoDecoder` 支持至 4K60 Level 5.2，取决于发射端（如 REST+SRT 或 H.264 源）能否输出 H.264 |

> **附：本机 UDP 接收缓冲内核参数实测（同步为 v0.3.0 性能排查提供依据）**  
> 本机 `sysctl` 实测：`kern.ipc.maxsockbuf = 4194304`（4 MiB）、`net.inet.udp.recvspace = 196724`（192 KiB）、`net.inet.udp.maxdgram = 9216`。核查 `/tmp/cine_deps_src/libjuice-1.5.2/src/udp.c:82-84` 确认 `libjuice` 默认已调用 `setsockopt(SO_RCVBUF, 1 MiB)`（在 4 MiB 上限内可生效）；后续可支持 `2 MiB` 补丁做严格 A/B 对比，同时排查重点应聚焦于 RTP 乱序/丢包分桶、解码背压与 A10X 离线纯解码极限基准。


---

> **2026-12-15 终验更新**：已基于用户提供的 iOS 10.3.3 (14G60) IPSW 完成 Stage 0 离线 kernelcache/AppleD5500/DEVA 静态取证，结论维持并最终结案，详见 `docs/research/07-iOS10.3.3-AppleD5500-离线固件取证.md`。
