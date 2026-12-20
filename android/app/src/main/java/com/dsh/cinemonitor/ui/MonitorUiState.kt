package com.dsh.cinemonitor.ui

import com.dsh.cinemonitor.diag.DiagnosticSnapshot
import com.dsh.cinemonitor.media.AudioLevels
import com.dsh.cinemonitor.media.MediaStats
import com.dsh.cinemonitor.protocol.CameraState
import com.dsh.cinemonitor.protocol.ConnectionPhase
import com.dsh.cinemonitor.protocol.ConnectionStep
import com.dsh.cinemonitor.protocol.DiscoveredCamera
import com.dsh.cinemonitor.protocol.PreviewProfile
import com.dsh.cinemonitor.protocol.SessionState
import com.dsh.cinemonitor.protocol.ZoomState
import com.dsh.cinemonitor.render.RenderConfig
import com.dsh.cinemonitor.settings.UiSettingsSnapshot

/**
 * 推给 UI 的完整不可变状态快照（主线程 [MonitorUi.render] 交付）。
 * App 层每次状态变化生成新快照；UI 只读，不反向修改。1Hz 遥测（mediaStats/diagnosticSnapshot）随快照刷新。
 */
data class MonitorUiState(
    val sessionState: SessionState = SessionState.IDLE,
    val sessionDetail: String? = null,
    val cameraState: CameraState = CameraState(),
    val zoomState: ZoomState = ZoomState(),
    val mediaStats: MediaStats = MediaStats.EMPTY,
    val audioLevels: AudioLevels = AudioLevels.SILENCE,
    val renderConfig: RenderConfig = RenderConfig.DEFAULT,
    val settings: UiSettingsSnapshot = UiSettingsSnapshot(),
    val discoveredCameras: List<DiscoveredCamera> = emptyList(),
    val isDiscovering: Boolean = false,
    val localWifiIp: String? = null,
    /** 0 = 未在重连；>0 = 当前为第 N 次重连尝试（对应 iOS 重连倒计时横幅）。 */
    val reconnectAttempt: Int = 0,
    val isSwitchingPreviewProfile: Boolean = false,
    val switchingTargetProfile: PreviewProfile? = null,
    val activePreviewProfile: PreviewProfile = PreviewProfile.AUTO_CAP30,
    val diagnosticSnapshot: DiagnosticSnapshot = DiagnosticSnapshot(),
    val diagnosticLogLines: List<String> = emptyList(),
    val appVersionName: String = "",
    val nativeEngineVersion: String = "unavailable",

    // ---- P1-1 连接阶段 / 步骤 / 取消（契约 §5 P1-1） ----
    val connectionPhase: ConnectionPhase = ConnectionPhase.IDLE,
    val connectionStep: ConnectionStep = ConnectionStep.NONE,
    val connectionTargetHost: String? = null,
    val connectionTargetPort: Int = 2222,
    val connectionTargetDeviceName: String? = null,
    /** 连接开始时的单调时钟（`SystemClock.elapsedRealtime()`）；0=未在连接。用于已用时间与 5s 慢提示。 */
    val connectionStartedAtMs: Long = 0L,

    /**
     * 相机端只读属性 id（协议 status=3 记录，契约 P1-14 / P2-4）：扩展面板与参数编辑器据此置灰并标「相机端只读」。
     */
    val readOnlyProps: Set<Int> = emptySet(),
)
