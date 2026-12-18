package com.dsh.cinemonitor.ui

import com.dsh.cinemonitor.protocol.DiscoveredCamera
import com.dsh.cinemonitor.protocol.PreviewProfile
import com.dsh.cinemonitor.protocol.ShutterDisplayMode
import com.dsh.cinemonitor.render.RenderConfig
import com.dsh.cinemonitor.settings.AppLanguage

/**
 * UI → App 的意图（唯一入口：[MonitorUi.Listener.onUiAction]，主线程调用）。
 * 界面工程师只发这些动作；App 层（[com.dsh.cinemonitor.app.SessionController]）负责路由到
 * ProtocolEngine / MediaEngine / MonitorRenderer / AppSettings / DiagnosticLogger。
 *
 * 与 iPad 版交互事实对齐（v0.4.4）：
 * - 视口**单击** = 切换纯净模式（UI 本地状态，不发 UiAction）；**长按 0.45s** = [SingleShotAeAf]（单次点测 POI 3）；
 * - 底部工具栏与右侧轨的 REC 按钮均有 0.35s 长按防误触停录（UI 本地判定后发 [StopRecording]）；
 * - 参数写入一律走相机回读，不做乐观更新（App/Protocol 负责回读与失败回调）。
 */
sealed interface UiAction {

    // ---------------- 连接 / 发现 ----------------
    data object RequestRefreshDiscovery : UiAction

    /** 从发现列表选择相机连接；pin 为 null 时 App 尝试从 PinStore 读取（没有则回调 showPinPrompt）。 */
    data class Connect(val camera: DiscoveredCamera, val pin: String?) : UiAction

    /** 手动输入 IP:端口 连接（pin 为 null 时同上）。 */
    data class ConnectManual(val host: String, val port: Int, val deviceName: String?, val pin: String?) : UiAction

    /** 「重新配对」：清除 host 已保存 PIN 并弹出 PIN 输入。 */
    data class ForgetPin(val host: String, val port: Int = 2222, val deviceName: String? = null) : UiAction

    /** 重试连接（使用上次目标）。 */
    data object RequestRetryConnect : UiAction

    data object RequestDisconnect : UiAction

    // ---------------- 会话 / 偏好 ----------------
    data class SelectPreviewProfile(val profile: PreviewProfile) : UiAction
    data class SetAutoConnect(val enabled: Boolean) : UiAction
    data class SetAutoReconnect(val enabled: Boolean) : UiAction
    data class SetLanguage(val language: AppLanguage) : UiAction
    data class SetRecordSafetyLock(val enabled: Boolean) : UiAction
    data class SetRightRailExpanded(val expanded: Boolean) : UiAction
    /** -1f 跟随系统；0..1 应用内亮度（window.attributes.screenBrightness）。 */
    data class SetScreenBrightness(val value: Float) : UiAction

    // ---------------- 录制 ----------------
    /** 顶部/右侧轨 REC 按钮：未录制→开始；录制中→若防误触锁开启由 UI 长按确认后发 [StopRecording]。 */
    data object ToggleRecord : UiAction
    data class StartRecording(val dimScreen: Boolean = true) : UiAction
    data object StopRecording : UiAction
    data object PauseRecording : UiAction

    // ---------------- 曝光 / 色彩 / 对焦 / 格式 ----------------
    data class SetIso(val iso: Int, val isAuto: Boolean) : UiAction
    data class SetShutterDisplayMode(val mode: ShutterDisplayMode) : UiAction
    data class SetShutterSpeedDen(val den: Int, val isAuto: Boolean) : UiAction
    data class SetShutterAngle(val angleDegrees: Float, val isAuto: Boolean) : UiAction
    data class SetWhiteBalance(val kelvin: Int, val isAuto: Boolean) : UiAction
    data class SetTint(val tint: Int, val isAuto: Boolean) : UiAction
    data class SetExposureComp(val stops: Float) : UiAction
    data class SetFocus(val value: Float, val isAuto: Boolean) : UiAction
    data class SetFocusLocked(val locked: Boolean) : UiAction
    data class SetShootingFrameRate(val num: Int, val den: Int) : UiAction
    data class SetStabilization(val level: Int) : UiAction
    data class SetTorch(val enabled: Boolean, val level: Int) : UiAction
    data class SetCameraLut(val name: String?, val display: Boolean, val record: Boolean) : UiAction

    // ---------------- 视口点测（归一化坐标 0..1） ----------------
    data class TapFocus(val x: Float, val y: Float) : UiAction
    data class SingleShotAeAf(val x: Float, val y: Float) : UiAction
    data class LockAeAf(val x: Float, val y: Float) : UiAction
    data object UnlockAeAf : UiAction

    // ---------------- 镜头 / 变焦 ----------------
    data object BeginZoomInteraction : UiAction
    data class UpdateZoomTarget(val globalZoom: Float) : UiAction
    data class EndZoomInteraction(val finalGlobalZoom: Float) : UiAction
    data class JumpToGlobalZoom(val globalZoom: Float) : UiAction
    data class SelectPhysicalLens(val cameraId: String, val lockLens: Boolean) : UiAction
    data object EnableAutoLensSwitching : UiAction
    data class SwitchToFrontCamera(val front: Boolean) : UiAction
    data object ToggleFrontRearCamera : UiAction

    // ---------------- 音频 ----------------
    data class SetAudioMuted(val muted: Boolean) : UiAction
    data class SetMonitorVolume(val volume: Float) : UiAction

    // ---------------- 渲染辅助 / LUT ----------------
    /** 更新完整渲染配置（App 负责 applyConfig、持久化与同步 isRecording/isSignalLost/isFullRangeYuv）。 */
    data class UpdateRenderConfig(val config: RenderConfig) : UiAction

    /** 重置全部监看辅助（关闭峰值/斑马/伪色/示波器/辅助线/变换/LUT）。 */
    data object ResetAssistTools : UiAction

    /** 经 SAF 选择 .cube 后导入：App 读取 URI 落盘到 filesDir/LUTs/<displayName> 并交给渲染器加载。 */
    data class ImportCubeLut(val uri: String, val displayName: String) : UiAction
    data object ClearLut : UiAction

    // ---------------- 诊断中心 ----------------
    data object RefreshDiagnostics : UiAction
    data object CopyDiagnosticsReport : UiAction
    data object ExportDiagnosticsReport : UiAction
    data object ClearDiagnosticsLogs : UiAction
}
