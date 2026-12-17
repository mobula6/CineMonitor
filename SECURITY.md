# Security Policy

CineMonitor 是 MIT 协议开源的局域网监看客户端。所有控制信令与媒体流只在 iPad 与同一局域网内的 Blackmagic Camera 之间直接传输，不经过任何中继或云服务。

## 配对 PIN 与凭据

- 相机配对 PIN 由用户在连接面板中手动输入，经 `CMRemoteAuth` 计算挑战响应后，使用系统 Keychain 保存（`kSecAttrService = "com.cinemonitor.remote-pin"`，`kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`，不开启 iCloud 同步）。
- 源码、`Info.plist`、脚本与文档中不硬编码任何 PIN、密钥或 Token。自动化测试仅通过进程环境变量 `CM_DEBUG_HOST` / `CM_DEBUG_PIN`（探查脚本使用 `BMD_PIN`）临时传入，不落盘。
- PIN 不会写入 `NSUserDefaults`、日志、诊断导出或截图。

## 诊断日志

`CMDiagnosticLogger` 将运行日志限制在内存中的 500 条环形缓冲，写入文件、界面展示或导出前自动脱敏 PIN、密钥、Token 等敏感字段。`CM_REC_DIAG` / `CM_DEBUG_RECORD_DIAG` 仅开启额外性能计数，不输出凭据。

## 协议与输入处理

- Protobuf v5.0 编解码（`CMProtobufCodec.c`）与 RTP 解包器（`CMRTPDepacketizer.c`）只处理定长与有界字段，CI 对其运行 ASan / UBSan 回归和畸形输入 Fuzz。
- 不做证书固定或 TLS 降级：Remote Camera 协议本身使用明文 WebSocket 与 DTLS-SRTP，仅应在可信的本地网络中使用；不要把相机端口暴露到公网。

## 漏洞披露

如果发现凭据泄漏、内存安全或协议解析问题，请不要在公开 Issue 中粘贴真实 PIN、设备 UDID、抓包内容或未脱敏日志。请通过仓库的 **Security Advisories** 私密提交报告，附上最小复现步骤和受影响的版本号。
