# CineMonitor Android

面向 Android 平板的 Blackmagic Camera「远程摄影机（Remote Camera）」协议**原生监看与远程控制端**，是 [CineMonitor](../README.md) 的 Android 版本，iPad 源码在同仓库 `CineMonitor/`。

[![Release](https://img.shields.io/github/v/release/mobula6/CineMonitor?style=flat-square&color=FF4F00&label=release)](https://github.com/mobula6/CineMonitor/releases)
[![License](https://img.shields.io/badge/License-MIT-34C759?style=flat-square)](../LICENSE)
[![Android](https://img.shields.io/badge/Android-10%2B%20(API%2029%2C%20arm64--v8a)-3DDC84?style=flat-square)](#compat)
[![Protocol](https://img.shields.io/badge/Protocol-Remote%20Camera%20v5.0-6B7280?style=flat-square)](#协议与媒体)

## Android 0.3.13 · 构建 17

[下载调试版 APK 和校验文件](https://github.com/mobula6/CineMonitor/releases/tag/android-v0.3.13) · [更新日志](../CHANGELOG.md)

三指双击进入纯净监看，单击退出。纯净模式下单指长按对焦，三指长按启停录像。新版通过 335 项 JVM 单测。下方截图、测试矩阵和限制记录保留首版验证结果。

![Android 控制轨与模拟录制状态](../docs/assets/android-0.3.13.png)

## 首版界面预览

截图取自 Huawei MatePad 10.4（Android 10 / API 29）真机，未连接相机时的待机彩条与各浮层；含个人环境信息（相机 PIN、设备名、局域网 IP）的测试截图未纳入公开仓库。

| 主界面 · 待机彩条与右侧控制轨 | 快捷设置 | 诊断中心 |
| :---: | :---: | :---: |
| <img src="docs/screenshots/34_rail.png" width="420" alt="主界面" /> | <img src="docs/screenshots/07_settings.png" width="420" alt="快捷设置" /> | <img src="docs/screenshots/24_diag3.png" width="420" alt="诊断中心" /> |
| 16:9 监看视口 + 顶栏参数 + 底部 8 项监看辅助与双声道电平表 | 监听音量、屏幕亮度、防误触锁、自动连接等 | 500 条有界脱敏日志与全链路分桶遥测 |

| 峰值对焦配置 | 辅助线 / 画幅遮罩 | 3D LUT 面板 |
| :---: | :---: | :---: |
| <img src="docs/screenshots/32_mini_peak.png" width="420" alt="峰值对焦配置" /> | <img src="docs/screenshots/31_frame_extras.png" width="420" alt="辅助线" /> | <img src="docs/screenshots/33_mini_lut.png" width="420" alt="LUT 面板" /> |
| 长按底部工具进入迷你配置（颜色 / 灵敏度 / 单色底） | 辅助线、安全框与画幅遮罩 | `.cube` LUT 选择与导入入口 |

| English 界面 | 重连冻结横幅 |
| :---: | :---: |
| <img src="docs/screenshots/08_en_settings.png" width="420" alt="English 界面" /> | <img src="docs/screenshots/int_05_reconnect_frozen.png" width="420" alt="重连冻结" /> |
| 应用内实时切换简体中文 / English | 断线冻结压暗 + 指数退避重连 |

- 实时监看：WebRTC 接收栈（libjuice ICE / mbedtls DTLS-SRTP / usrsctp SCTP / DataChannel）+ MediaCodec 硬解 H.265/H.264 + libopus 立体声 + GLES 3.0 单 Pass 融合渲染
- 远程控制：曝光（ISO / EV / 快门速度与角度 / 白平衡 / 色调）、对焦（AF/MF / 对焦轮 / 点测 AE-AF）、拍摄帧率、录制启停、镜头与无级变焦、预览档位（24P/30P/60P）
- 全部 8 项监看辅助：峰值对焦、斑马纹、IRE 伪色、直方图、亮度波形、画幅辅助线、3D LUT（`.cube`，含双 LUT 防重）、画面变换（镜像/翻转/旋转 180°/1–4x 缩放平移）
- 诊断中心（500 条有界脱敏日志、1Hz 全链路分桶遥测、复制/导出/崩溃记录）、简体中文 ↔ English 实时切换（默认简体中文）、断线冻结压暗 + 指数退避重连、启动自动连接上次相机、录制防误触锁、前台服务保活、PIN 使用 AndroidKeyStore AES-256-GCM 存储
- 目标真机：Huawei MatePad 10.4 `BAH3-W09`（Android 10 / API 29，arm64-v8a，Kirin 810，1200×2000 px @320dpi，横屏 1000×600 dp，锁横屏）

## 兼容性

| 设备与系统 | 状态 | 说明 |
| --- | --- | --- |
| Huawei MatePad 10.4（`BAH3-W09`，Kirin 810）/ Android 10（API 29），`arm64-v8a` | 已实机验证 | 主力测试设备；安装、启动、界面交互、渲染/媒体探针已验证（与 iPhone 相机端到端未验证） |
| 其他 Android 10 及以上（API 29+）`arm64-v8a` 设备 | 未验证 | `minSdk 29`（Android 10）为最低系统，`targetSdk 35`（按 Android 15 行为）、`compileSdk 36`；仅打包 `arm64-v8a`；API 31+/33+ 权限分支未实测 |
| Android 9 及以下（API 28-） | 不支持 | `minSdk 29`，无法安装 |
| 32 位 ARM / x86 / x86_64 设备 | 不支持 | 原生库 `libcmcore.so` 仅构建 `arm64-v8a` |
| iOS / iPadOS | 不适用 | 请见仓库根 [README 兼容性](../README.md#兼容性)：iPad 版仅面向 iPad Pro 10.5 / iOS 10.3.3 |


> **诚实状态声明（2026-12-18，审阅后修订）**：本工程为首版 `v0.1.0`，代码、单测、探针与真机验证均已完成，但证据分轮次：
> - **2026-12-18 最终真机验证（交付 APK 同哈希，无相机）**：局域网仅发现一台非 iPhone 相机，按要求未输入 PIN、未建立流媒体会话；验证了安装/启动、主界面横屏渲染、设置抽屉、中英实时切换、诊断中心打开/关闭、连接页与组播发现、PIN 弹窗、长按峰值配置、控制轨、纯净模式、音频静音、FPS 参数滚轮、竖屏锁定、权限状态、未连接态无常亮、内存与 prefs 写入。
> - **2026-12-17 模块/集成轮次（旧构建，非最终 APK 复测）**：界面轮次曾通过完整 App 连接局域网**非 iPhone 相机 `Xiaomi M2101K9G`**，截图显示实时 HEVC 画面、HUD、直方图/波形/伪色/斑马/辅助线叠加、音频表跳动与跟焦值变化；集成轮次验证了音量键、崩溃捕获、导出分享、前台服务通知、LUT SAF 导入、自动连接、KeyStore、退后台等。
> - **仍未验证**：与 **iPhone 13 Blackmagic Camera** 的端到端连接（WS 认证、真实 SDP/ICE/DTLS/SRTP、录制/变焦/档位切换/重连）、最终 APK 上的真实流、H.264 真实流、长稳压测；以及「导入后重启不重载 LUT」「自动连接默认关」等已登记差异。详见《docs/功能对齐清单.md》§0 与《docs/真机测试报告.md》。任何超出「已验证」范围的能力都不得对外宣称已通过。

---

## 1. 首版验证记录

| 项目 | 状态 |
|---|---|
| 应用包名 / 版本 | `com.dsh.cinemonitor`，`versionName 0.1.0` / `versionCode 1`，minSdk 29 / targetSdk 35 / compileSdk 36，仅 `arm64-v8a` |
| Debug APK | ✅ 从 [Releases](https://github.com/mobula6/CineMonitor/releases) 下载 `CineMonitor-Android-0.1.0-debug.apk`（9,762,790 字节，SHA-256 `4a8db5730dab99419319cc7ee934ddee2edbdc188f0386cd6d52261dccbf43ea`；也可由源码构建产出） |
| Release 构建 | ✅ `./gradlew :app:assembleRelease` 通过（7,750,081 字节，未混淆，沿用 debug 签名；未在真机安装验证） |
| JVM 单测 | ✅ 13 个测试类共 **141 项全部通过**（protocol 76 + media 9 + render 47 + app 9；2026-12-18 文档任务重跑 `:app:testDebugUnitTest` → `BUILD SUCCESSFUL in 9s`） |
| 原生库 `libcmcore.so` | ✅ 1,272,528 字节，静态链接 mbedtls 2.28.9 / libjuice 1.5.2 / libsrtp 2.6.0 / usrsctp 0.9.5.0 / libopus 1.5.2；APK 内 `lib/arm64-v8a/libcmcore.so` 与之一致 |
| 真机安装与启动 | ✅ Huawei MatePad 10.4（序列号已隐去），`Displayed +961ms`，全程 `FATAL EXCEPTION / ANR = 0`（故意触发的 `cm_debug_crash` 除外） |
| 真机已验证（最终轮次 2026-12-18，无相机、未输入 PIN） | 横屏 1000×600dp 主界面渲染、设置抽屉全部控件、中英实时切换、诊断中心打开/渲染/关闭、连接页、组播 mDNS 真实发现局域网相机、发现行/手动 IP 127.0.0.1 的 PIN 弹窗（未输入 PIN）、长按峰值配置与持久化、控制轨、纯净模式、音频静音、FPS 参数滚轮、竖屏锁定、权限状态、未连接态无常亮、内存、prefs 写入与恢复 |
| 真机已验证（模块/集成轮次 2026-12-17，旧构建，非最终 APK 复测） | 界面轮次：连接**非 iPhone 相机 `Xiaomi M2101K9G`** 实时 HEVC 出图 + HUD + 直方图/波形/伪色/斑马/辅助线叠加 + 电平表跳动 + 跟焦值变化、已配对标记、错误横幅、重启语言保持、`pm clear`；集成轮次：音量键、崩溃捕获、复制/导出分享、前台服务通知、强制权限申请、退后台释放 GPU 与热启、LUT SAF 导入、离线注入自动连接、手动 IP+PIN KeyStore、`Runtime.exit` shutdown hook、任务划掉 |
| 模块探针（2026-12-17） | 渲染真机探针 14/14；媒体真机 loopback 全链路自测 PASS；MediaCodec 1080p60 HEVC 探针 60.3 fps（avg 45.70 ms / p95 47.96 ms）；JNI 探针 `isLoaded=true, version=0.4.4-media, selfTest=0` |
| **未验证（关键）** | **与 iPhone 13 Blackmagic Camera 的端到端**：iPhone WS 认证、真实 SDP/ICE/DTLS/SRTP（含 `a=setup:active` 服务端角色）、录制启停与防误触锁、真实变焦/档位热切换与 4.5s 回滚、真实断线重连、H.264 真实流、最终 APK 上的真实流、解码耗时/帧率分桶、长稳压测 |

---

## 2. 架构

五层单向依赖 + 手工装配（`AppGraph`），各模块只通过自己的 `*Module` 工厂暴露实现：

```
MonitorActivity (唯一 Activity，横屏沉浸式，sensorLandscape)
   └─ MonitorUiImpl (ui/) ── Canvas/View 自绘 HUD、手势、浮层
        │  UiAction（主线程）
        ▼
SessionController (app/) ── 会话编排、状态机胶水、1Hz 遥测、诊断/导出、前台服务
   ├─ protocol/  RemoteControllerEngine (Kotlin)：NSD+mDNS 回退发现、RFC 6455 WS、SHA-256 双盐认证、
   │             Protobuf v5.0、28 属性同步、心跳/看门狗、写后回读、预览切换、ZoomController、
   │             2/4/8/15s 退避重连、优雅断连
   ├─ media/     WebRtcMediaEngine (Kotlin) ──JNI──▶ libcmcore.so (C)：cm_sdp / cm_webrtc_engine /
   │             cm_audio / cm_jni；MediaCodecVideoDecoder（OMX.hisi.video.decoder.hevc/avc 优先，
   │             异步模式，YUV_420_888 → NV12/NV21/YUV420P）；AudioTrackFallback
   ├─ render/    GlesMonitorRenderer (EGL + GLES 3.0 独立渲染线程 cm-render)：单 Pass 融合着色器
   │             （YUV→RGB → 3D LUT → luma → 11 段伪色 → 双阈值斑马 → Sobel 峰值 → 遮罩/待机彩条）、
   │             CPU 4×4 降采样直方图(1024 桶)/波形(256×128) 33ms 节流、CubeLut 解析
   ├─ diag/      DiagnosticLoggerImpl（500 条环形缓冲 + 脱敏 + 双语报告）、CrashReporter、SystemTelemetry
   └─ settings/  SharedPrefsAppSettings（cinemonitor_prefs，31 个 CM_* 键）、KeyStorePinStore
                 （AndroidKeyStore AES-256-GCM，cinemonitor_pin_vault）
```

数据流：`UI 手势/Action → SessionController → protocol/media/render`；视频帧 `native 解码线程 → onVideoFrame（仅交接最新帧引用）→ 渲染线程上传/绘制`（不经主线程）；协议/媒体回调经主线程合并为不可变 `MonitorUiState` 推给 UI；示波器在渲染线程 CPU 计算后主线程回调 UI 浮窗。

线程：主线程（UI + 会话编排）、`cm-protocol`（协议状态机）、`cm-ws-io`（WS）、native 事件线程（`cm-webrtc`，libjuice 事件循环）、`cm-decode`（MediaCodec 异步回调）、`cm-render`（EGL/GL）。

---

## 3. 目录结构

```
android/                                    Gradle 工程根（可由 Android Studio / Gradle 直接打开）
├── README.md                              本文件
├── docs/
│   ├── 功能对齐清单.md                     逐项对照 iPad v0.4.4：状态 / 实现位置 / 验证状态 / 差异
│   ├── 真机测试报告.md                     MatePad 10.4 真机验证、证据、缺陷与未覆盖项
│   ├── 更新日志-v0.1.0.md                  首版交付说明
│   ├── 移植架构与接口契约.md                冻结契约、线程模型、状态机、验收矩阵（前期设计基线）
│   ├── 接口-协议.md / 接口-媒体.md / 接口-渲染.md / 接口-界面.md / 接口-集成.md
│   ├── 脚手架构建与真机验证记录.md          脚手架阶段记录（历史）
│   ├── 验证-渲染探针/                      渲染真机探针结果与 19 张逐像素验证截图
│   └── screenshots/                        公开版界面截图（仅保留不含个人环境信息的截图）
├── gradlew / gradle/wrapper/               Gradle 8.14.3
├── build.gradle.kts / settings.gradle.kts / gradle.properties
├── scripts/
│   ├── build_deps_android.sh               mbedtls/libjuice/libsrtp/usrsctp/opus arm64 静态库
│   ├── build_native.sh                     ndk-build → app/src/main/jniLibs/arm64-v8a/libcmcore.so
│   ├── build_media_tests.sh                host 单测 + 交叉编译 + 真机 loopback / MediaCodec 探针
│   ├── media_tests/                        SDP/RTP host 测试、设备 loopback 自测、MediaCodec 探针
│   └── gen_strings.py                      iPad Localizable.strings → Android strings.xml（历史）
├── third_party/
│   └── src/                                SHA256SUMS.txt / README（tarball 不纳入版本控制，脚本自动下载）
└── app/
    ├── build.gradle.kts
    └── src/
        ├── main/AndroidManifest.xml        横屏、10 项权限、前台服务、FileProvider
        ├── main/cpp/{media,protocol}/      C 源码（media 参与构建；protocol/CMProtobufCodec.c 仅留作对照）
        ├── main/jniLibs/arm64-v8a/libcmcore.so   构建产物（运行 build_native.sh 生成，不纳入版本控制）
        ├── main/java/com/dsh/cinemonitor/{app,protocol,media,render,ui,diag,settings}/
        ├── main/res/                       activity_monitor.xml、中英 strings（各 178 条）、主题、17 个矢量图标、图标/启动图
        └── test/java/com/dsh/cinemonitor/{app,protocol,media,render}/  13 个测试类
```

代码规模：Kotlin 83 个文件约 23,500 行；C 约 6,090 行；资源 54 个文件。

---

## 4. 构建、测试与安装

### 直接安装

从 [Releases](https://github.com/mobula6/CineMonitor/releases) 下载 Android 安装包 `CineMonitor-Android-0.3.13-debug.apk` 与 `SHA256SUMS.txt`，校验后安装（仅 `arm64-v8a`，Android 10 / API 29 及以上）：

```sh
shasum -a 256 -c SHA256SUMS.txt
adb install -r CineMonitor-Android-0.3.13-debug.apk
```

### 从源码构建

环境：macOS arm64、JDK 17+、Android SDK（platform android-36、build-tools 35.0.0、NDK 27.3.13750724）、Gradle wrapper 8.14.3、adb。构建顺序如下（原生库与第三方静态库不纳入版本控制，需先生成）：

```bash
export JAVA_HOME=/path/to/jdk-17-or-21
export ANDROID_HOME="$HOME/Library/Android/sdk"
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/27.3.13750724"
cd android

# 1) 交叉编译 mbedtls / libjuice / libsrtp / usrsctp / libopus → third_party/android-arm64/
#    源码包缺失时会从上游下载；需要 cmake（可用 CMAKE_BIN 指定）
./scripts/build_deps_android.sh

# 2) 构建原生库 libcmcore.so → app/src/main/jniLibs/arm64-v8a/
./scripts/build_native.sh

# 3) Debug / Release APK → app/build/outputs/apk/{debug,release}/
./gradlew --no-daemon :app:assembleDebug -Dkotlin.compiler.execution.strategy=in-process

# 4) 全部 JVM 单测（141 项，无需原生库）
./gradlew --no-daemon :app:testDebugUnitTest -Dkotlin.compiler.execution.strategy=in-process

# 5) Host SDP/RTP 单测；真机 loopback 自测 / MediaCodec 探针
./scripts/build_media_tests.sh
DEVICE_SERIAL=<serial> ./scripts/build_media_tests.sh --device

# 真机安装并启动
adb -s <serial> install -r app/build/outputs/apk/debug/app-debug.apk
adb -s <serial> shell am start -W -n com.dsh.cinemonitor/.app.MonitorActivity
```

> 源码路径不含中文时无需强制 `in-process`；若遇到 Kotlin 增量编译 daemon 的 `source file or directory not found`，请加上该参数。

依赖保持最小：`androidx.core:core-ktx:1.17.0`、`kotlinx-coroutines-android:1.10.2`、`junit:4.13.2`（仅单测）；不使用 Compose / Material / OkHttp / ExoPlayer / Google libwebrtc。旧版脚手架记录中的联网预热失败属一次性环境问题；缓存预热后可离线构建。

### Debug 钩子（仅 debug APK 生效；`DebugOptions.kt` 解析 Intent extra，release 全部忽略）

| Intent extra | 作用 |
|---|---|
| `--ez cm_rec_diag true` | 开启媒体诊断 + `files/cinemonitor_perf.log`（`[PERF]/[DIAG]/[DIAG_EVT]`） |
| `--es cm_debug_host <ip> --ei cm_debug_port <port> --es cm_debug_pin <pin>` | 直连相机（跳过连接页；不保存 PIN、不写日志） |
| `--ei cm_reorder_slots <n> --ei cm_reorder_ms <ms>` | `NativeWebRtc.nativeSetDebugConfig` 覆盖重排缓冲（默认 64 槽 / 40 ms） |
| `--ez cm_debug_verify_lens_zoom true` / `--ez cm_debug_verify_v042 true` | 连接后自动执行镜头/变焦或档位/快门/帧率验证脚本（未在真实相机运行） |
| `--ez cm_debug_record_diag true` | 自动执行 idle→录制→停止 诊断流程（含 25s 安全停录；未在真实相机运行） |
| `--ez cm_debug_request_permissions true` | 在 API 29 强制触发定位权限申请流程 |
| `--ez cm_debug_fg_service true` | 不经相机直接启动前台服务（验证通知/断开 Action） |
| `--ez cm_debug_crash true` | 主动抛异常验证 CrashReporter |
| `--ez cm_debug_exit true` | 600ms 后 `Runtime.exit(0)` 验证 shutdown hook |

诊断日志位置：`run-as com.dsh.cinemonitor ls files/diagnostics/`（`cinemonitor-report-*.txt`、`crash-*.txt`）；LUT 目录 `files/LUTs/`。

---

## 5. 已实现功能（v0.1.0）

| 模块 | 已实现内容 | 验证状态（摘要） |
|---|---|---|
| 协议 / 发现 | `NsdCameraDiscovery`（`_bmd-cam-control._tcp`，NsdManager + MulticastLock + TXT `name/model_name/slate_name` + 失败/2.5s 回退自实现组播 mDNS `MulticastMdnsProbe`，含压缩指针、QU 位、临时端口）；手动 IP/端口；上次相机记忆；PIN KeyStore AES-256-GCM | 最终轮次组播回退真机发现局域网相机；界面轮次（2026-12-17 旧构建、非 iPhone 相机）真实连接；JVM 单测；iPhone 相机未验证 |
| 协议 / 认证与信令 | RFC 6455 明文 WebSocket（-1..-6 错误码、mask、分片、ping/pong、Close）；SHA-256 双盐；`hello_request/conn_request/sdp_answer/ice_candidate/bye_message`；空 SDP Answer；WS/DC 双向 SDP/ICE 路由 | JVM 单测 76 项（loopback WS、向量逐字节）；界面轮次非 iPhone 相机连接成功间接证明；**iPhone 相机未验证** |
| 协议 / 控制面 | Protobuf v5.0 26 编码器 + 全量解码（与 iPad C 实现 55 ENC + 48 DEC 向量一致）；`RemoteControllerEngine`：28 核心属性、2s 心跳/12s 看门狗、写后回读与 status 2/3/4/5 中文原因、录制 5s 在途保护、预览 Stop→120ms→Start→4.5s 回滚、优雅断连（150ms+100ms）、2/4/8/15s 退避（>30s 健康重置）、-100/-101/-102/-103；`CameraStateReducer`（44 属性、双 LUT 判定、快门换算、镜头派生）；`ZoomController`（28Hz 跨镜头变焦、0.03x 迟滞、0.65s 静默重试、锁镜/前后摄） | 单测 26 + 13 + 15 项通过；界面轮次非 iPhone 相机可见部分属性回读与对焦写；**未与 iPhone 相机联调，录制/变焦/档位切换/重连未验证** |
| 媒体 / WebRTC 栈 | `cm_sdp.c`（Offer 解析/Answer/HEVC sprop/H.264 sprop）、`cm_webrtc_engine.c`（libjuice POLL + mbedtls DTLS 1.2 SRTP 80/32 + EXPORT_KEYS、usrsctp SCTP 5000、DCEP、SRTCP PLI、重放窗口重协商重置、H.265/H.264/Opus 解包、64 槽/40ms 重排、Opus PLC、27 项统计/17 项诊断）、`cm_audio.c`（libopus、16384 帧 SPSC 环、30/65/120ms 水位、AAudio LOW_LATENCY→NONE、Peak/RMS dBFS、静音/音量平滑、AudioTrack 拉流接口）、`cm_jni.c` | 真机-探针 loopback 全链路自测 PASS；界面轮次（2026-12-17 旧构建、非 iPhone 相机）完整 App 实时出图/出电平；JVM 单测 9 项；**iPhone 相机未验证** |
| 媒体 / 解码 | `MediaCodecVideoDecoder`：候选顺序 `OMX.hisi.video.decoder.hevc/avc` → 其他 hisi → `omx.google` / `c2.android` → 默认；异步模式；csd-0/1 注入；`getOutputImage` YUV_420_888 → YUV420P/NV12/NV21（带 crop/stride）；参数集发现；error/flush/重建恢复；解码耗时 avg/p95/max；`WebRtcMediaEngine` 背压（pending≥12 且连续 3 个非关键帧 → 丢弃 + wait IRAP + PLI） | C `AMediaCodec` 探针真机 1080p60 合成 HEVC 60.3 fps（avg 45.70 ms / p95 47.96 ms）；界面轮次（旧构建、非 iPhone 相机）完整 App 实时 HEVC 出图（无解码统计）；**iPhone 相机与最终 APK 未验证，H.264 流未验证；无 FFmpeg 软解兜底** |
| 媒体 / 音频 | Opus 48k 立体声 → AAudio（失败回退 AudioTrack）→ 电平表；静音/监听音量（滑块与系统音量键）；音频输出状态切换 AudioTrackFallback | loopback 真机验证电平（-19.9 dBFS peak / -23.0 rms）；界面轮次非 iPhone 相机电平表跳动；未验证 iPhone Opus 流、AudioTrack 兜底、音频焦点与蓝牙路由 |
| 渲染 | `GlesMonitorRenderer`：EGL 独立线程、YUV420P/NV12/NV21 零拷贝上传（`GL_UNPACK_ROW_LENGTH`，不支持则打包回退）、单 Pass 融合片元着色器（AspectFit/zoom/pan/镜像/翻转/旋转 → Rec.709 limited/full → 3D LUT → luma → 11 段 IRE 伪色 → 双阈值斜纹斑马 → 原始 Y 8-tap Sobel 峰值(4 色/3 灵敏度/单色底) → 画幅遮罩 → 信号丢失 0.65/待机彩条）、`.cube` 2–65 解析与 RGBA16F 3D 纹理（回退 RGBA8）、CPU 4×4 降采样直方图/波形（33ms 节流）、`RenderMath`、`OesVideoInput` 可选路径、EGL 丢失重建 | 真机-探针 14/14 逐像素通过（合成帧）；JVM 单测 47 项；界面轮次（旧构建、非 iPhone 相机）完整 App 实时画面 + 伪色/斑马/辅助线/直方图/波形叠加；**iPhone 相机与最终 APK 未联动验证**，OES 未与 MediaCodec 联合验证 |
| 界面 | 顶栏（28dp 遥测 + 76dp 参数条，5 槽 + 时间码/重连胶囊/编解码徽章）；参数滚轮 4 模式（ISO/WB、离散拍摄帧率、快门角度/速度、镜头芯片+自动切镜+水平变焦标尺）；底栏 8 工具（短按开关 / 长按 0.35s 迷你配置）+ 双声道电平表 + 纯净 + 控制轨 + REC；右轨（纯净/REC/前后摄/变焦标尺+光学快切/AF-MF/对焦轮/精调）；视口手势（单击/双击/0.45s 长按点测/双指捏合/平移）；叠加层（辅助线/Tally/伪色图例/示波器浮窗/缩放 PiP/冻结横幅/点测框）；快捷设置；连接页 + PIN 弹窗；诊断中心；中英实时切换（各 178 条） | 最终轮次（无相机）：主界面、设置、中英实时切换、连接页、长按峰值、控制轨、纯净、静音、FPS 滚轮、竖屏锁定；界面轮次（2026-12-17 旧构建）：长按辅助线/峰值/LUT、5 槽 4 模式（非 iPhone 相机数据）、直方图/波形/伪色/斑马/辅助线叠加、点测框、跟焦、重启语言保持、错误横幅；**长按变换面板、双击/捏合/平移、变焦甩动、示波器拖拽仅代码走查**；详见《功能对齐清单》 |
| 集成 / 生命周期 | `SessionController`：启动扫描、自动连接/调试直连、CONNECTED 持久化 lastCamera + 启动前台服务 + 停止扫描释放 MulticastLock + 仅一次 `startPreview(0,2)`；断线冻结（仅 RECONNECTING 压暗，不清帧）、重连成功再 startPreview；优雅退场（通知断开/onTaskRemoved/RequestDisconnect → clean disconnect）、`onStop`/`onTrimMemory` 释放瞬态 GPU、shutdown hook（仅 `Runtime.exit` 生效）；仅连接态常亮；亮度；音量键 → 监听音量/静音；API 31+/33+ 权限；SAF LUT 转发；崩溃落盘 | 最终轮次：未连接态无常亮、亮度 68%、prefs 写入；集成轮次（2026-12-17）：音量键、崩溃捕获、前台服务通知、强制权限、退后台释放 GPU、LUT SAF 导入、离线注入自动连接、手动 IP+PIN KeyStore、`Runtime.exit` hook、划掉任务、`pm clear`；**连接态常亮/前台服务运行态/真实断连重连/自动连接真实相机未验证** |
| 诊断 | 500 条有界脱敏日志（iPad 正则 + Authorization/Bearer/api_key/token 等追加规则）；双语 iPad 风格报告；1Hz 分桶遥测（网络/SRTP、RTP、解包、解码、渲染、音频、流信息、CPU%/RSS/运行时长/连接）；复制剪贴板、FileProvider 导出分享（失败回退 MediaStore Downloads）、清空；崩溃文件保留 5 份并附在报告末尾；`cm_rec_diag` 写 `[PERF]/[DIAG]` | 最终轮次：打开/摘要/日志/英文标题/关闭（**未点复制/导出/清空**）；集成轮次（2026-12-17）：复制 3403 chars、导出分享 chooser、崩溃附录、perf 日志每秒落盘；界面轮次：清空；MediaStore 兜底仅代码走查 |

---

## 6. 首版已知限制与未验证项

### 6.1 端到端未验证（最关键）

- **iPhone 13 Blackmagic Camera 端到端未验证（最关键）**：最终真机验证轮次（2026-12-18，交付 APK）局域网仅发现一台非 iPhone 的 `Xiaomi M2101K9G`（192.168.x.x:40759，与主机 `probe_bmd.py --discover` 一致），按要求未输入 PIN，未建立流媒体会话。以下未在 iPhone 相机上验证：iPhone WS 握手/认证（含 `-100`）、真实 SDP（多 `m=` 累积、`a=setup:active` 服务端 DTLS 角色）、Cookie/ICE、真实 Opus 流/FEC、DataChannel Hello/28 属性全量同步/心跳、写属性回读、录制启停与防误触锁、真实变焦/POI/相机端 LUT 双防重、预览 24/30/60 档位热切换与 4.5s 回滚、真实断线重连与重协商、H.264 真实流、解码耗时/帧率分桶。
- **非 iPhone 相机已实测（2026-12-17 界面模块轮次，旧构建，非最终轮次）**：完整 App 通过发现列表连接 `Xiaomi M2101K9G`（PIN ******）并显示实时 HEVC 画面与 HUD、直方图/波形浮窗、伪色 + 图例、斑马/辅助线叠加、音频表跳动、跟焦值变化（`docs/screenshots/37_doubletap.png`、`39_hist.png`、`41_false.png`、`43_frame.png`、`84_live_after_close.png`，`接口-界面.md` §8.2）。该证据表明真实直播流、WebRTC 传输、硬解渲染与部分辅助/写链路在非 iPhone 相机上曾跑通；但相机不是 iPhone、轮次为旧构建、最终轮次未复测，**不构成与 Blackmagic Camera（iPhone 13）的端到端验收**（长稳、录制、重连、档位切换未做）。
- `MediaCodecVideoDecoder` 的 Kotlin 异步路径（`getOutputImage` 平面布局、NV12/NV21 判定、flush 恢复、重建）仅在上述旧构建界面轮次对非 iPhone 相机实际出图；最终 APK 与 iPhone 未验证，H.264 真实流未验证，无解码耗时/帧率统计。
- 渲染器的真实帧联动仅在上述旧构建界面轮次（非 iPhone 相机）出现；最终 APK 与 iPhone 未联动验证；长稳压测未测；探针为合成 `DecodedVideoFrame`。
- 其余未验证：录制启停、断线重连、预览档位热切换与回滚、录制防误触锁长按停录、错误 PIN `-100`、连接态前台服务/常亮、AudioTrack 兜底、API 31+/33+ 权限分支、MediaStore 导出兜底、OES 与 MediaCodec 联合、DTLS 服务端角色、双击 1x↔2x / 双指捏合 / 平移 / 变焦甩动 / 示波器拖拽 / 长按变换面板（adb 无法注入或无记录）、5/30 分钟长稳/温升/功耗/玻璃到玻璃延迟、真实片场 LUT、4K 输入、物理旋转、物理断网漫游、Release APK 真机运行。

### 6.2 与 iPad 版的实现差异

- **解码**：iPad v0.4.4 因 iOS 10.3.3 无 HEVC 硬解，采用 FFmpeg 7.1.1 `3T | SLICE` NEON 软解 + VideoToolbox H.264；Android 走 MediaCodec 硬解（`OMX.hisi.video.decoder.hevc/avc` 优先），**未集成独立 FFmpeg 软件兜底**，MediaCodec 失败时仅依赖设备自带 `OMX.google.*` 回退候选。MediaCodec 探针测得 1080p60 平均队列延迟 45.7 ms（2.7 帧缓冲），真实相机流下需复测优化。
- **图形/示波器**：iPad Metal 1.2 + compute shader；Android GLES 3.0 + CPU 4×4 降采样（采样点/分桶一致，33ms 节流 ≤30.3Hz）；渲染探针实测 1080p 输入 → 1392×784 视口 GPU+提交 0.24–0.56 ms/帧、3s 窗口 61.0 fps、60Hz pacing 57.3 fps（115/115 无丢帧）。
- **刷新率**：iPad 120Hz ProMotion；MatePad 60Hz（滚轮/标尺为 60fps 驱动）。
- **可选 OES 零拷贝路径**：已实现但未接入主链路、未与 MediaCodec 联合验证；该路径无示波器、峰值用 luma 近似。
- **点击对焦语义**：iPad `tapFocusAtNormalizedPointX:y:` 发 `SINGLE_SHOT_AE_AF(3)` 且单击仅切纯净；Android 按冻结契约 `tapFocus=SINGLE_SHOT_AF(2)`、`singleShotAeAf=SINGLE_SHOT_AE_AF(3)`，单次轻点同时切纯净并发送 TapFocus，AF 语义需真机确认。
- **自动连接默认值（行为差异）**：iPad `_autoConnectEnabled` 默认 `YES`（`CMMonitorViewController.m:190,205`），首次连接相机后下次启动默认自动连接；Android `SharedPrefsAppSettings.kt:44-46` 默认 `false`，首次安装默认关闭，需用户手动打开「启动自动连接上次相机」。
- **3D LUT**：① 导入后立即加载（`SessionController.kt:997-1002` → `GlesMonitorRenderer.kt:295-318,802-814`），无需重启；② **进程重启后不会重新加载上次 LUT**——`CM_LutEnabled=true` 被持久化恢复，但渲染器 `activeLut=null`（`GlesMonitorRenderer.kt:146-148`），`RenderMath.kt:75` 仅 `lutEnabled && hasActiveLut` 才启用，短按 LUT 只切换开关不加载文件（`MonitorUiImpl.kt:924-938`），重启后按钮显示启用但实际不生效，需长按 LUT 重新选择本地 `.cube`；③ **LUT 来源**：iPad 从 Documents/LUTs、Documents 根与包内资源发现 `.cube`（`CMMonitorViewController.m:1591-1609`），Android 仅扫描应用私有 `files/LUTs/`（`MonitorUiImpl.kt:944-949`）；④ 无内置业务 LUT（与 iPad 一致）。
- **快门显示模式**（角度/速度）仅内存态，未持久化（iPad 写 `NSUserDefaults`）。
- **English 模式残留中文**：除无障碍描述（`viewport_gesture`/`audio_meter`）、诊断日志（“Bonjour 服务搜索失败…”）、连接页 `conn_diag_label` 外，App/UI 层硬编码中文在触发时也显示中文：`SessionController.kt:423`「请输入相机 IP 地址」、`:438`「没有可重试的连接」、`:650`/`:657`「连接失败」回退、`:993`/`:995`/`:1005` LUT 导入错误、`:1024`「复制失败」、`:1055`「导出失败」，`MonitorUiImpl.kt:460`「连接失败」；协议层中文错误/原因为已声明的有意差异。
- **错误 PIN**：Android 在 `-100` 后删除该 host 已存 PIN（避免自动连接循环）；iPad 保留旧 PIN。
- **发现扫描**：Android 连接成功后停止扫描并释放 `MulticastLock`，连接页重新打开时再启动；iPad 持续扫描到退出。
- **音量键**：Android 全屏期间拦截 `VOLUME_UP/DOWN/MUTE` 调节独立监听音量/静音（不改变系统媒体音量，系统媒体音量随后不再随按键变化）；Android 10 无公开的系统媒体音量变化回调，第三方音量变化不会同步到 App。
- **进程退场**：Android 上 `kill -TERM` 被系统直接终止，JVM shutdown hook 不触发（实测无 `[SHUTDOWN]` 行）；`Runtime.exit` 触发 hook 已验证；`am force-stop`/SIGKILL/强杀同样无法向相机发送 `DisconnectEvent`，相机端单控制器可能需在相机端重开 Remote Camera（与 iPad 2.4 同级限制）。
- **调试开关**：iPad 环境变量 `CM_REC_DIAG`/`CM_DEBUG_*` → Android debug-only Intent extras；perf 日志仅在 debug + 诊断开关开启时写。
- **发布形态**：release 沿用 debug 签名、未混淆、未上架；未做权限/通知/崩溃之外的合规与商店准备。

### 6.3 最终真机验证发现的未修复缺陷（5 项，均非阻断）

| 严重度 | 位置 | 现象 |
|---|---|---|
| 中 | `ui/MonitorRootLayout.kt:26-50`、`ui/MonitorUiImpl.kt:657-669` | 系统返回键（`KEYCODE_BACK`）未关闭顶层浮层（连接页/快捷设置等），而是直接退出 Activity 回桌面；触屏关闭/取消正常 |
| 低 | `ui/ConnectionSheetView.kt` `updateDiag` | 切到 English 后重开连接页，右下角“本机 Wi-Fi IP / 协议”仍为中文（`if (ip == currentIp && diagLabel.text.isNotEmpty()) return` 提前返回） |
| 低 | `res/layout/activity_monitor.xml`、`ui/BottomToolbarView.kt`、`protocol/NsdCameraDiscovery.kt` | English 模式下视图无障碍描述 `监看画面`、音频表描述、以及诊断日志“Bonjour 服务搜索失败，已切换组播发现”仍为中文 |
| 低 | `ui/ConnectionSheetView.kt`（host 为空直接 return）、`ui/MonitorUiImpl.kt` 录制按钮 | 未连接时点空 IP 连接、点 REC 无任何 toast/横幅反馈 |
| 低 | `ui/TopBarView.kt` | 顶栏“连接/设置”按钮触控区 64×28 dp，低于 48dp 推荐值；实测坐标仍可稳定命中 |

另：§6.2 所列 App/UI 层硬编码中文文案在 English 模式下触发时显示中文（未修复）。

### 6.4 其余未验证 / 降级项

- 无数值持久化测试：`shutterDisplayMode` 不持久化；`lastCamera` 仅在 App 层 `CONNECTED` 写入（协议层 `createEngine` 未注入 `lastCameraMemory`）；LUT 重启不重载（见 §6.2）。
- 协议层 `diagEnabled = BuildConfig.DEBUG`（release 无协议诊断计数）。
- 音频：未申请 AudioFocus（`MediaModule.createEngine(listener)` 无 Context）；AudioTrack 兜底未在真机触发；蓝牙/耳机路由未测；长时间播放欠载听感未测。
- `preparePeerConnection` 每次生成 RSA 2048 自签证书，真机耗时 0.15–2.9 s（阻塞协议状态线程，与 iPad 一致）；可后续缓存优化。
- 音频/媒体 `rttMs` 恒为 0（与 iPad 一致）。
- 未做 5/30 分钟长稳压测、温升/功耗、玻璃到玻璃延迟、真实 `.cube` 片场 LUT 还原效果、4K 输入性能、物理旋转/物理断网漫游。
- `cm_debug_verify_lens_zoom` / `cm_debug_verify_v042` / `cm_debug_record_diag` 仅完成代码移植与编译，未在真实相机运行（`record_diag` 会真实触发相机录制）。
- API 31+/33+ 权限分支无法在 API 29 设备运行（仅以 `cm_debug_request_permissions` 验证了请求/回调链路）。
- 连接态 `FLAG_KEEP_SCREEN_ON`、前台服务在真实连接期间的保活与标题刷新仅代码走查。

---

## 7. 第三方依赖与许可

| 组件 | 版本 | 许可 | 用途 |
|---|---|---|---|
| Mbed TLS | 2.28.9 LTS | Apache-2.0 | DTLS 1.2 握手、DTLS-SRTP（`MBEDTLS_SSL_DTLS_SRTP` + `EXPORT_KEYS`） |
| libjuice | 1.5.2 | MPL-2.0（未修改源码静态链接） | ICE / STUN |
| libsrtp | 2.6.0 | BSD-3-Clause | SRTP/SRTCP |
| usrsctp | 0.9.5.0 | BSD-3-Clause | SCTP（仅 `AF_CONN`）承载 DataChannel |
| libopus | 1.5.2 | BSD-3-Clause | Opus 48 kHz 立体声解码 |
| AndroidX Core KTX | 1.17.0 | Apache-2.0 | Android 平台扩展 |
| Kotlin Coroutines Android | 1.10.2 | Apache-2.0 | 协程（仅少量调度用途） |

- **未引入 FFmpeg**（Android 使用系统 MediaCodec）；未引入 Google libwebrtc、OkHttp、ExoPlayer、Compose。
- 源码 tarball 不纳入版本控制，`scripts/build_deps_android.sh` 会自动从上游下载；校验值见 `third_party/src/SHA256SUMS.txt`。`third_party/android-arm64/` 与 `app/src/main/jniLibs/` 为编译产物。
- 协议实现为对照 iPad 源码与公开字段的独立 Kotlin/C 重写；无硬编码 PIN（脚本已检索，仅注释中的示例 `123456` 与测试向量）。PIN 仅运行时输入并存入 AndroidKeyStore 加密的 `cinemonitor_pin_vault`，诊断日志/报告不记录 PIN。
- Blackmagic Design、Blackmagic Camera 归 Blackmagic Design Pty. Ltd. 所有；本项目为独立开发的第三方客户端，与 Blackmagic Design 无隶属或背书关系。

---

## 8. 文档索引

| 文档 | 内容 |
|---|---|
| `docs/功能对齐清单.md` | 对照 iPad v0.4.4 的逐项矩阵（状态 / 实现位置 / 验证状态 / 差异） |
| `docs/真机测试报告.md` | 设备、安装启动、逐项验证、截图证据、缺陷、未覆盖项、探针与单测记录 |
| `docs/更新日志-v0.1.0.md` | 首版交付内容与开发过程中修复的问题 |
| `docs/接口-协议.md`、`接口-媒体.md`、`接口-渲染.md`、`接口-界面.md`、`接口-集成.md` | 各模块实现细节、验证记录与差异登记（各模块工程师交付） |
| `docs/移植架构与接口契约.md` | 模块契约、线程模型、状态机、验收矩阵 |
| `docs/验证-渲染探针/` | 渲染探针结果 `probe_result.txt` 与 19 张逐像素验证截图 |
| `docs/screenshots/` | 公开版界面截图（不含相机 PIN / 设备名 / 局域网 IP 的截图） |

---

## 9. 修订记录（独立审阅后，2026-12-18）

- 按审阅意见重标本 README §1/§5/§6 的验证轮次：2026-12-18 最终轮次（无相机、未输入 PIN）与 2026-12-17 模块/集成轮次（旧构建）分开陈述，不再把模块/集成证据合并写作「真机已验证」。
- 统一真实相机口径：补记 2026-12-17 界面模块轮次对非 iPhone 相机 `Xiaomi M2101K9G` 的实时直播/渲染/辅助/跟焦证据及其边界；iPhone 13 Blackmagic Camera 端到端仍未验证。
- 补充：自动连接默认值差异（iPad 默认开 / Android 默认关）、3D LUT 导入即时生效与重启不重载/仅扫描 `files/LUTs/` 的限制、English 模式下 App/UI 层硬编码中文清单。
- 详细逐项修订见 `docs/功能对齐清单.md` §4 与 `docs/真机测试报告.md` §8。
