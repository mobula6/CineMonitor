# Contributing to CineMonitor

欢迎提交问题反馈、真机测试结果或改进 PR。涉及协议状态机、解码管线或 UI 布局的改动，建议先开 Issue 说明范围和目标设备，确认后再动手。

## 工程约束

源码分层与线程模型见 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)。提交前请确认以下几点：

- **保持 iOS 10.3.3 兼容**：不使用 `safeAreaInsets`、`systemImageNamed:`、`UIFontMetrics`、`UINavigationBarAppearance` 等 iOS 11+ API，也不引入 Swift、SwiftUI 或 `WKWebView`。顶部/底部安全区使用 `topLayoutGuide` / `bottomLayoutGuide`。
- **不引入完整 Xcode 工程或重型框架**：构建保持 `scripts/build.sh` 的 clang 直编方式；新增 C/C99 依赖须同步更新 `scripts/build_deps.sh`、`CineMonitor/Media/DEPS.md` 与 `THIRD_PARTY_NOTICES.md`。
- **主线程不做阻塞工作**：网络、解码、音频回调与 Metal 渲染保持在既有队列/线程中；UI 层只处理手势、布局和状态刷新。日志走 `CMDiagnosticLogger`，禁止在高频路径调用 `NSLog`。
- **颜色、间距、字号**从 `CMTheme` 取用，不在视图控制器里散落硬编码数值；文案同时更新 `Resources/zh-Hans.lproj/Localizable.strings` 与 `en.lproj`。
- **不硬编码配对 PIN 或任何凭据**：自动化联调通过 `CM_DEBUG_HOST` / `CM_DEBUG_PIN` 环境变量临时传入，不写入文件、日志或提交记录。

## 提交前验证

```sh
bash -n scripts/build.sh scripts/build_deps.sh scripts/deploy.sh

clang -std=c99 -O2 -g -fsanitize=address,undefined -Wall -Wextra -Werror \
  -I CineMonitor/Protocol CineMonitor/Protocol/CMProtobufCodec.c \
  tools/test_protocol_fuzz.c -o /tmp/test_proto_fuzz && /tmp/test_proto_fuzz

clang -std=c99 -O2 -g -fsanitize=address,undefined -Wall -Wextra -Werror \
  -I CineMonitor/Media CineMonitor/Media/CMRTPDepacketizer.c \
  tools/test_rtp_depacketizer.c -o /tmp/test_rtp_depack && /tmp/test_rtp_depack
```

修改应用层时请再运行 `./scripts/build.sh`（需准备 `IOS10_SDK` 与 `./scripts/build_deps.sh` 产物）。在 PR 描述中注明哪些项目是静态检查或单元测试、哪些是在 iPad Pro 10.5 与 iPhone 13 上实测的结果，以及未覆盖的路径。

提交的日志、截图与诊断导出中不得包含真实 PIN、设备 UDID 或本机用户目录路径。
