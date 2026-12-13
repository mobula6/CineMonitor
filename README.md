# CineMonitor v0.3.0

> **面向 iPad Pro 10.5（iOS 10.3.3）的原生 Blackmagic Camera 专业局域网无线监看与远程控制客户端**  
> 纯 Objective-C + C99 + Metal 1.2 零拷贝渲染架构 · 1112×834pt 4:3 零遮挡专业简体中文监视器 UI · 轻量自研 C99 WebRTC + FFmpeg HEVC NEON（`3T | SLICE`）软解

---

## 1. v0.3.0 真机 5 分钟连续压测基线（iPhone 13 → iPad Pro 10.5）

| 指标 | v0.3.0 实测数据（300 秒连续运行） |
| :--- | :--- |
| **视频流规格** | `1920×1080` HEVC Main 8-bit · 30fps · `~6.1 Mbps` |
| **有效帧率** | 平均 **`29.84 fps`**（中位数 `30.0 fps` · P5 `29.0 fps` · P1 `21.0 fps`） |
| **完全冻结时长（`fps == 0`）** | **`0 秒`**（`fps < 15` 仅 `1s / 297s = 0.34%`） |
| **全链路完整性** | `srtpFail = 0` · `gaps = 0` · `reord = 441`（32 槽 100% 无感恢复）· `corrupt = 0` · `PLI = 0.01 次/秒` |
| **解码与渲染耗时** | 在线 HEVC 解码均值 **`5.42 ms`**（P95 `6.53 ms`，A10X 离线极限 `60.4 fps`）；Metal 上传+渲染均值 **`0.62 ms`** |
| **内存与 CPU** | RSS 全程稳定 **`110.0 → 109.9 MB`**（±0.3 MB 零泄漏）；CPU 均值 **`46.9%`**（约占 A10X 三核总算力 15.6%） |
| **稳定性回归** | 3× 连续断连重连 3/3 通过，2 秒内锁定 30fps，零 `-101` 锁死 |

---

## 2. 核心特性

- **原生专业简体中文界面（默认简体中文，App 内实时切换 English）**：
  - 针对 iPad Pro 10.5 横屏（`2224×1668 @2x = 1112×834 pt`）深度定制：16:9 画面对齐 `1112×626 pt`，上下各留 `104 pt` 黑边安全区容纳顶栏摄影参数与底栏监看工具，**16:9 画面 100% 无 UI 遮挡**；展开 `88 pt` 右侧高频控制轨时画面自动微缩至 `1024×576 pt`，依然零遮挡。
  - 全界面采用专业摄影中文术语（录制、快门、白平衡、色调、对焦、峰值、斑马、伪色、直方图、波形、辅助线、纯净、控制轨、画面已冻结 · 正在重新连接），保留 ISO / FPS / LUT / HEVC / H.264 / IRE。
- **日常片场易用性与可靠性**：
  - **快捷设置抽屉（顶栏右上角「设置」）**：独立监听音量滑块（实时调节 `CMAudioEngine` 增益）、iPad 屏幕亮度调节、录制防误触锁（长按 0.35 秒停录）、启动自动连接上次相机、简体中文 / English 实时切换、一键重置监看辅助。
  - **状态持久化与防误判**：自动记住上次连接相机（PIN 仅存 Keychain）与工具/布局偏好；仅在连接监看期间开启防息屏（断开/退后台自动释放 GPU 瞬态资源并恢复）；明确区分「相机变焦」与视口「监看放大 `2.0x`」；相机已开 LUT 时温和提醒避免双重套色；参数写入失败弹出中文 Toast 并自动回滚相机真实状态。
- **独立诊断中心（快捷设置 → 「打开诊断中心」）**：
  - 500 条有界循环脱敏日志器（自动脱敏 PIN/密钥/Token），展示全链路分桶统计（网络/SRTP/乱序/组装/解码/渲染/音频）与系统 CPU/RSS，支持一键复制到剪贴板与 iPad 系统导出分享。
- **GPU 实时监看辅助管线（Metal 1.2 单 Pass + Compute Shader）**：
  - 原生支持 **YUV420P（FFmpeg HEVC NEON 3 平面持久纹理池）** 与 **NV12（VideoToolbox）** 零 CPU 色彩转换送显；单 Pass 融合 `.cube` 3D LUT、IRE 伪色、双阈值动态斑马纹、原始 Y 通道 8-tap Sobel 峰值对焦与遮幅；按需 30Hz 4×4 降采样 Compute Shader 输出实时直方图与磷光亮度波形图；静默播流按帧事件驱动，手势交互态跑满 ProMotion **120Hz**。

---

## 3. 硬件与系统要求

| 维度 | 要求 / 实测基线 |
| :--- | :--- |
| **监看端设备** | iPad Pro 10.5-inch（A10X Fusion, 4:3, `1112×834 pt @2x`, ProMotion 120Hz） |
| **监看端系统** | iOS 10.3.3（ARM64，Deployment Target `10.3`，越狱 + AppSync 或签名安装） |
| **发射端设备** | iPhone（实测 iPhone 13 + Blackmagic Camera `3.4+`），与 iPad 处于同一局域网 Wi-Fi |
| **构建主机** | macOS + Apple Command Line Tools（`clang`）、`cmake`、`ldid`、`libimobiledevice`、`iPhoneOS10.3.sdk` |

---

## 4. 目录结构

```text
源码/
├── CineMonitor/
│   ├── App/           # main.m, AppDelegate, CMSessionCoordinator（全模块联调、分桶遥测与优雅退场）
│   ├── Protocol/      # Bonjour 发现、RFC 6455 WS、SHA-256 认证、Protobuf v5.0、CMRemoteController、CMPreviewProfile
│   ├── Media/         # 轻量 C99 WebRTC 栈、32 槽乱序重排 RTP 解包、FFmpeg HEVC NEON (3T|SLICE)、Opus AudioUnit
│   ├── Render/        # Metal 1.2 运行时着色器（MSL 1.2）、YUV420P/NV12 渲染器、.cube 3D LUT、示波器 Compute
│   └── UI/            # CMLocalization、CMDiagnosticLogger、CMDiagnosticsViewController、顶栏/底栏/侧轨/滚轮/连接页
├── Resources/
│   ├── Info.plist     # 横屏锁定、ProMotion 120Hz、10.5" LaunchImage、zh_CN 默认语言
│   ├── zh-Hans.lproj/ # 简体中文专业摄影本地化资源
│   └── en.lproj/      # 英文专业摄影本地化资源
├── scripts/
│   ├── build_deps.sh  # 串行交叉编译 6 个轻量 C/C99 静态库（arm64-apple-ios10.3，-j2 控内存）
│   ├── build.sh       # 全量编译链接 + .lproj 打包 + ldid 签名产出 build/CineMonitor.ipa（支持 --smoke）
│   └── deploy.sh      # USB 自动部署 IPA 至 iPad Pro 10.5 并拉起（严禁重启设备）
├── third_party/       # 交叉编译产出的 arm64-ios10.3 头文件与 .a 静态库（由 build_deps.sh 生成）
└── tools/
    ├── probe_bmd.py           # 局域网 Blackmagic Camera 协议探针（发现、认证、SDP 与属性矩阵）
    ├── test_protocol_fuzz.c   # Protobuf v5.0 协议安全与 50,000 次 ASan/UBSan Fuzz 回归测试
    ├── test_rtp_depacketizer.c# H.265 RTP 乱序/回绕/丢包单元测试与 10,000 次 ASan/UBSan Fuzz
    └── bench_hevc_a10x.c      # 离线 A10X 纯 HEVC 解码矩阵基准工具（交叉编译至 iPad 运行）
```

---

## 5. 构建、部署与回归测试指南

### 5.1 编译依赖与打包部署

```bash
cd .

# 1. 一键交叉编译全部 6 个三方 C 库（mbedtls/libjuice/libsrtp/usrsctp/libopus/FFmpeg 6.1.2 HEVC NEON）
./scripts/build_deps.sh

# 2. 全量编译打包正式 IPA（自动打包 zh-Hans.lproj / en.lproj）
./scripts/build.sh

# 3. 部署到 USB 连接的 iPad Pro 10.5
./scripts/deploy.sh
```

> **安全约定（严禁硬编码密码）**：任何源码、配置与文档均严禁写入真实配对 PIN。自动化联调仅通过临时环境变量传入（不落盘、不入库）：
> ```bash
> CM_DEBUG_HOST=192.168.x.x CM_DEBUG_PIN=<YOUR_PIN> ./scripts/deploy.sh
> ```

### 5.2 运行协议与 RTP 回归/Fuzz 测试（宿主机 ASan + UBSan）

```bash
# Protobuf v5.0 协议安全 + 50,000 次随机 Fuzz
clang -std=c99 -O2 -g -fsanitize=address,undefined -Wall -Wextra -Werror \
  CineMonitor/Protocol/CMProtobufCodec.c tools/test_protocol_fuzz.c -o /tmp/test_proto_fuzz && /tmp/test_proto_fuzz

# RFC 7798 H.265 RTP 解包器单元测试 + 10,000 次畸形包 Fuzz
clang -std=c99 -O2 -g -fsanitize=address,undefined -Wall -Wextra -Werror \
  CineMonitor/Media/CMRTPDepacketizer.c tools/test_rtp_depacketizer.c -o /tmp/test_rtp_depack && /tmp/test_rtp_depack
```

### 5.3 局域网协议探针与离线 A10X 解码基准

```bash
# 发现并探查局域网 Blackmagic Camera 设备
python3 tools/probe_bmd.py --discover
BMD_PIN=<YOUR_PIN> python3 tools/probe_bmd.py --host 192.168.x.x --port 2222

# 交叉编译离线 A10X HEVC 解码基准工具（在 iPad SSH 传入抓取的 .h265 文件运行）
clang -target arm64-apple-ios10.3 -isysroot ~/sdk/iPhoneOS10.3.sdk -O2 \
  -Ithird_party/ios-arm64/include tools/bench_hevc_a10x.c \
  third_party/ios-arm64/lib/libavcodec.a third_party/ios-arm64/lib/libavutil.a \
  -liconv -lz -lpthread -lm -o /tmp/bench_hevc_a10x
```

---

## 6. 4:3 专业监看手势与操作说明

| 操作 | 触发方式 | 行为 |
| :--- | :--- | :--- |
| **纯净监看模式** | 单击 16:9 画面 / 点底栏「纯净」 | 200ms 淡隐全部工具栏与侧轨，仅留 16:9 画面（录制中保留 2pt 红框） |
| **监看放大（局部 1:1 对焦检查）** | 双击 16:9 画面 / 双指捏合 | 切换 `2.0x`（捏合 `1.0x–4.0x`）局部放大并支持单指拖拽平移，右上角显示「监看放大」徽章与 PiP 导航框 |
| **顶部参数调节** | 单击顶栏 `帧率 / 快门 / 镜头 / ISO / 白平衡` | 顶栏原位展开「预设档位快选 + 120Hz 阻尼刻度滚轮」，支持自动/手动切换 |
| **底部监看辅助工具** | 短按开关 / **长按 0.35s** 迷你配置 | 支持峰值、斑马、伪色、直方图、波形、辅助线、LUT、画面变换 |
| **右侧高频控制轨** | 点底栏「控制轨」 | 展开 `88pt` 侧轨（大号 REC 键 + 相机变焦 `0.5x/1x/2x` + AF/MF 与物理刻度跟焦滚轮 + 精调） |
| **快捷设置与诊断中心** | 点顶栏右上角「设置」 | 调节监听音量、iPad 屏幕亮度、录制防误触锁、自动连接、中英文切换与打开诊断中心 |
| **相机连接与配对** | 点顶栏右上角「连接」或左上角相机名 | Bonjour 列表 + 手动 IP + PIN 认证（失败提供一键重试/重新配对） |
