# CineMonitor

> **面向 iPad Pro 10.5（iOS 10.3.3）的原生 Blackmagic Camera 专业局域网无线监看与远程控制客户端**  
> 纯 Objective-C + C99 + Metal 1.2 零拷贝渲染架构 · 1112×834pt 4:3 零遮挡专业监视器 UI · 轻量自研 C99 WebRTC + FFmpeg HEVC NEON 软解

---

## 1. 核心特性

- **原生专业监看质感（零遮挡 4:3 布局）**：
  - 针对 iPad Pro 10.5 横屏（`2224×1668 @2x = 1112×834 pt`）深度定制：16:9 画面满宽对齐为 `1112×626 pt`，上下天然留出各 `104 pt` 黑边安全区容纳顶栏摄影参数与底栏监看工具，**16:9 画面 100% 无 UI 遮挡**。
  - 展开 `88 pt` 右侧高频控制轨（大号实体 REC 键、变焦、物理刻度跟焦滚轮）时，画面自动微缩至 `1024×576 pt`，依然零遮挡。
- **GPU 实时监看辅助管线（Metal 1.2 单 Pass + Compute Shader）**：
  - 支持 **NV12（VideoToolbox 硬解）** 与 **YUV420P（FFmpeg HEVC NEON 软解）** 零 CPU 色彩转换直接送显（A10X 实测单帧上传+渲染 `0.60–0.71 ms`）。
  - 单 Pass 融合：3D LUT（标准 `.cube` 解析加载）、ARRI/SmallHD 风格 IRE 伪色、45° 动态双阈值斑马纹、原始 Y 通道 8-tap Sobel 峰值对焦、遮幅暗角、无信号专业彩条与断连 35% 压暗冻结。
  - 按需 4×4 降采样 Compute Shader（30Hz 限频）：实时 256-bin Luma/RGB 直方图、256×128 磷光亮度波形图。
  - 静默播流按解码帧率事件驱动渲染，手势缩放/滚轮微调自动切换 ProMotion **120Hz**。
- **Blackmagic Remote Camera 完整协议与远程控制**：
  - 自动发现局域网 `_bmd-cam-control._tcp`（Bonjour）与手动 IP:Port 连接，SHA-256 双盐挑战响应认证（PIN 存系统 Keychain）。
  - 轻量 C99 WebRTC 接收栈（`libjuice` + `mbedtls 2.28` + `libsrtp2` + `usrsctp` + `libopus` + 精简 `FFmpeg 6.1.2` HEVC NEON）。
  - Protobuf v5.0 DataChannel 实时同步与控制：录制启停、时间码、FPS、快门/角度、双摄镜头切换、ISO、白平衡/Tint、对焦（AF/MF）、变焦、电量、剩余存储、优雅退场（`DisconnectEvent`）与断线指数退避重连。

---

## 2. 硬件与系统要求

| 维度 | 要求 / 实测基线 |
| :--- | :--- |
| **监看端设备** | iPad Pro 10.5-inch（A10X Fusion, 4:3, `1112×834 pt @2x`, ProMotion 120Hz） |
| **监看端系统** | iOS 10.3.3（ARM64，Deployment Target `10.3`，越狱 + AppSync 或企业/个人签名安装） |
| **发射端设备** | iPhone（实测 iPhone 13 + Blackmagic Camera `3.4+`），与 iPad 处于同一局域网 Wi-Fi |
| **构建主机** | macOS + Apple Command Line Tools（`clang`）、`cmake`、`ldid`、`libimobiledevice`、`iPhoneOS10.3.sdk` |

---

## 3. 目录结构

```text
源码/
├── CineMonitor/
│   ├── App/           # main.m, AppDelegate, CMSessionCoordinator（全模块胶水联调与优雅退场）
│   ├── Protocol/      # Bonjour 发现、RFC 6455 WS、SHA-256 认证、Protobuf v5.0、CMRemoteController
│   ├── Media/         # 轻量 C99 WebRTC 栈、RFC 6184/7798 RTP 解包、FFmpeg HEVC NEON / VT 解码、Opus AudioUnit
│   ├── Render/        # Metal 1.2 运行时着色器（MSL 1.2）、YUV420P/NV12 渲染器、.cube 3D LUT、示波器 Compute
│   └── UI/            # CMTheme、CoreGraphics 矢量图标、顶栏/底栏/右侧轨/参数滚轮/示波器浮窗/连接页
├── Resources/         # Info.plist（横屏锁定、ProMotion 120Hz、10.5" LaunchImage）
├── scripts/
│   ├── build_deps.sh  # 串行交叉编译 6 个轻量 C/C99 静态库（arm64-apple-ios10.3，-j2 控内存）
│   ├── build.sh       # 全量编译链接 + ldid 签名打包 build/CineMonitor.ipa（支持 --smoke）
│   └── deploy.sh      # USB 自动部署 IPA 至 iPad Pro 10.5 并拉起（严禁重启设备）
├── third_party/       # 交叉编译产出的 arm64-ios10.3 头文件与 .a 静态库（不入库，由 build_deps.sh 生成）
└── tools/
    └── probe_bmd.py   # 局域网 Blackmagic Camera 协议探针（发现、认证、SDP 与属性矩阵抓取）
```

---

## 4. 构建、部署与调试指南

### 4.1 前置 SDK

确保 `iPhoneOS10.3.sdk` 位于 `~/sdk/iPhoneOS10.3.sdk`（可通过 `SDK_PATH` 环境变量覆盖）。

### 4.2 一键交叉编译第三方 C 依赖

```bash
cd .
./scripts/build_deps.sh
```

脚本将以 `-j2` 串行交叉编译并校验 `mbedtls 2.28.9`、`libjuice v1.5.2`、`libsrtp v2.6.0`、`usrsctp 0.9.5.0`、`libopus 1.5.2` 及极致精简版 `FFmpeg 6.1.2`（LGPL 2.1+，仅 `hevc` decoder/parser + ARM64 NEON）至 `third_party/ios-arm64/`。

### 4.3 编译打包 IPA

```bash
# 全量构建正式 IPA（产出 build/CineMonitor.ipa）
./scripts/build.sh

# 仅构建 Metal 1.2 烟测骨架
./scripts/build.sh --smoke
```

### 4.4 部署至 USB 连接的 iPad Pro 10.5

```bash
./scripts/deploy.sh
```

> **安全约定（严禁硬编码密码）**：任何源码、配置文件与脚本均严禁写入真实配对 PIN。自动化联调时请通过临时进程环境变量传入（不落盘、不入库）：
> ```bash
> CM_DEBUG_HOST=192.168.x.x CM_DEBUG_PIN=<YOUR_PIN> ./scripts/deploy.sh
> ```
> 正常交互启动时，点击左上角相机名称或 `CAM` 按钮，在连接页通过 Bonjour 列表或手动 IP 输入 PIN（运行时安全存入 iOS Keychain）。

### 4.5 局域网相机协议探针

```bash
# 发现局域网内开启 Remote Camera 的 Blackmagic Camera 设备
python3 tools/probe_bmd.py --discover

# 验证指定设备握手、编码能力与属性矩阵（PIN 通过参数或 BMD_PIN 环境变量传入）
BMD_PIN=<YOUR_PIN> python3 tools/probe_bmd.py --host 192.168.x.x --port 2222
```

---

## 5. 4:3 专业监看手势与操作说明

| 操作 | 触发方式 | 行为 |
| :--- | :--- | :--- |
| **纯净监看模式（Clean Feed）** | 单击 16:9 监看画面 / 点 `CLEAN` 键 | 200ms 淡隐全部工具栏与侧轨，仅留 16:9 画面（录制中保留 2pt 红框） |
| **1:1 局部对焦放大** | 双击 16:9 画面 | 以双击点为锚点切入 `2.0x` 放大，支持单指拖拽平移与右上角 PiP 定位框；再次双击归位 |
| **无级缩放检查** | 双指捏合（Pinch） | `1.0x – 4.0x` 120Hz 丝滑缩放，`< 1.08x` 松手自动吸附回 `1.0x` |
| **顶部参数快速调节** | 单击顶栏 `FPS / SHUTTER / LENS / ISO / WB` | 顶栏原位展开「常用预设档位快选 + 120Hz 阻尼刻度滚轮」，支持 `AUTO/MANUAL` 切换 |
| **底部监看辅助工具** | 短按 `PEAK / ZEBRA / FALSE / HIST / WAVE / FRAME / LUT / XFORM` | 一键开关对应辅助功能；**长按 0.35s** 弹出紧贴按钮上方的迷你配置条（峰值色/斑马 IRE/画幅比例/镜像翻转等） |
| **右侧高频跟焦轨** | 点击底栏 `RAIL` 键 | 展开 `88pt` 右侧轨道（大号 REC 键 + 0.5x/1x/2x 变焦 + AF/MF 与垂直物理刻度跟焦滚轮 + `FINE` 精调） |
| **示波器浮窗定位** | 拖拽直方图 / 波形图浮窗 | 自由移动并松手自动吸附至视口四角 |
| **音频静音** | 点击底栏双声道电平表 | 切换本地监听静音 |

> 注：底部工具栏下沿预留了 `18pt` 非交互安全带，防止在 iOS 10.3.3（无系统边缘手势延迟 API）上误触发系统控制中心。
