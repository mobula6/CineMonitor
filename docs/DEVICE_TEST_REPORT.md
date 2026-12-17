# CineMonitor v0.3.0 真机端到端验收测试报告

> **测试日期**：2026-12-13  
> **交付版本**：`CineMonitor 0.3.0 (Build 3)` — `CineMonitor-0.3.0-iOS10.3.3.ipa`（1.3 MB，SHA-256 `7633271a16e36c9ccbb62df04b05e3b1d899841c83c754c03c853b9f1bbcc319`）  
> **回滚基线**：`v0.2.0` Git tag（`cd19388`）与 `CineMonitor-0.2.0-iOS10.3.3.ipa` 均已不可变保留。  
> **安全核验**：全目录（`源码/` + `docs/`）复核零硬编码密码，认证 PIN 仅在运行时由 UI/Keychain 或调试环境变量传入。

---

## 一、真机测试环境

| 角色 | 设备与系统 | 关键配置与状态 |
| :--- | :--- | :--- |
| **监看接收端（iPad）** | iPad Pro 10.5-inch（`iPad7,3` / `J207AP` / A10X Fusion） | iOS 10.3.3 (`14G60`)，4 GB RAM，原生 `1112×834pt @2x` (`2224×1668px`)，ProMotion 120Hz，Meridian 越狱 + AppSync Unified 116.2 |
| **摄影机发射端（iPhone）** | iPhone 13（iOS 17.7） | Blackmagic Camera `3.4.100022`，开启 **Remote Camera（远程摄影机）**，mDNS `_bmd-cam-control._tcp`，端口 `2222` |
| **编译宿主机（Mac）** | MacBook Pro Apple Silicon M1（8 GB RAM） | macOS 15.6.1，无完整 Xcode（Apple clang 17.0.0 + `~/sdk/iPhoneOS10.3.sdk` + `-Wl,-ld_classic` + `ldid 2.1.5_2`） |

---

## 二、真机端到端验收用例矩阵（v0.3.0）

| 用例编号 | 测试项 | 验证方式 | 实测结果 | 证据 / 关键观测 |
| :--- | :--- | :--- | :--- | :--- |
| **TC-01** | **零 Xcode 编译 + `.lproj` 双语打包** | `scripts/build.sh` | **✅ 通过** | 0 错误 0 警告链接为 1.3 MB IPA，`CineMonitor.app` 内含 `zh-Hans.lproj` 与 `en.lproj` |
| **TC-02** | **原生 10.5 寸分辨率与简体中文专业 UI** | 真机截屏视觉核验 | **✅ 通过** | 原生 `1112×834pt @2x`；顶栏/底栏全简体中文摄影术语（帧率/快门/镜头/白平衡/色调/峰值/斑马/伪色/直方图/波形/辅助线/变换/纯净/控制轨/连接/设置），零截断零重叠 |
| **TC-03** | **离线 A10X 纯 HEVC 解码矩阵基准** | `tools/bench_hevc_a10x` 真机 SSH | **✅ 通过** | 真实 1080p 码流 `3T | SLICE` 实测 **60.4 fps**（Avg `16.30ms` / P95 `20.20ms` / 0 帧延迟 / 0 坏帧），已设为默认配置 |
| **TC-04** | **连续 3 次连接 + 优雅断连回归** | 3 轮 `launch → 5s 30fps → SIGTERM` | **✅ 3/3 通过** | 每轮均在 2 秒内锁定 30fps、`CYCLE_EXITED_CLEANLY`，**0 次 `-101` 控制器锁死** |
| **TC-05** | **5 分钟（300 秒）连续真机压测** | `CM_HEVC_THREADS=3` `slice` 连续运行 | **✅ 通过** | 稳态均帧率 **`29.84 fps`**（中位 `30.0`，P5 `29.0`）、**0 秒冻结**、**0 坏帧**、441 个乱序包无感恢复、3 次 16-bit seq 回绕零异常、RSS 稳态 `109.6 MB`（零泄漏）、CPU `46.9%` |
| **TC-06** | **全画面清晰度与色彩还原** | T=15s 与 T=300s 实拍截屏对比 | **✅ 通过** | 彻底消除 v0.1.0/v0.2.0 的右侧参考灰块与马赛克，画面锐利清晰、金属纹理与线缆细节分明 |
| **TC-07** | **Opus 48kHz 立体声与双声道电平表** | 300s 连续收包 + 截屏 | **✅ 通过** | 累计接收 `14,946` 音频包（`49.8 pkt/s`），底栏立体声电平表实时跳动 |
| **TC-08** | **远程摄影机控制（写参 + 回读 + 恢复）** | v0.2.0/v0.3.0 实机控制链路 | **✅ 通过** | 白平衡 `4070K(auto)` → `5600K(manual)` → 主动回读确认 `5600K(manual)` → 恢复 `Auto` 成功 |
| **TC-09** | **纯 C99 协议 & RTP 解包 ASan/UBSan Fuzz** | `test_protocol_fuzz` + `test_rtp_depacketizer` | **✅ 通过** | 50,000 次 Protobuf 畸形 Fuzz + 10,000 次 RTP 畸形包/回绕/乱序 Fuzz 100% 零内存错误通过 |
| **TC-10** | **物理手指触控监看辅助、设置抽屉、诊断中心与真实 REC 录停** | 人工真机点按验收 | **⏳ 待人工验收** | 本机无物理触控注入且遵循安全边界不自动写入测试录像文件；全部控件已编译并完成底层对接，留待人工真机点按验收 |

---

## 三、实机验证截图索引（`docs/实机验证/`）

1. `01-联调连接与实时HUD.jpg`：v0.1.0 首次全链路握手与实时相机参数同步。
2. `02-HEVC1080p实时出图与音频电平.jpg`：v0.1.0 首次 HEVC 1080p 出图（历史基线，含修复前局部灰块对照）。
3. `03-优化后HEVC1080p实拍图.jpg`：v0.2.0 Round 2 压测实拍（历史对照）。
4. **`04-v0.3.0简体中文与根因修复实拍.jpg`**：v0.3.0 简体中文专业界面 + 根因修复后锐利清晰 1080p 实拍画面（`6.1Mbps · 29.8fps`）。
5. **`05-v0.3.0五分钟长稳压测实拍.jpg`**：v0.3.0 连续运行 300 秒末尾实拍画面（`6.0Mbps · 29.8fps`，画质与内存全程零衰减）。


---

## 附：v0.4.3 录制卡顿专项真机验收（2026-12-15）

- **交付版本**：`CineMonitor 0.4.3 (Build 7)` — `CineMonitor-0.4.3-iOS10.3.3.ipa`（SHA-256 `9beadadf16127a780fefff4f97427da80c663da7d94c6fb96704e19d00047925`）
- **回滚基线**：`v0.4.2` tag `42907fc` 与 `CineMonitor-0.4.2-iOS10.3.3.ipa` 原样保留。
- **自动化流程**：`idevicedebug` 以 `CM_DEBUG_RECORD_DIAG=1 CM_REC_DIAG=1` 启动，自动执行 idle 10s → `StartRecording` → 录制 15s（`RECORDING_STATE` 真实回读确认，timecode 至 `00:00:15:14`）→ `StopRecording`（回读 `isRecording=0`）→ 5s 后优雅断开。
- **真机实测**：录制阶段 mean `58.20 fps` / median `60 fps` / min 29（无 <20fps 秒）、码率 mean `8.59 Mbps`（max 10.18）、解码 avg/p95/max `5.05 / 6.21 / 19.33 ms`、`maxPending=8`（阈值 12）、`auDroppedBackpressure=0`、`auDroppedWaitingIrap=0`、`engPli=0`、CPU mean `71.8%`、RSS max `102.3 MB`；停止后恢复 30P mean `31.40 fps`、CPU `46.8%`。
- **修复前同流程对照**：录制阶段 fps mean `7.80` / median `4`、`auDroppedBackpressure=14`、`auDroppedWaitingIrap=730`、`engPli=28`、`maxPending=4`。
- **协议/流事件**：录制全程 `ssrcChg=0 ptChg=0 seqReset=0 sdpReneg=0 decReset=0 resChg=0`，无流重启/重协商；`recState` 回读正确。
- **Host 回归**：`test_protocol_fuzz`（50,000 次 ASan/UBSan Fuzz）PASS；`test_rtp_depacketizer`（10,000 次 ASan/UBSan Fuzz）PASS。
- **结论**：P0 录制时监看卡顿修复通过；正常生产模式默认不输出 `[DIAG]`，仅当 `CM_REC_DIAG=1` 时启用诊断采集。


---

## 附：v0.4.4（FFmpeg 7.1.1）真机在线 A/B 验收（2026-12-15）

- **交付版本**：`CineMonitor 0.4.4 (Build 8)` — `CineMonitor-0.4.4-iOS10.3.3.ipa`（SHA-256 `76355ce6eeb17aa1ee92a9cac535e4b91f3cb7895750ad5dee32fc0c5fd4a1de`）；`v0.4.3` 及历史基线原样保留。
- **验收流程**：`CM_DEBUG_RECORD_DIAG=1 CM_REC_DIAG=1` 自动 idle 10s → `StartRecording`（回读确认）→ 录制 15s（相机预览自动升至 60fps / ~8.7Mbps）→ `StopRecording`（回读 `isRecording=0`）→ 停止 5s → 优雅断开。
- **真机结果**：idle 30P `30.00 fps`、解码 avg/p95/max `4.77/6.64/10.12 ms`、CPU `46.1%`、RSS max `104.5 MB`；录制 60fps `59.60 fps`（中位 60，min 54，无 `<20fps` 秒）、`8.73 Mbps`、解码 `4.15/5.13/17.36 ms`、CPU `69.9%`、RSS `94.8 MB`、`maxPending=8`、`auDroppedBackpressure=0`、`auDroppedWaitingIrap=0`、`engPli=0`；停止后恢复 30P `32.20 fps`。
- **对照 v0.4.3（FFmpeg 6.1.2）**：录制 60fps 解码 avg `5.05 → 4.15 ms`（-17.8%）、p95 `6.21 → 5.13 ms`（-17.4%）、CPU `71.8% → 69.9%`、RSS `102.3 → 94.8 MB`；idle 解码 avg `5.46 → 4.77 ms`。
- **离线基准**：同一 1080p HEVC 140 帧样本上 `3T | SLICE` 吞吐 `70.8 → 85.8 fps`（+21.2%），Avg `13.89 → 11.53 ms`，P95 `19.39 → 16.99 ms`，`corrupt=0`；`-O3 -mcpu=apple-a10` 84.8 fps 无额外收益。
- **截图**：`/tmp/cm_now.png`（iPad 全屏截图已可正常采集，2224×1668；实际画面验证由用户现场确认）。
- **结论**：P1 解码优化上线成功，与 v0.4.3 录制卡顿修复叠加后，录制 1080P60 监看稳定、低解码耗时、零背压丢弃。
