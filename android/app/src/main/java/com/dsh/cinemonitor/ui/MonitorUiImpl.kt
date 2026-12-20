package com.dsh.cinemonitor.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import com.dsh.cinemonitor.R
import com.dsh.cinemonitor.app.SessionController
import com.dsh.cinemonitor.media.AudioLevels
import com.dsh.cinemonitor.protocol.CameraDiscovery
import com.dsh.cinemonitor.protocol.CameraState
import com.dsh.cinemonitor.protocol.ConnectionPhase
import com.dsh.cinemonitor.protocol.ConnectionStep
import com.dsh.cinemonitor.protocol.PreviewProfile
import com.dsh.cinemonitor.protocol.SessionState
import com.dsh.cinemonitor.protocol.ShutterDisplayMode
import com.dsh.cinemonitor.protocol.ShootingFrameRateOption
import com.dsh.cinemonitor.protocol.WriteErrorCode
import com.dsh.cinemonitor.protocol.WriteFailureInfo
import com.dsh.cinemonitor.render.FrameGuideAspect
import com.dsh.cinemonitor.render.PeakingColor
import com.dsh.cinemonitor.render.PeakingSensitivity
import com.dsh.cinemonitor.render.RenderConfig
import com.dsh.cinemonitor.render.RenderMath
import com.dsh.cinemonitor.render.ScopeMode
import com.dsh.cinemonitor.render.VideoRotation
import com.dsh.cinemonitor.settings.AppLanguage
import com.dsh.cinemonitor.settings.PinStore
import com.dsh.cinemonitor.settings.SettingsModule
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 真实监看界面实现（替换脚手架 [StubMonitorUi]；由 [UiModule.create] 返回）。
 *
 * 集成层（A4）职责（契约 v2）：
 * - P0-1 单一主浮层协调：唯一真值源 [OverlayCoordinator]（None/ParamEditor/MiniConfig/GuideConfig/CameraExtras/
 *   QuickSettings/ConnectionSheet(pinVisible)/Diagnostics），同一帧先关后开；全屏 scrim 点空白关闭；顶栏设置/连接按钮互关；
 *   返回键 `handleBack()` = `dismissTop()` 或退出纯净模式；
 * - P1-1 连接页加载卡片/步骤/已用时间/5s 慢提示/取消；成功 160ms 收起；非认证失败显示错误横幅；
 * - P1-5/P1-6 参数编辑器覆盖顶栏（[ParamStripMetrics]），开合不调用 relayout、不改变监看视口；
 *   240ms/180ms cubic-bezier(0.22,0.9,0.24,1) 可中断原位展开 + 其余 4 槽压缩淡出 + 时间码隐藏 + 分段恢复；
 * - P1-9 纯净模式全屏 contain：视口三层 240ms 动画到 (0,0,W,H)，HUD 200ms 淡出后 INVISIBLE，scopeOverlay INVISIBLE
 *   （不绘制任何辅助层），渲染器使用 clean 配置副本（UiAction.SetCleanFeed）；退出反向恢复 16:9 视口；
 * - P1-10/P1-11 辅助线短按默认仅三分线/再点全关；长按接入 [GuideConfigPanel]；渲染与覆盖层即时同步并持久化；
 * - P1-12 响应式布局：[ParamStripMetrics.preview] 唯一几何；
 *   右轨展开不左移/缩小视口（右留白不足才回退）；compact 档显示 short_tier_actions（<760dp 收进 QS 相机操作区）；
 * - P1-13/P1-14 UI 回读保护（zoomState.isTargetAuthoritative）、动态范围/预设来自相机、写失败回滚与 Toast；
 * - P2-1 遥测/徽标由 [TopBarView.bind] 消费 `state.mediaStats/cameraState`；P2-2 峰值混合/斑马双阈值/引导面板；
 * - P2-3 音频表 15Hz 拉取 `SessionController.latestAudioLevels`，离开 CONNECTED/PREVIEWING 时 reset；
 * - P1-8 集成层控件（short_tier_actions）统一 [attachTap]/[attachTapAndHold] 按压反馈。
 *
 * 线程模型：全部方法主线程调用。
 */
class MonitorUiImpl(
    private val activity: Activity,
    private val listener: MonitorUi.Listener,
) : MonitorUi {

    private val density = activity.resources.displayMetrics.density
    private val handler = Handler(Looper.getMainLooper())

    // ---------------- 视图引用 ----------------
    private var root: MonitorRootLayout? = null
    private var surfaceView: SurfaceView? = null
    private var gestureView: ViewportGestureView? = null
    private var scopeOverlay: ScopeOverlayView? = null
    private var topBar: TopBarView? = null
    private var wheel: ParameterWheelView? = null
    private var rail: RightControlRailView? = null
    private var bottomBar: BottomToolbarView? = null
    private var shortTierActions: View? = null
    private var btnShortClean: TextView? = null
    private var btnShortFrontRear: TextView? = null
    private var btnShortRecord: TextView? = null
    private var overlayScrim: View? = null
    private var miniConfig: ToolMiniConfigBar? = null
    private var guideConfig: GuideConfigPanel? = null
    private var settingsScroll: android.widget.ScrollView? = null
    private var quickSettings: QuickSettingsPanel? = null
    private var cameraExtras: CameraExtrasPanel? = null
    private var toastBanner: TextView? = null
    private var connectionSheet: ConnectionSheetView? = null
    private var diagnostics: DiagnosticsView? = null

    // ---------------- 状态与缓存 ----------------
    private var state: MonitorUiState = MonitorUiState()
    private var localConfig: RenderConfig = RenderConfig.DEFAULT
    private var attached = false
    private var lastLanguage: AppLanguage? = null
    private var initialAutoSheetDone = false

    // 浮层唯一真值源（P0-1）
    private var coordinator: OverlayCoordinator = OverlayCoordinator { _, _ -> }

    // 纯净模式（P1-9）
    private var cleanFeed = false
    private var cleanHud: CleanRecordingHud? = null
    private var hostStopped = false
    private var workspaceAnimator: ValueAnimator? = null
    private val visiblePicture = RectF()
    private var railAmount = 0f
    private var hudAmount = 1f

    // 参数编辑器动画（P1-5）
    private var editorAnimator: ValueAnimator? = null
    private var slotFadeAnimator: ValueAnimator? = null
    private var currentMetrics: ViewportMetrics? = null
    private var pictureAspect = 16f / 9f
    private var layoutDeferred = false
    private fun fittedAspect(): Float {
        val c = state.cameraState
        val stream = state.mediaStats
        val w = if (stream.videoWidth > 0 && stream.videoHeight > 0) stream.videoWidth else c.videoWidth
        val h = if (stream.videoWidth > 0 && stream.videoHeight > 0) stream.videoHeight else c.videoHeight
        if (w <= 0 || h <= 0) return pictureAspect
        val turn = state.renderConfig.rotation
        return if (turn == VideoRotation.ROTATION_90 || turn == VideoRotation.ROTATION_270)
            h.toFloat() / w else w.toFloat() / h
    }

    // 其余缓存
    private var miniConfigAnchorX = 0
    private var miniConfigWidthPx = 0
    private var lastRailExpanded = false
    private var lastToastHide: Runnable? = null
    private var lastStreamingActive = false
    private var lastExtraBindCam: CameraState? = null
    private var lastExtraBindConnected = false
    private var lastExtraBindReadOnly: Set<Int> = emptySet()

    // 参数缓存（对齐 iPad CMMonitorViewController cached*；P1-13 回读保护由 zoomState.isTargetAuthoritative 控制）
    private var cachedZoom = 1f
    private var cachedISO = 800.0
    private var cachedWB = 5600.0
    private var cachedTint = 0.0
    private var cachedShutterAngle = 180.0
    private var pinchStartScale = 1f
    private var currentLutName: String? = null
    private var lastCameraState: CameraState? = null
    private var lastConnected = false
    private var prevSessionState: SessionState = SessionState.IDLE
    private var pendingHost: String? = null
    private var pendingPort: Int = 2222
    private var pendingDeviceName: String? = null
    private var pinHost: String = ""
    private var pinPort: Int = 2222
    private var pinDevice: String? = null
    private var pinError: String? = null
    private var suppressPinCancelOnce = false
    private var disconnectConfirmShowing = false
    private var lastErrorToast: String? = null
    private var wheelSyncPending = false
    private var lastZoomAuthoritative = false
    private var lastZoomLocked = false
    private var lastRailZoomMin = -1f
    private var lastRailZoomMax = -1f

    // Surface 通知
    private var surface: Surface? = null
    private var surfaceW = 0
    private var surfaceH = 0
    private var lastNotifiedSurface: Surface? = null
    private var lastSurfaceW = -1
    private var lastSurfaceH = -1

    private val pinStore: PinStore? by lazy {
        try {
            SettingsModule.createPinStore(activity.applicationContext)
        } catch (_: Throwable) {
            null
        }
    }

    private val connectingTicker = object : Runnable {
        override fun run() {
            val sheet = connectionSheet
            if (!attached || sheet == null || sheet.visibility != View.VISIBLE || !sheet.isConnecting) {
                return
            }
            val elapsed = if (state.connectionStartedAtMs > 0L) {
                (SystemClock.elapsedRealtime() - state.connectionStartedAtMs).coerceAtLeast(0L)
            } else 0L
            sheet.updateConnectingStep(state.connectionStep, elapsed)
            handler.postDelayed(this, 200L)
        }
    }

    /** 视图侧直接收起 PIN（取消按钮/遮罩）时快速同步协调器并清理 pending/取消连接（P1-1）。 */
    private val pinWatchRunnable = object : Runnable {
        override fun run() {
            if (!attached || !coordinator.isPinVisible) return
            if (connectionSheet?.isPinPromptVisible != true) {
                syncPinDismissedByView()
            } else {
                handler.postDelayed(this, 200L)
            }
        }
    }

    // =====================================================================
    // MonitorUi 生命周期
    // =====================================================================

    override fun attach() {
        if (attached) return
        L10n.bind(activity)
        activity.setContentView(R.layout.activity_monitor)
        val r = activity.findViewById<MonitorRootLayout>(R.id.monitor_root)
        root = r
        surfaceView = r.findViewById(R.id.video_surface)
        gestureView = r.findViewById(R.id.viewport_gesture)
        scopeOverlay = r.findViewById(R.id.scope_overlay)
        topBar = r.findViewById(R.id.top_bar)
        wheel = r.findViewById(R.id.parameter_wheel)
        rail = r.findViewById(R.id.right_rail)
        bottomBar = r.findViewById(R.id.bottom_toolbar)
        topBar?.let { bar ->
            r.addView(bar.telemetryBand,r.indexOfChild(bar)+1)
            bottomBar?.let { dock ->
                r.addView(dock.audioMeter,r.indexOfChild(dock))
                r.addView(dock.toolPanel,r.indexOfChild(dock)+1)
                attachTap(bar.toolsButton) {
                    if (coordinator.current != OverlayState.None) coordinator.dismissTop()
                    dock.openPalette(bar.toolsButton.width,bar.toolsButton.height)
                }
            }
        }
        wheel?.let {
            r.removeView(it)
            r.addView(it,r.indexOfChild(bottomBar)+1)
        }
        shortTierActions = r.findViewById(R.id.short_tier_actions)
        btnShortClean = r.findViewById(R.id.btn_short_clean)
        btnShortFrontRear = r.findViewById(R.id.btn_short_front_rear)
        btnShortRecord = r.findViewById(R.id.btn_short_record)
        overlayScrim = r.findViewById(R.id.overlay_scrim)
        miniConfig = r.findViewById(R.id.tool_mini_config)
        guideConfig = r.findViewById(R.id.guide_config_panel)
        settingsScroll = r.findViewById<android.widget.ScrollView>(R.id.quick_settings_scroll).apply {
            background = CmTheme.finish(CmTheme.Finish.PANEL, dp(12f).toFloat(),dp(1f))
            clipToOutline = true
        }
        quickSettings = r.findViewById(R.id.quick_settings_panel)
        cameraExtras = r.findViewById(R.id.camera_extras_panel)
        toastBanner = r.findViewById(R.id.toast_banner)
        cleanHud = r.findViewById<CleanRecordingHud>(R.id.clean_recording_hud).apply {
            onCommand = { stop ->
                if (attached && !hostStopped && cleanFeed && !coordinator.isAnyOpen &&
                    state.cameraState.isRecording == stop &&
                    (state.sessionState == SessionState.PREVIEWING || state.sessionState == SessionState.CONNECTED)) {
                    listener.onUiAction(if (stop) UiAction.StopRecording else UiAction.StartRecording(dimScreen = true))
                }
            }
        }
        connectionSheet = r.findViewById(R.id.connection_sheet)
        diagnostics = r.findViewById(R.id.diagnostics_view)

        coordinator = OverlayCoordinator { prev, next -> onOverlayTransition(prev, next) }

        setupSurface()
        setupShortTierActions()
        setupListeners()

        // 音频表 15Hz 拉取引擎最新电平（P2-3；不再每包 render 推送）
        bottomBar?.levelsProvider = { latestAudioLevels() }

        r.backHandler = { handleBack() }
        r.canEnterClean = {
            attached && !hostStopped && !cleanFeed && when (coordinator.currentKind) {
                OverlayKind.NONE, OverlayKind.PARAM_EDITOR, OverlayKind.MINI_CONFIG -> true
                else -> false
            }
        }
        r.enterClean = { if (!cleanFeed) toggleCleanFeed() }
        r.addOnLayoutChangeListener { _, l, t, rr, bb, ol, ot, or, ob ->
            if (rr - l != or - ol || bb - t != ob - ot) relayout()
        }
        r.post { relayout() }
        attached = true
    }

    private fun latestAudioLevels(): AudioLevels = try {
        SessionController.get(activity.application).latestAudioLevels()
    } catch (_: Throwable) {
        AudioLevels.SILENCE
    }

    private fun stopConnectingTicker() {
        handler.removeCallbacks(connectingTicker)
    }

    private fun syncPinDismissedByView() {
        if (!coordinator.isPinVisible) return
        suppressPinCancelOnce = true
        coordinator.open(OverlayState.ConnectionSheet(pinVisible = false))
        suppressPinCancelOnce = false
        listener.onUiAction(UiAction.CancelConnect)
    }

    private fun schedulePinWatch() {
        handler.removeCallbacks(pinWatchRunnable)
        handler.postDelayed(pinWatchRunnable, 200L)
    }

    /** Activity onStart：重发 Surface 以恢复渲染输出（EXTRA-1：onHostStop 释放瞬态 GPU 后主动重 attach）。 */
    override fun onHostStart() {
        hostStopped = false
        if (cleanFeed) updateCleanHud()
        val s = surface
        if (s != null && !s.isValid) {
            surface = null
            return
        }
        if (s != null) {
            val w = surfaceW.takeIf { it > 0 } ?: (surfaceView?.width ?: 0)
            val h = surfaceH.takeIf { it > 0 } ?: (surfaceView?.height ?: 0)
            if (w > 0 && h > 0) {
                surfaceW = w
                surfaceH = h
                lastNotifiedSurface = s
                lastSurfaceW = w
                lastSurfaceH = h
                listener.onVideoSurfaceChanged(s, w, h)
            }
        }
    }

    /** Activity onStop：结束进行中的连续变焦/对焦交互（P1-13）。 */
    override fun onHostStop() {
        hostStopped = true
        root?.cancelCleanShortcut()
        gestureView?.cancelCleanFocus()
        cleanHud?.reset()
        try {
            rail?.finishInteractions()
        } catch (_: Throwable) {
        }
        if (rail?.isZoomInteracting == true || wheel?.isZoomInteracting == true) {
            listener.onUiAction(UiAction.EndZoomInteraction(cachedZoom))
        }
    }

    private fun setupSurface() {
        val sv = surfaceView ?: return
        sv.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                surface = holder.surface
                surfaceW = sv.width
                surfaceH = sv.height
                notifySurface(force = true)
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                surface = holder.surface
                surfaceW = width
                surfaceH = height
                notifySurface(force = false)
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surface = null
                surfaceW = 0
                surfaceH = 0
                lastNotifiedSurface = null
                lastSurfaceW = -1
                lastSurfaceH = -1
                listener.onVideoSurfaceChanged(null, 0, 0)
            }
        })
    }

    private fun notifySurface(force: Boolean = false) {
        val s = surface ?: return
        if (!s.isValid) return
        if (!force && s === lastNotifiedSurface && surfaceW == lastSurfaceW && surfaceH == lastSurfaceH) return
        lastNotifiedSurface = s
        lastSurfaceW = surfaceW
        lastSurfaceH = surfaceH
        listener.onVideoSurfaceChanged(s, surfaceW, surfaceH)
    }

    private fun setupShortTierActions() {
        // P1-8：集成层按钮统一按压反馈 + 长按 0.35s 停录（与底栏 REC 同一语义）
        btnShortClean?.let { tv ->
            styleTile(tv, CmTheme.SURFACE, CmTheme.HAIRLINE, CmTheme.TEXT_PRIMARY, 3f, 0.75f)
            attachTap(tv) { toggleCleanFeed() }
        }
        btnShortFrontRear?.let { tv ->
            styleTile(tv, CmTheme.SURFACE, CmTheme.HAIRLINE, CmTheme.SELECTED_INK, 3f, 0.75f)
            attachTap(tv) { listener.onUiAction(UiAction.ToggleFrontRearCamera) }
        }
        btnShortRecord?.let { tv ->
            styleTile(tv, CmTheme.SURFACE, CmTheme.HAIRLINE, CmTheme.RECORD_RED, 3f, 0.75f)
            attachTapAndHold(tv, holdMs = 350L, onTap = { handleRecordTap() }, onHold = { handleRecordHold() })
        }
    }

    // =====================================================================
    // 监听器接线
    // =====================================================================

    private fun setupListeners() {
        topBar?.listener = object : TopBarView.Listener {
            override fun onTopParamSlotClick(slot: TopParamSlot) = onParamSlotClick(slot)
            override fun onTopConnectClick() {
                if (coordinator.current is OverlayState.ConnectionSheet) {
                    coordinator.dismiss(OverlayKind.CONNECTION_SHEET)
                } else {
                    pinError = null
                    coordinator.open(OverlayState.ConnectionSheet(pinVisible = false))
                }
            }

            override fun onTopSettingsClick() {
                // 设置/连接按钮互相关闭（契约 P0-1）：open 会先关闭其他浮层
                if (coordinator.current == OverlayState.QuickSettings) {
                    coordinator.dismiss(OverlayKind.QUICK_SETTINGS)
                } else {
                    coordinator.open(OverlayState.QuickSettings)
                }
            }
        }

        wheel?.listener = object : ParameterWheelView.Listener {
            override fun onWheelValue(slot: TopParamSlot, value: Double, label: String, isAuto: Boolean) =
                handleWheelValue(slot, value, isAuto)

            override fun onWheelCommit(slot: TopParamSlot, value: Double, isAuto: Boolean) =
                handleWheelCommit(slot, value, isAuto)

            override fun onWheelAuto(slot: TopParamSlot, isAuto: Boolean) = handleWheelAuto(slot, isAuto)

            override fun onWheelDismiss() {
                coordinator.dismiss(OverlayKind.PARAM_EDITOR)
            }

            override fun onWheelSelectLens(cameraId: String, lockLens: Boolean) {
                listener.onUiAction(UiAction.SelectPhysicalLens(cameraId, lockLens))
            }

            override fun onWheelEnableAutoLens() {
                listener.onUiAction(UiAction.EnableAutoLensSwitching)
            }

            override fun onWheelBeginZoom() {
                listener.onUiAction(UiAction.BeginZoomInteraction)
            }

            override fun onWheelUpdateZoomTarget(globalZoom: Float) {
                cachedZoom = globalZoom
                rail?.mirrorLiveZoomFromPeer(globalZoom)
                listener.onUiAction(UiAction.UpdateZoomTarget(globalZoom))
            }

            override fun onWheelEndZoom(finalZoom: Float) {
                cachedZoom = finalZoom
                rail?.mirrorLiveZoomFromPeer(finalZoom)
                listener.onUiAction(UiAction.EndZoomInteraction(finalZoom))
            }

            override fun onWheelSelectShootingFps(num: Int, den: Int) {
                if (state.cameraState.isRecording) {
                    showToast(L10n.string(activity, "wheel.fps_locked_recording"), false)
                } else {
                    listener.onUiAction(UiAction.SetShootingFrameRate(num, den))
                }
            }

            override fun onWheelShutterModeChanged(mode: ShutterDisplayMode) {
                listener.onUiAction(UiAction.SetShutterDisplayMode(mode))
            }

            override fun onWheelSelectShutterSpeedDen(den: Int, isAuto: Boolean) {
                listener.onUiAction(UiAction.SetShutterSpeedDen(den, isAuto, final = true))
            }

            override fun onWheelSelectShutterAngle(angle: Float, isAuto: Boolean) {
                cachedShutterAngle = angle.toDouble()
                listener.onUiAction(UiAction.SetShutterAngle(angle, isAuto, final = true))
            }
        }

        rail?.listener = object : RightControlRailView.Listener {
            override fun onRailBeginZoom() = listener.onUiAction(UiAction.BeginZoomInteraction)
            override fun onRailUpdateZoomTarget(globalZoom: Float) {
                cachedZoom = globalZoom
                listener.onUiAction(UiAction.UpdateZoomTarget(globalZoom))
            }

            override fun onRailEndZoom(finalZoom: Float) {
                cachedZoom = finalZoom
                listener.onUiAction(UiAction.EndZoomInteraction(finalZoom))
            }

            override fun onRailFocusChanged(focusValue: Float) {
                // 拖动中 final=false（写合并节流），松手/交互结束回调时 final=true（立即补发最终值）
                val isFinal = rail?.isFocusInteracting != true
                listener.onUiAction(UiAction.SetFocus(focusValue, false, final = isFinal))
            }

            override fun onRailToggleAutoFocus(autoFocus: Boolean) =
                listener.onUiAction(UiAction.SetFocus(state.cameraState.focusValue, autoFocus, final = true))

        }

        bottomBar?.listener = object : BottomToolbarView.Listener {
            override fun onToolTap(tool: MonitorTool) {
                if (coordinator.current is OverlayState.ParamEditor || coordinator.current is OverlayState.MiniConfig) {
                    coordinator.dismissTop()
                }
                handleToolTap(tool)
            }

            override fun onToolLongPress(tool: MonitorTool, anchorCenterX: Int) {
                this@MonitorUiImpl.onToolLongPress(tool, anchorCenterX)
            }

            override fun onAudioMeterTap() {
                if (coordinator.dismiss(OverlayKind.PARAM_EDITOR)) return
                if (state.settings.monitorVolume <= .0001f) {
                    coordinator.open(OverlayState.QuickSettings)
                    settingsScroll?.scrollTo(0,0)
                    return
                }
                listener.onUiAction(UiAction.SetAudioMuted(!state.settings.audioMuted))
            }

            override fun onCleanTap() {
                if (coordinator.dismiss(OverlayKind.PARAM_EDITOR)) return
                toggleCleanFeed()
            }

            override fun onRailTap() {
                if (coordinator.dismiss(OverlayKind.PARAM_EDITOR)) return
                if (cleanFeed) return
                // Consecutive touch-ups can precede the next posted settings snapshot.
                gestureView?.resetTapHistory()
                val expanded = !state.settings.rightRailExpanded
                state = state.copy(settings = state.settings.copy(rightRailExpanded = expanded))
                lastRailExpanded = expanded
                bottomBar?.rightRailExpanded = expanded
                listener.onUiAction(UiAction.SetRightRailExpanded(expanded))
                relayout(animateWorkspace = true)
            }

            override fun onRecordTap() {
                if (coordinator.dismiss(OverlayKind.PARAM_EDITOR)) return
                handleRecordTap()
            }

            override fun onRecordHold() {
                if (coordinator.dismiss(OverlayKind.PARAM_EDITOR)) return
                handleRecordHold()
            }
        }

        overlayScrim?.setOnClickListener {
            if (!coordinator.dismissTop()) {
                // 无浮层时不应出现 scrim；兜底隐藏
                overlayScrim?.visibility = View.GONE
            }
        }

        quickSettings?.listener = object : QuickSettingsPanel.Listener {
            override fun onProfileSelected(profile: PreviewProfile) =
                listener.onUiAction(UiAction.SelectPreviewProfile(profile))

            override fun onVolumeChanged(volume: Float) {
                listener.onUiAction(UiAction.SetMonitorVolume(volume))
            }

            override fun onMuteChanged(muted: Boolean) {
                listener.onUiAction(UiAction.SetAudioMuted(muted))
            }

            override fun onSafetyLockChanged(enabled: Boolean) =
                listener.onUiAction(UiAction.SetRecordSafetyLock(enabled))

            override fun onAutoConnectChanged(enabled: Boolean) =
                listener.onUiAction(UiAction.SetAutoConnect(enabled))

            override fun onLanguageSelected(language: AppLanguage) =
                listener.onUiAction(UiAction.SetLanguage(language))

            override fun onOpenDiagnostics() {
                coordinator.open(OverlayState.Diagnostics)
            }

            override fun onResetAssist() {
                listener.onUiAction(UiAction.ResetAssistTools)
                coordinator.dismiss(OverlayKind.QUICK_SETTINGS)
            }

            override fun onOpenCameraExtras() {
                coordinator.open(OverlayState.CameraExtras)
            }

        }

        connectionSheet?.listener = object : ConnectionSheetView.Listener {
            override fun onConnRefresh() = listener.onUiAction(UiAction.RequestRefreshDiscovery)
            override fun onConnClose() {
                coordinator.dismiss(OverlayKind.CONNECTION_SHEET)
            }

            override fun onConnConnectCamera(camera: com.dsh.cinemonitor.protocol.DiscoveredCamera) {
                pendingHost = camera.host
                pendingPort = camera.port
                pendingDeviceName = camera.displayName
                lastErrorToast = null
                connectionSheet?.clearError()
                listener.onUiAction(UiAction.Connect(camera, null))
            }

            override fun onConnConnectManual(host: String, port: Int, deviceName: String?, pin: String?) {
                pendingHost = host
                pendingPort = port
                pendingDeviceName = deviceName
                lastErrorToast = null
                connectionSheet?.clearError()
                if (pin != null && coordinator.isPinVisible) {
                    // 提交 PIN 后立即收起 PIN 模态并进入连接加载卡片（认证失败会重新弹出 PIN 带错误）
                    suppressPinCancelOnce = true
                    coordinator.open(OverlayState.ConnectionSheet(pinVisible = false))
                    suppressPinCancelOnce = false
                }
                listener.onUiAction(UiAction.ConnectManual(host, port, deviceName, pin))
            }

            override fun onConnForgetPin(host: String, port: Int, deviceName: String?) =
                listener.onUiAction(UiAction.ForgetPin(host, port, deviceName))

            override fun onConnIsHostPaired(host: String): Boolean = try {
                pinStore?.hasPin(host) == true
            } catch (_: Throwable) {
                false
            }

            override fun onConnCancel() {
                // 视图侧已收起 PIN（取消按钮/遮罩点击/返回）：先同步协调器（避免 render 再次触发），再发一次 CancelConnect
                if (coordinator.isPinVisible) {
                    suppressPinCancelOnce = true
                    coordinator.open(OverlayState.ConnectionSheet(pinVisible = false))
                    suppressPinCancelOnce = false
                }
                listener.onUiAction(UiAction.CancelConnect)
            }

            override fun onConnDisconnect() {
                requestDisconnectFromPanel()
            }
        }

        guideConfig?.listener = object : GuideConfigPanel.Listener {
            override fun onConfigChanged(config: RenderConfig) {
                applyRenderConfig(config)
            }

            override fun onDismiss() {
                coordinator.dismiss(OverlayKind.GUIDE_CONFIG)
            }
        }

        cameraExtras?.listener = object : CameraExtrasPanel.Listener {
            override fun onDismiss() {
                coordinator.dismiss(OverlayKind.CAMERA_EXTRAS)
            }

            override fun onSetStabilization(level: Int) {
                listener.onUiAction(UiAction.SetStabilization(level))
            }

            override fun onSetAperture(aperture: Float) {
                listener.onUiAction(UiAction.SetAperture(aperture))
            }

            override fun onSetLight(enabled: Boolean, value: Int) {
                listener.onUiAction(UiAction.SetTorch(enabled, value))
            }

            override fun onSetAutoExposurePreference(pref: Int) {
                listener.onUiAction(UiAction.SetAutoExposurePreference(pref))
            }
        }

        diagnostics?.apply {
            onCopy = { listener.onUiAction(UiAction.CopyDiagnosticsReport) }
            onExport = { listener.onUiAction(UiAction.ExportDiagnosticsReport) }
            onClear = { listener.onUiAction(UiAction.ClearDiagnosticsLogs) }
            onClose = { coordinator.dismiss(OverlayKind.DIAGNOSTICS) }
            onTick = { listener.onUiAction(UiAction.RefreshDiagnostics) }
        }

        gestureView?.callback = object : ViewportGestureView.Callback {
            override fun onViewportSingleTap(nx: Float, ny: Float) = handleViewportSingleTap(nx, ny)
            override fun onViewportDoubleTap(nx: Float, ny: Float) = handleViewportDoubleTap(nx, ny)
            override fun onViewportLongPress(nx: Float, ny: Float) = handleViewportLongPress(nx, ny)
            override fun onViewportPinchBegin() {
                if (coordinator.isAnyOpen) return
                pinchStartScale = localConfig.zoomScale
            }

            override fun onViewportPinch(scale: Float) {
                if (coordinator.isAnyOpen) return
                if (gestureView?.isGestureActive != true) pinchStartScale = localConfig.zoomScale
                val next = (pinchStartScale * scale).coerceIn(1f, 4f)
                val cfg = localConfig
                applyRenderConfig(
                    cfg.copy(
                        zoomScale = next,
                        panOffsetX = clampPan(cfg.panOffsetX, next),
                        panOffsetY = clampPan(cfg.panOffsetY, next),
                    ),
                )
            }

            override fun onViewportPinchEnd() {
                if (coordinator.isAnyOpen) return
                val cfg = localConfig
                if (cfg.zoomScale < 1.08f) {
                    if (cfg.zoomScale != 1f || cfg.panOffsetX != 0f || cfg.panOffsetY != 0f) {
                        applyRenderConfig(cfg.copy(zoomScale = 1f, panOffsetX = 0f, panOffsetY = 0f))
                    }
                }
            }

            override fun onViewportPanBegin() = Unit

            override fun onViewportPan(dxPx: Float, dyPx: Float) {
                if (coordinator.isAnyOpen) return
                val cfg = localConfig
                if (cfg.zoomScale <= 1.05f) return
                val vw = max(1f, scopeOverlay?.width?.toFloat() ?: 1f)
                val vh = max(1f, gestureView?.height?.toFloat() ?: 1f)
                val dx = -(dxPx / vw) / cfg.zoomScale
                val dy = -(dyPx / vh) / cfg.zoomScale
                applyRenderConfig(
                    cfg.copy(
                        panOffsetX = clampPan(cfg.panOffsetX + dx, cfg.zoomScale),
                        panOffsetY = clampPan(cfg.panOffsetY + dy, cfg.zoomScale),
                    ),
                )
            }

            override fun onViewportPanEnd() = Unit
        }
    }

    // =====================================================================
    // 状态渲染
    // =====================================================================

    override fun render(state: MonitorUiState) {
        if (!attached) return
        this.state = state
        val cam = state.cameraState
        val camChanged = lastCameraState != cam
        lastCameraState = cam
        val zs = state.zoomState

        // 1. 语言（实时切换，无需重建 Activity）
        val langChanged = L10n.setLanguage(activity, state.settings.language)
        if (langChanged || lastLanguage == null) {
            lastLanguage = state.settings.language
            refreshAllLanguage()
        }

        // 2. 连接页 / 连接阶段（P1-1）
        renderConnectionState(state)
        val connectedNow = isConnected(state.sessionState)
        if (!connectedNow || coordinator.current is OverlayState.ConnectionSheet) {
            connectionSheet?.setConnected(connectedNow)
        }
        if (coordinator.isPinVisible) schedulePinWatch() else handler.removeCallbacks(pinWatchRunnable)

        // 3. 参数缓存（P1-13：isTargetAuthoritative 时不得用回读覆盖目标）
        if (!zs.isTargetAuthoritative && cam.zoomFactor > 0.1f) cachedZoom = cam.zoomFactor
        if (cam.iso > 0) cachedISO = cam.iso.toDouble()
        if (cam.whiteBalanceKelvin > 0) cachedWB = cam.whiteBalanceKelvin.toDouble()
        cachedTint = cam.tint.toDouble()
        if (cam.shutterDisplayMode == ShutterDisplayMode.ANGLE && cam.shutterAngle > 0.1f) {
            cachedShutterAngle = cam.shutterAngle.toDouble()
        } else if (cam.shutterSpeedDen > 0 && cam.frameRate > 0.1) {
            cachedShutterAngle = cam.frameRate / cam.shutterSpeedDen * 360.0
        }
        if (!gestureViewActive()) localConfig = state.renderConfig
        val zoomAuthChanged = zs.isTargetAuthoritative != lastZoomAuthoritative
        lastZoomAuthoritative = zs.isTargetAuthoritative
        val zoomLockChanged = zs.isLensLocked != lastZoomLocked
        lastZoomLocked = zs.isLensLocked
        val zoomRangeChanged = zs.effectiveMinGlobalZoom != lastRailZoomMin || zs.effectiveMaxGlobalZoom != lastRailZoomMax
        lastRailZoomMin = zs.effectiveMinGlobalZoom
        lastRailZoomMax = zs.effectiveMaxGlobalZoom
        if (camChanged || zoomAuthChanged || zoomLockChanged || zoomRangeChanged) wheelSyncPending = true

        // 4. 右侧轨展开 / 响应式几何（纯净模式期间冻结布局）
        val railExpanded = state.settings.rightRailExpanded && !cleanFeed
        val aspect = fittedAspect()
        if (!cleanFeed && (railExpanded != lastRailExpanded || kotlin.math.abs(aspect - pictureAspect) > .0005f)) {
            pictureAspect = aspect
            lastRailExpanded = railExpanded
            relayout()
        }
        bottomBar?.rightRailExpanded = state.settings.rightRailExpanded

        // 5. HUD（首次连接中的自动重试按连接中呈现，不显示“画面已冻结/正在重新连接”胶囊）
        val presentingConnect = isConnectingNow(state) && state.sessionState == SessionState.RECONNECTING
        val hudState = if (presentingConnect) state.copy(sessionState = SessionState.CONNECTING, reconnectAttempt = 0) else state
        topBar?.bind(hudState)
        if (cleanFeed && !hostStopped) updateCleanHud()
        bottomBar?.apply {
            isRecording = cam.isRecording
            recordSafetyLockEnabled = state.settings.recordSafetyLock
            audioMuted = state.settings.audioMuted
            val cfg = if (cleanFeed) RenderMath.cleanConfig(state.renderConfig) else state.renderConfig
            syncWithRenderConfig(cfg)
        }
        val streamingActive = (state.sessionState == SessionState.CONNECTED || state.sessionState == SessionState.PREVIEWING) &&
            state.reconnectAttempt == 0
        if (lastStreamingActive && !streamingActive) {
            bottomBar?.resetAudioMeter()
        }
        lastStreamingActive = streamingActive
        updateShortTierLabels(cam)
        rail?.apply {
            zoomTargetAuthoritative = zs.isTargetAuthoritative
            zoomRangeMin = zs.effectiveMinGlobalZoom
            zoomRangeMax = zs.effectiveMaxGlobalZoom
            // 结算/交互结束（授权态翻转）或相机状态变化时都要同步：settle 结束后释放回读保护，
            // 即使相机未再次推送 CAM_ZOOM（例如切镜基点跳过写）也要把右轨读数/徽标更新为最终全局倍率。
            if (camChanged || zoomAuthChanged || zoomRangeChanged) syncWithCameraState(cam, zs.isTargetAuthoritative)
        }

        // 6. 视口叠加层（ScopeOverlayView）
        val switching = state.isSwitchingPreviewProfile
        val waiting = when (hudState.sessionState) {
            SessionState.IDLE, SessionState.DISCONNECTED, SessionState.ERROR -> 1
            SessionState.CONNECTING, SessionState.AUTHENTICATING, SessionState.NEGOTIATING -> 2
            else -> 0
        }
        val frozen = cleanFeed && hudState.sessionState == SessionState.RECONNECTING
        val overlayCfg = if (gestureViewActive()) localConfig else state.renderConfig
        val drawCfg = if (cleanFeed) RenderMath.cleanConfig(overlayCfg) else overlayCfg
        val useStream = state.mediaStats.videoWidth > 0 && state.mediaStats.videoHeight > 0
        val vw = if (useStream) state.mediaStats.videoWidth else cam.videoWidth
        val vh = if (useStream) state.mediaStats.videoHeight else cam.videoHeight
        scopeOverlay?.applyState(drawCfg, switching, frozen, waiting, state.sessionDetail, vw, vh, cleanFeed)

        // 7. 参数编辑器同步（仅编辑器打开且未拖动时；P1-14/P1-13）
        val ov = coordinator.current
        if (ov is OverlayState.ParamEditor && wheel?.visibility == View.VISIBLE) {
            if (wheelSyncPending && wheel?.isDragging != true) {
                syncWheelFromCamera(ov.slot, cam, zs.isTargetAuthoritative, zs.isLensLocked, zs.effectiveMinGlobalZoom, zs.effectiveMaxGlobalZoom)
                wheelSyncPending = false
            }
            topBar?.activeSlot = ov.slot
        }

        // 8. 打开中的面板绑定
        when (val cur = coordinator.current) {
            OverlayState.QuickSettings -> quickSettings?.bind(state)
            is OverlayState.ConnectionSheet -> {
                if (!cur.pinVisible && connectionSheet?.isConnecting != true && state.sessionState != SessionState.CONNECTING &&
                    state.sessionState != SessionState.AUTHENTICATING && state.sessionState != SessionState.NEGOTIATING &&
                    state.connectionPhase != ConnectionPhase.CONNECTING &&
                    state.connectionPhase != ConnectionPhase.AUTHENTICATING &&
                    state.connectionPhase != ConnectionPhase.NEGOTIATING
                ) {
                    connectionSheet?.updateCameras(
                        state.discoveredCameras,
                        state.settings.lastCamera?.host,
                        state.settings.lastCamera?.port ?: -1,
                    )
                    connectionSheet?.updateDiag(state.localWifiIp)
                    connectionSheet?.prefillManual(state.settings.lastCamera?.host, state.settings.lastCamera?.port ?: 2222)
                }
            }
            OverlayState.Diagnostics -> diagnostics?.bind(state)
            OverlayState.GuideConfig -> if (!gestureViewActive()) guideConfig?.bind(state.renderConfig)
            OverlayState.CameraExtras -> {
                val connected = isConnected(state.sessionState)
                if (cam != lastExtraBindCam || connected != lastExtraBindConnected || state.readOnlyProps != lastExtraBindReadOnly) {
                    lastExtraBindCam = cam
                    lastExtraBindConnected = connected
                    lastExtraBindReadOnly = state.readOnlyProps
                    cameraExtras?.bind(cam, connected, state.readOnlyProps)
                }
            }
            else -> Unit
        }
    }

    private fun renderConnectionState(state: MonitorUiState) {
        val nowConnected = isConnected(state.sessionState)
        val connectingNow = isConnectingNow(state)

        // PIN 模态被视图内部直接关闭（取消按钮/遮罩）时同步协调器状态并清理 pending/取消连接（P1-1）
        if (coordinator.isPinVisible && connectionSheet?.isPinPromptVisible != true) {
            syncPinDismissedByView()
        }

        // 连接成功：PIN 隐藏 + 连接页 160ms 收起动画（P1-1）
        if (nowConnected && !lastConnected) {
            if (coordinator.isPinVisible) connectionSheet?.dismissPinPrompt()
            if (coordinator.current is OverlayState.ConnectionSheet) {
                coordinator.dismiss(OverlayKind.CONNECTION_SHEET)
            } else if (connectionSheet?.visibility == View.VISIBLE) {
                connectionSheet?.visibility = View.GONE
            }
            lastErrorToast = null
        }
        lastConnected = nowConnected

        // 连接失败兜底（协议层 TCP 失败以 onError + DISCONNECTED 上报时 App 未回调 notifyConnectionFailed）
        val prev = prevSessionState
        prevSessionState = state.sessionState
        val connectingBefore = prev == SessionState.CONNECTING || prev == SessionState.AUTHENTICATING ||
            prev == SessionState.NEGOTIATING
        if (connectingBefore && !connectingNow && !nowConnected && state.sessionState != SessionState.RECONNECTING) {
            if (state.sessionState == SessionState.ERROR || state.connectionPhase == ConnectionPhase.ERROR) {
                val alreadyShown = coordinator.current is OverlayState.ConnectionSheet &&
                    connectionSheet?.isErrorBannerVisible == true
                // PIN 认证失败：保持 PIN 模态内错误提示（不移交错误横幅）
                if (!alreadyShown && !coordinator.isPinVisible) {
                    val reason = lastErrorToast ?: state.sessionDetail ?: "连接失败"
                    val (host, port, dev) = resolveConnectTarget(state)
                    notifyConnectionFailed(reason, host, port, dev)
                }
            }
        }

        if (connectingNow) {
            // 进入连接加载状态：关闭 PIN 模态并保留连接页（若未打开则打开）
            if (coordinator.isPinVisible) {
                suppressPinCancelOnce = true
                coordinator.open(OverlayState.ConnectionSheet(pinVisible = false))
                suppressPinCancelOnce = false
            }
            if (coordinator.current !is OverlayState.ConnectionSheet && !cleanFeed) {
                coordinator.open(OverlayState.ConnectionSheet(pinVisible = false))
            }
            val sheet = connectionSheet
            if (sheet != null && coordinator.current is OverlayState.ConnectionSheet && !coordinator.isPinVisible) {
                val (host, port, dev) = resolveConnectTarget(state)
                if (!sheet.isConnecting) sheet.presentConnecting(host, port, dev, state.connectionStep)
                val elapsed = if (state.connectionStartedAtMs > 0L) {
                    (SystemClock.elapsedRealtime() - state.connectionStartedAtMs).coerceAtLeast(0L)
                } else 0L
                sheet.updateConnectingStep(state.connectionStep, elapsed)
                handler.removeCallbacks(connectingTicker)
                handler.postDelayed(connectingTicker, 200L)
            }
        } else {
            handler.removeCallbacks(connectingTicker)
            // 取消/主动断开/失败回 Idle：连接页退出加载卡片恢复列表
            if (connectionSheet?.isConnecting == true && coordinator.current is OverlayState.ConnectionSheet && !coordinator.isPinVisible) {
                if (state.sessionState == SessionState.IDLE || state.sessionState == SessionState.DISCONNECTED ||
                    state.sessionState == SessionState.ERROR
                ) {
                    connectionSheet?.showIdle()
                }
            }
        }

        // 首次进入：无自动连接目标时展示连接页（对齐 iPad 启动即扫描局域网）
        if (!initialAutoSheetDone) {
            initialAutoSheetDone = true
            if (!nowConnected && !connectingNow && state.sessionState == SessionState.IDLE && coordinator.current == OverlayState.None) {
                coordinator.open(OverlayState.ConnectionSheet(pinVisible = false))
            }
        }
    }

    private fun isConnected(s: SessionState): Boolean = s == SessionState.CONNECTED || s == SessionState.PREVIEWING

    private fun isConnectingNow(): Boolean = isConnectingNow(state)

    private fun isConnectingNow(s: MonitorUiState): Boolean {
        val st = s.sessionState
        if (st == SessionState.CONNECTING || st == SessionState.AUTHENTICATING || st == SessionState.NEGOTIATING) return true
        if (st == SessionState.CONNECTED || st == SessionState.PREVIEWING) return false
        val phaseActive = s.connectionPhase == ConnectionPhase.CONNECTING ||
            s.connectionPhase == ConnectionPhase.AUTHENTICATING ||
            s.connectionPhase == ConnectionPhase.NEGOTIATING
        if (st == SessionState.RECONNECTING) {
            // 首次连接中的协议自动重试（20s 超时窗口内）：仍显示连接加载卡片
            return s.connectionStartedAtMs > 0L && phaseActive
        }
        return phaseActive
    }

    /**
     * 连接/重连卡片与失败横幅的目标解析：优先当前连接目标，其次本次 UI 选择的 pending 目标，最后最近连接记录。
     * 三者保持同一来源（host/port/deviceName），避免已连接后重连时 host 取 lastCamera、port 回落默认 2222 的不一致。
     */
    private fun resolveConnectTarget(s: MonitorUiState): Triple<String, Int, String?> =
        ConnectionCardTarget.resolve(s, pendingHost, pendingPort, pendingDeviceName)

    private fun gestureViewActive(): Boolean = gestureView?.isGestureActive == true

    private fun refreshAllLanguage() {
        topBar?.refreshLanguage()
        bottomBar?.refreshLanguage()
        rail?.refreshLanguage()
        wheel?.refreshLanguage()
        connectionSheet?.refreshLanguage()
        quickSettings?.refreshLanguage()
        diagnostics?.refreshLanguage()
        guideConfig?.refreshLanguage()
        cameraExtras?.refreshLanguage()
        updateShortTierLabels(state.cameraState)
        scopeOverlay?.invalidate()
        quickSettings?.invalidate()
        rail?.invalidate()
        if (coordinator.current is OverlayState.MiniConfig) {
            val tool = coordinator.activeMiniConfigTool
            if (tool != null) showMiniConfigView(tool)
        }
        if (coordinator.current == OverlayState.Diagnostics) diagnostics?.bind(state)
    }

    // =====================================================================
    // 布局（ParamStripMetrics 唯一几何；P1-5 / P1-12）
    // =====================================================================

    private fun relayout(animateWorkspace: Boolean = false) {
        if (!animateWorkspace && editorAnimator?.isRunning == true) {
            layoutDeferred = true
            return
        }
        layoutDeferred = false
        val r = root ?: return
        val W = r.width
        val H = r.height
        if (W <= 0 || H <= 0) return
        pictureAspect = fittedAspect()
        val railExpanded = state.settings.rightRailExpanded
        val m = ParamStripMetrics.preview(W, H, density, railExpanded, pictureAspect)
        currentMetrics = m
        val topBarH = m.topBarH
        val bottomBarH = m.bottomBarH
        transitionWorkspace(W,H,m,animateWorkspace)

        placeAt(topBar,0,0,W,topBarH)
        topBar?.showResolutionInBand=cleanFeed
        val band=topBar?.telemetryBand
        val box=if(cleanFeed) ParamStripMetrics.fullPicture(W,H,pictureAspect) else m.vpRect
        val infoW=(box.width()-dp(16f)).coerceAtLeast(0)
        val gap=box.top-topBarH
        val infoY=if (!cleanFeed && gap>=dp(32f)) topBarH+(min(gap,dp(72f))-dp(30f))/2 else box.top+dp(4f)
        placeAt(band,box.left+dp(8f),infoY,infoW,dp(30f))
        positionCleanInfo(infoY)
        band?.visibility=if(!cleanFeed || quickSettings?.infoSwitch?.isChecked==true) View.VISIBLE else View.INVISIBLE
        bottomBar?.let { dock ->
            dock.stackKeys = m.stackedKeys
            dock.reservedWidth = m.cornerW
            val groupW = if (m.stackedKeys) m.cornerW else m.cornerW+dp(80f)
            placeAt(dock,W-groupW,H-m.cornerH,groupW,m.cornerH)
            // Finish on a row boundary so no partial telemetry or lens name peeks out.
            val panelH = when {
                W < dp(590f) -> topBarH + dp(60f)
                m.midH >= dp(376f) -> topBarH + dp(58f)
                else -> topBarH + dp(41f)
            }
            placeAt(dock.toolPanel,0,0,W,min(H,panelH))
            val audioH=dp(48f)
            val audioRight = if (box.bottom>H-m.cornerH) min(box.right,W-groupW) else box.right
            val audioW = (audioRight-box.left-dp(12f)).coerceIn(0,dp(184f))
            placeAt(dock.audioMeter,box.left+dp(6f),max(box.top,box.bottom-audioH-dp(4f)),audioW,audioH)
        }

        // 3) 控制轨根据余量停靠右侧或下方
        // A closing rail keeps its old size and axis until the fade finishes.
        if (railExpanded) {
            if (m.trayH > 0) placeAt(rail, 0, H - bottomBarH - m.trayH, W, m.trayH)
            else placeAt(rail, W - m.dockWidth - m.railW, m.midY, m.railW, m.midH)
        }

        // Keep both rows reserved, including when telemetry changes during editing.
        if (editorAnimator == null) placeAt(wheel, 0, 0, W, editorHeight(m))

        // 5) 快捷设置面板（右上）
        val qsW = min(dp(392f), W - dp(16f))
        val qsH = min(dp(434f), (H - m.telemetryH - dp(12f)).coerceAtLeast(0))
        val qsY = min(m.telemetryH + dp(4f), max(0, H - qsH - dp(8f)))
        placeAt(settingsScroll, W - qsW - dp(8f), qsY, qsW, qsH)

        // 6) 引导与安全框面板（居中浮层）
        val gW = min(dp(740f), W - dp(16f))
        val gH = min(dp(500f), H - dp(24f))
        placeAt(guideConfig, (W - gW) / 2, (H - gH) / 2, gW, gH)

        // 7) 相机扩展面板（居中/内容区，不侵入主画面）
        val eW = min(dp(560f), W - dp(16f))
        val eH = min(dp(520f), H - dp(24f))
        placeAt(cameraExtras, (W - eW) / 2, (H - eH) / 2, eW, eH)

        // 8) Toast（顶栏下沿）
        val toastW = min(dp(460f), W - dp(40f))
        placeAt(toastBanner, (W - toastW) / 2, topBarH + dp(12f), toastW, dp(34f))

        // 9) short/compact 档操作入口 + QS 窄屏相机操作区（P1-12）
        updateShortTierActions(m)

        // 10) 迷你配置条（锚定底栏长按按钮上方）
        if (coordinator.current is OverlayState.MiniConfig) positionMiniConfig(W, H)
    }

    private fun updateShortTierActions(m: ViewportMetrics) {
        // Camera control stays in the rail, never duplicated in settings.
        shortTierActions?.visibility = View.GONE
        bottomBar?.compactRail = m.compactRail
    }

    private fun placeAt(view: View?, x: Int, y: Int, w: Int, h: Int) {
        view ?: return
        val lp = view.layoutParams as? FrameLayout.LayoutParams ?: FrameLayout.LayoutParams(w, h)
        if (lp.width == w && lp.height == h && lp.leftMargin == x && lp.topMargin == y &&
            lp.gravity == (android.view.Gravity.TOP or android.view.Gravity.LEFT)
        ) return
        lp.width = w
        lp.height = h
        lp.gravity = android.view.Gravity.TOP or android.view.Gravity.LEFT
        lp.leftMargin = x
        lp.topMargin = y
        lp.rightMargin = 0
        lp.bottomMargin = 0
        view.layoutParams = lp
    }

    private fun dp(v: Float): Int = (v * density).roundToInt()

    // =====================================================================
    // 返回键 / 浮层协调（P0-1）
    // =====================================================================

    override fun handleBack(): Boolean {
        if (bottomBar?.closePalette()==true) return true
        if (coordinator.dismissTop()) return true
        if (cleanFeed) {
            toggleCleanFeed()
            return true
        }
        return false
    }

    private fun onOverlayTransition(prev: OverlayState, next: OverlayState) {
        root?.cancelCleanShortcut()
        if (next != OverlayState.None) {
            cleanHud?.cancelHold()
            gestureView?.cancelCleanFocus()
        }
        bottomBar?.closePalette(immediate=true)
        // PIN 子状态切换（同一 ConnectionSheet 浮层内）
        if (prev is OverlayState.ConnectionSheet && next is OverlayState.ConnectionSheet) {
            if (prev.pinVisible && !next.pinVisible) {
                connectionSheet?.dismissPinPrompt()
                val suppress = suppressPinCancelOnce
                suppressPinCancelOnce = false
                // 用户关闭 PIN（取消按钮/返回/遮罩）：连接中 → 取消连接；预输入 → 仅清理 pending（CancelConnect 兼容两者）
                if (!suppress) {
                    listener.onUiAction(UiAction.CancelConnect)
                }
            } else if (!prev.pinVisible && next.pinVisible) {
                ensureSheetVisible()
                connectionSheet?.presentPinPrompt(pinHost, pinPort, pinDevice, pinError)
            }
            return
        }
        // 参数编辑器切换到另一槽位：从当前呈现值直接形变到新目标（可中断，不重置）
        if (prev is OverlayState.ParamEditor && next is OverlayState.ParamEditor) {
            openParamEditor(next.slot)
            topBar?.activeSlot = next.slot
            return
        }

        // 同一帧内先关闭 prev
        when (prev) {
            OverlayState.None -> Unit
            is OverlayState.ParamEditor -> closeParamEditor(prev.slot)
            is OverlayState.MiniConfig -> {
                miniConfig?.visibility = View.GONE
            }
            OverlayState.GuideConfig -> {
                guideConfig?.visibility = View.GONE
            }
            OverlayState.CameraExtras -> {
                cameraExtras?.visibility = View.GONE
                lastExtraBindCam = null
            }
            OverlayState.QuickSettings -> settingsScroll?.let { panel ->
                if (next == OverlayState.None) {
                    playOverlayExit(panel) {
                        if (coordinator.current != OverlayState.QuickSettings) panel.visibility = View.GONE
                    }
                } else {
                    panel.animate().cancel()
                    panel.visibility = View.GONE
                }
            }
            is OverlayState.ConnectionSheet -> closeSheetView()
            OverlayState.Diagnostics -> {
                diagnostics?.onHidden()
                diagnostics?.visibility = View.GONE
            }
        }

        // 再打开 next
        when (next) {
            OverlayState.None -> Unit
            is OverlayState.ParamEditor -> openParamEditor(next.slot)
            is OverlayState.MiniConfig -> showMiniConfigView(next.tool)
            OverlayState.GuideConfig -> openGuideConfigView()
            OverlayState.CameraExtras -> openCameraExtrasView()
            OverlayState.QuickSettings -> openQuickSettingsView()
            is OverlayState.ConnectionSheet -> openSheetView(next.pinVisible)
            OverlayState.Diagnostics -> openDiagnosticsView()
        }

        // 全屏半透明 scrim：仅 MiniConfig / GuideConfig / QuickSettings / CameraExtras 打开时显示
        val scrimOn = next is OverlayState.MiniConfig || next == OverlayState.GuideConfig ||
            next == OverlayState.QuickSettings || next == OverlayState.CameraExtras
        // The two top actions stay interactive while Quick Settings is open.
        overlayScrim?.let { scrim ->
            val lp = scrim.layoutParams as FrameLayout.LayoutParams
            val inset = if (next == OverlayState.QuickSettings) (currentMetrics?.topBarH ?: dp(ParamStripMetrics.TOP_BAR_NORMAL_H)) else 0
            if (lp.topMargin != inset) {
                lp.topMargin = inset
                scrim.layoutParams = lp
            }
            scrim.visibility = if (scrimOn && !cleanFeed) View.VISIBLE else View.GONE
        }
        topBar?.activeSlot = (next as? OverlayState.ParamEditor)?.slot
    }

    private fun openQuickSettingsView() {
        quickSettings?.bind(state)
        settingsScroll?.let { panel ->
            panel.scrollTo(0, 0)
            val reversing = panel.visibility == View.VISIBLE
            panel.visibility = View.VISIBLE
            playOverlayEnter(panel, reversing)
        }
    }

    private fun openDiagnosticsView() {
        diagnostics?.refreshLanguage()
        diagnostics?.bind(state)
        diagnostics?.visibility = View.VISIBLE
        diagnostics?.onShown()
        listener.onUiAction(UiAction.RefreshDiagnostics)
    }

    private fun openGuideConfigView() {
        val panel = guideConfig ?: return
        panel.refreshLanguage()
        panel.bind(currentConfig())
        panel.visibility = View.VISIBLE
    }

    private fun openCameraExtrasView() {
        val panel = cameraExtras ?: return
        panel.refreshLanguage()
        val cam = state.cameraState
        val connected = isConnected(state.sessionState)
        panel.bind(cam, connected, state.readOnlyProps)
        lastExtraBindCam = cam
        lastExtraBindConnected = connected
        lastExtraBindReadOnly = state.readOnlyProps
        panel.visibility = View.VISIBLE
    }

    private fun ensureSheetVisible() {
        val sheet = connectionSheet ?: return
        sheet.cancelCollapseIfNeeded()
        sheet.setConnected(isConnected(state.sessionState))
        if (sheet.visibility != View.VISIBLE) {
            sheet.refreshLanguage()
            sheet.updateCameras(state.discoveredCameras, state.settings.lastCamera?.host, state.settings.lastCamera?.port ?: -1)
            sheet.updateDiag(state.localWifiIp)
            sheet.prefillManual(state.settings.lastCamera?.host, state.settings.lastCamera?.port ?: 2222)
            sheet.visibility = View.VISIBLE
            sheet.requestApplyInsets()
        }
    }

    private fun requestDisconnectFromPanel() {
        if (!isConnected(state.sessionState)) {
            connectionSheet?.setConnected(false)
            return
        }
        if (!state.cameraState.isRecording) {
            listener.onUiAction(UiAction.RequestDisconnect)
            return
        }
        showRecordingDisconnectConfirm()
    }

    private fun showRecordingDisconnectConfirm() {
        if (disconnectConfirmShowing || activity.isFinishing) return
        disconnectConfirmShowing = true
        try {
            val dialog = AlertDialog.Builder(activity)
                .setTitle(L10n.string(activity, "conn.disconnect_recording_title"))
                .setMessage(L10n.string(activity, "conn.disconnect_recording_msg"))
                .setNegativeButton(L10n.string(activity, "common.cancel")) { d, _ -> d.dismiss() }
                .setPositiveButton(L10n.string(activity, "conn.disconnect_confirm_btn")) { d, _ ->
                    d.dismiss()
                    listener.onUiAction(UiAction.RequestDisconnect)
                }
                .setOnDismissListener { disconnectConfirmShowing = false }
                .create()
            dialog.show()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.let {
                it.setTextColor(CmTheme.RECORD_RED)
                attachPressFeedback(it)
            }
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.let { attachPressFeedback(it) }
        } catch (_: Throwable) {
            disconnectConfirmShowing = false
        }
    }

    private fun openSheetView(pinVisible: Boolean) {
        val sheet = connectionSheet ?: return
        ensureSheetVisible()
        if (pinVisible) {
            sheet.presentPinPrompt(pinHost, pinPort, pinDevice, pinError)
        } else if (!sheet.isConnecting && !isConnectingNow()) {
            listener.onUiAction(UiAction.RequestRefreshDiscovery)
        }
    }

    private fun closeSheetView() {
        val sheet = connectionSheet ?: return
        if (isConnectingNow()) {
            listener.onUiAction(UiAction.CancelConnect)
        }
        sheet.dismissPinPrompt()
        sheet.clearError()
        if (sheet.visibility == View.VISIBLE) {
            sheet.dismissWithCollapse {
                if (coordinator.current !is OverlayState.ConnectionSheet) sheet.visibility = View.GONE
            }
        } else {
            sheet.visibility = View.GONE
        }
    }

    // =====================================================================
    // 参数编辑器（P1-5 / P1-6：一镜到底形变动画，不调用 relayout）
    // =====================================================================

    private fun onParamSlotClick(slot: TopParamSlot) {
        val cur = coordinator.current
        if (cur is OverlayState.ParamEditor && cur.slot == slot) {
            coordinator.dismiss(OverlayKind.PARAM_EDITOR)
            return
        }
        if (!configureWheelForSlot(slot)) return
        coordinator.open(OverlayState.ParamEditor(slot))
    }

    private fun configureWheelForSlot(slot: TopParamSlot): Boolean {
        val w = wheel ?: return false
        val cam = state.cameraState
        val zs = state.zoomState
        if (currentMetrics == null) relayout()
        when (slot) {
            TopParamSlot.FPS -> {
                val opts = cam.availableShootingFrameRates.ifEmpty { fallbackFrameRates() }
                w.configureForDiscreteFPS(
                    opts,
                    if (cam.fpsNum > 0) cam.fpsNum else 24,
                    if (cam.fpsDen > 0) cam.fpsDen else 1,
                    cam.isRecording,
                )
            }
            TopParamSlot.SHUTTER -> {
                val den = if (cam.shutterSpeedDen > 0) cam.shutterSpeedDen else 48
                val angle = if (cam.shutterAngle > 0.1f) cam.shutterAngle else cachedShutterAngle.toFloat()
                w.configureForShutter(
                    cam.shutterDisplayMode,
                    den,
                    angle,
                    cam.shutterAuto,
                    cam.availableShutterSpeedDens,
                    cam.availableShutterAngles,
                    // Duration and reciprocal speed have opposite ordering.
                    cam.shutterDenRange.first,
                    cam.shutterDenRange.last,
                )
            }
            TopParamSlot.LENS -> {
                val stops = if (cam.isFrontCameraActive) listOf(1f) else cam.rearOpticalZoomStops.ifEmpty { listOf(0.5f, 1f) }
                val zoom = if (zs.isTargetAuthoritative && zs.userTargetGlobalZoom > 0.05f) zs.userTargetGlobalZoom else cachedZoom
                val lo = if (zs.effectiveMinGlobalZoom > 0f && zs.effectiveMaxGlobalZoom >= zs.effectiveMinGlobalZoom) {
                    zs.effectiveMinGlobalZoom
                } else {
                    if (cam.availableLenses.isNotEmpty()) cam.currentZoomMin else 0.5f
                }
                val hi = if (zs.effectiveMinGlobalZoom > 0f && zs.effectiveMaxGlobalZoom >= zs.effectiveMinGlobalZoom) {
                    zs.effectiveMaxGlobalZoom
                } else {
                    if (cam.availableLenses.isNotEmpty()) cam.currentZoomMax else 15f
                }
                w.configureForLensPicker(
                    cam.availableLenses,
                    cam.activeCameraId,
                    zs.isLensLocked,
                    zoom,
                    lo,
                    hi,
                    stops,
                )
            }
            TopParamSlot.ISO -> {
                if (cam.isIsoRangeAvailable) {
                    val lo = cam.isoMin.toDouble()
                    val hi = cam.isoMax.toDouble()
                    val step = if (cam.isoMax <= 1600) 10.0 else if (cam.isoMax <= 6400) 25.0 else 50.0
                    val presets = listOf(lo, 100.0, 200.0, 400.0, 800.0, 1600.0, 3200.0, 6400.0, hi)
                        .filter { it >= lo && it <= hi }.distinct().sorted()
                    val titles = presets.map { it.roundToInt().toString() }
                    val current = if (cam.isoAuto) cam.iso.toDouble() else cachedISO.coerceIn(lo, hi)
                    w.configureForSlot(TopParamSlot.ISO, current, cam.isoAuto, lo, hi, step, presets, titles)
                } else {
                    w.showRangeUnavailable(TopParamSlot.ISO)
                }
            }
            TopParamSlot.WB -> {
                if (cam.isWbRangeAvailable) {
                    val lo = cam.wbMin.toDouble()
                    val hi = cam.wbMax.toDouble()
                    val step = if (hi - lo > 4000.0) 50.0 else 25.0
                    val presets = listOf(3200.0, 4300.0, 5000.0, 5600.0, 6500.0, 7500.0)
                        .filter { it >= lo && it <= hi }.ifEmpty { listOf(lo, hi) }
                    val titles = presets.map { "${it.roundToInt()}K" }
                    val current = cachedWB.coerceIn(lo, hi)
                    w.configureForSlot(TopParamSlot.WB, current, cam.whiteBalanceAuto, lo, hi, step, presets, titles)
                    w.syncTintStateFromCamera(cam.tintMin, cam.tintMax, cam.tint, cam.tintAuto)
                } else {
                    w.showRangeUnavailable(TopParamSlot.WB)
                }
            }
        }
        wheelSyncPending = false
        return true
    }

    private fun syncWheelFromCamera(
        slot: TopParamSlot,
        cam: CameraState,
        authoritative: Boolean,
        lensLocked: Boolean,
        zoomMin: Float = 0f,
        zoomMax: Float = 0f,
    ) {
        val w = wheel ?: return
        when (slot) {
            TopParamSlot.ISO -> w.syncIsoStateFromCamera(cam.isoMin, cam.isoMax, cam.iso, cam.isoAuto)
            TopParamSlot.WB -> {
                w.syncWbStateFromCamera(cam.wbMin, cam.wbMax, cam.whiteBalanceKelvin, cam.whiteBalanceAuto)
                w.syncTintStateFromCamera(cam.tintMin, cam.tintMax, cam.tint, cam.tintAuto)
            }
            TopParamSlot.LENS -> if (!authoritative) w.syncLensStateFromCamera(cam, lensLocked, zoomMin, zoomMax)
            else -> Unit
        }
    }

    private fun fallbackFrameRates(): List<ShootingFrameRateOption> = listOf(
        ShootingFrameRateOption(24000, 1001), ShootingFrameRateOption(24, 1), ShootingFrameRateOption(25, 1),
        ShootingFrameRateOption(30000, 1001), ShootingFrameRateOption(30, 1), ShootingFrameRateOption(50, 1),
        ShootingFrameRateOption(60000, 1001), ShootingFrameRateOption(60, 1),
    )

    private fun slotRectF(slot: TopParamSlot, m: ViewportMetrics?): RectF {
        val rowY = (m?.paramRowY ?: dp(48f)).toFloat()
        val rowH = (m?.paramRowH ?: dp(76f)).toFloat()
        val sv = topBar?.slotView(slot)
        val left = sv?.left?.toFloat() ?: 0f
        val w = sv?.width?.toFloat()?.takeIf { it > 1f } ?: dp(110f).toFloat()
        return RectF(left, rowY, left + w, rowY + rowH)
    }

    private fun editorHeight(m: ViewportMetrics?) =
        min(root?.height ?: dp(124f), dp(if(m?.shortTier==true) 110f else 124f))

    private fun editorTargetRect(m: ViewportMetrics?, width: Int) =
        RectF(0f, 0f, width.toFloat(), editorHeight(m).toFloat())

    private fun currentWheelFrame(): RectF? {
        val w = wheel ?: return null
        w.clipBounds?.let { return RectF(it) }
        val lp = w.layoutParams as? FrameLayout.LayoutParams
        if (lp != null && lp.width > 0 && lp.height > 0) {
            return RectF(
                lp.leftMargin.toFloat(),
                lp.topMargin.toFloat(),
                (lp.leftMargin + lp.width).toFloat(),
                (lp.topMargin + lp.height).toFloat(),
            )
        }
        if (w.width > 0 && w.height > 0) {
            return RectF(w.left.toFloat(), w.top.toFloat(), w.right.toFloat(), w.bottom.toFloat())
        }
        return null
    }

    private fun openParamEditor(slot: TopParamSlot) {
        val w = wheel ?: return
        val r = root ?: return
        val W = r.width
        if (W <= 0) return
        val m = currentMetrics ?: ParamStripMetrics.preview(W, r.height, density, state.settings.rightRailExpanded && !cleanFeed)
        val slotRect = slotRectF(slot, m)
        val target = editorTargetRect(m, W)
        val wasVisible = w.visibility == View.VISIBLE
        val from = if (wasVisible) currentWheelFrame() ?: slotRect else slotRect
        // 选中槽位恢复正常态（位于不透明编辑器下方，避免闪白）；其余 4 槽压缩淡出 + 时间码隐藏
        topBar?.slotView(slot)?.let { sv ->
            sv.animate().cancel()
            sv.alpha = 1f
            sv.scaleX = 1f
            sv.translationX = 0f
            sv.isEnabled = true
        }
        placeAt(w, 0, 0, W, editorHeight(m))
        if (!wasVisible) w.alpha = 0f
        w.visibility = View.VISIBLE
        animateOtherSlotsForEditor(selected = slot, open = true)
        animateEditorFrame(from, target, open = true)
        topBar?.activeSlot = slot
    }

    private fun closeParamEditor(slot: TopParamSlot) {
        val w = wheel ?: return
        if (w.isZoomInteracting) {
            // P1-13：关闭参数编辑器/隐藏视图时幂等结束连续变焦交互并提交当前目标
            listener.onUiAction(UiAction.EndZoomInteraction(cachedZoom))
        }
        val r = root ?: return
        val m = currentMetrics ?: ParamStripMetrics.preview(r.width, r.height, density, state.settings.rightRailExpanded && !cleanFeed)
        val target = slotRectF(slot, m)
        if (w.visibility == View.VISIBLE) {
            val from = currentWheelFrame() ?: target
            animateEditorFrame(from, target, open = false)
        } else {
            restoreSlotsImmediate()
        }
        animateOtherSlotsForEditor(selected = null, open = false)
        topBar?.activeSlot = null
    }

    private fun animateEditorFrame(from: RectF, to: RectF, open: Boolean) {
        val w = wheel ?: return
        val old = editorAnimator
        editorAnimator = null
        old?.cancel()
        // A changing LayoutParams width would measure and lay out the entire
        // scroll strip on every vsync. Only update the RenderNode clip here.
        val clip = Rect()
        val startAlpha = w.alpha
        fun applyFrame(t: Float) {
            clip.set(
                (from.left + (to.left - from.left) * t).roundToInt(),
                (from.top + (to.top - from.top) * t).roundToInt(),
                (from.right + (to.right - from.right) * t).roundToInt(),
                (from.bottom + (to.bottom - from.bottom) * t).roundToInt()
            )
            w.clipBounds = clip
            w.alpha = if (open) startAlpha + (1f - startAlpha) * t
                else startAlpha * kotlin.math.sqrt((1f - t).coerceAtLeast(0f))
        }
        applyFrame(0f)
        val anim = ValueAnimator.ofFloat(0f, 1f)
        anim.duration = if (open) CmMotion.MOTION_EDITOR_OPEN_MS else CmMotion.MOTION_EDITOR_CLOSE_MS
        anim.interpolator = CmMotion.editorInterpolator(open)
        anim.addUpdateListener { if (editorAnimator === anim) applyFrame(it.animatedFraction) }
        anim.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (editorAnimator !== anim) return
                editorAnimator = null
                if (!open) w.visibility = View.GONE
                w.clipBounds = null
                w.alpha = 1f
                if (layoutDeferred) root?.post { if (layoutDeferred) relayout() }
            }
        })
        editorAnimator = anim
        anim.start()
    }

    /**
     * 其他 4 个参数槽压缩淡出（scaleX 1→0.85 / alpha 1→0 / 向相邻边缘平移）与时间码隐藏（0–140ms）；
     * 关闭时反向恢复。可中断：从当前呈现值继续。
     */
    private fun animateOtherSlotsForEditor(selected: TopParamSlot?, open: Boolean) {
        val tb = topBar ?: return
        val old = slotFadeAnimator
        slotFadeAnimator = null
        old?.cancel()

        val slots = tb.orderedSlotViews
        if (slots.isEmpty()) return
        val selectedIndex = if (selected != null) {
            slots.indexOfFirst { it === tb.slotView(selected) }
        } else -1

        // 捕获起始值
        val startAlpha = FloatArray(slots.size) { slots[it].alpha }
        val startScale = FloatArray(slots.size) { slots[it].scaleX }
        val startTx = FloatArray(slots.size) { slots[it].translationX }
        // 其余槽位压缩淡出并保持可点击（真机要求可直接点另一槽位中断切换；0.22 仍可被无障碍/点击命中）
        val targetAlpha = FloatArray(slots.size) { i -> if (open && i != selectedIndex) 0.22f else 1f }
        val targetScale = FloatArray(slots.size) { i -> if (open && i != selectedIndex) 0.85f else 1f }
        val targetTx = FloatArray(slots.size) { i ->
            if (open && i != selectedIndex) {
                val dir = if (selectedIndex < 0 || i < selectedIndex) -1f else 1f
                dir * dp(14f)
            } else 0f
        }
        for (i in slots.indices) {
            slots[i].isEnabled = true
        }
        val tc = tb.timecodeLabel

        val duration = if (open) CmMotion.EDITOR_OTHER_SLOTS_FADE_MS else CmMotion.MOTION_EDITOR_CLOSE_MS
        val anim = ValueAnimator.ofFloat(0f, 1f)
        anim.duration = duration
        anim.interpolator = CmMotion.editorInterpolator(open)
        anim.addUpdateListener { va ->
            if (slotFadeAnimator !== anim) return@addUpdateListener
            val t = va.animatedValue as Float
            for (i in slots.indices) {
                val v = slots[i]
                v.alpha = startAlpha[i] + (targetAlpha[i] - startAlpha[i]) * t
                v.scaleX = startScale[i] + (targetScale[i] - startScale[i]) * t
                v.translationX = startTx[i] + (targetTx[i] - startTx[i]) * t
            }
        }
        anim.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (slotFadeAnimator !== anim) return
                slotFadeAnimator = null
                if (!open) restoreSlotsImmediate()
            }
        })
        slotFadeAnimator = anim
        anim.start()
        // 时间码独立时间轴（契约 §2.4：打开 0–140ms alpha 1→0 隐藏；关闭随 180ms 反向恢复）
        tc.animate().cancel()
        if (open) {
            tc.animate().alpha(0f).setDuration(CmMotion.EDITOR_TIMECODE_HIDE_MS).setInterpolator(CmMotion.editorInterpolator(open)).start()
        } else {
            tc.animate().alpha(1f).setDuration(CmMotion.MOTION_EDITOR_CLOSE_MS).setInterpolator(CmMotion.editorInterpolator(open)).start()
        }
        // 分隔线随槽位淡出/恢复
        val sepTarget = if (open) 0f else 1f
        for (s in tb.separatorViews) {
            s.animate().cancel()
            s.animate().alpha(sepTarget).setDuration(duration).setInterpolator(CmMotion.editorInterpolator(open)).start()
        }
    }

    private fun restoreSlotsImmediate() {
        val tb = topBar ?: return
        for (v in tb.orderedSlotViews) {
            v.alpha = 1f
            v.scaleX = 1f
            v.translationX = 0f
            v.isEnabled = true
        }
        tb.timecodeLabel.alpha = 1f
        for (s in tb.separatorViews) s.alpha = 1f
    }

    private fun handleWheelValue(slot: TopParamSlot, value: Double, isAuto: Boolean) {
        val cam = state.cameraState
        when (slot) {
            TopParamSlot.ISO -> {
                cachedISO = value
                listener.onUiAction(UiAction.SetIso(value.roundToInt(), isAuto, final = false))
            }
            TopParamSlot.WB -> {
                if (wheel?.isWbTintMode == true) {
                    cachedTint = value
                    listener.onUiAction(UiAction.SetTint(value.roundToInt(), isAuto, final = false))
                } else {
                    cachedWB = value
                    listener.onUiAction(UiAction.SetWhiteBalance(value.roundToInt(), isAuto, final = false))
                }
            }
            TopParamSlot.LENS -> {
                cachedZoom = value.toFloat()
                rail?.mirrorLiveZoomFromPeer(value.toFloat())
                listener.onUiAction(UiAction.UpdateZoomTarget(value.toFloat()))
            }
            TopParamSlot.SHUTTER -> {
                if (cam.shutterDisplayMode == ShutterDisplayMode.ANGLE) {
                    cachedShutterAngle = value
                    listener.onUiAction(UiAction.SetShutterAngle(value.toFloat(), isAuto, final = false))
                } else {
                    listener.onUiAction(UiAction.SetShutterSpeedDen(value.roundToInt(), isAuto, final = false))
                }
            }
            TopParamSlot.FPS -> Unit
        }
    }

    private fun handleWheelCommit(slot: TopParamSlot, value: Double, isAuto: Boolean) {
        val cam = state.cameraState
        when (slot) {
            TopParamSlot.ISO -> {
                cachedISO = value
                listener.onUiAction(UiAction.SetIso(value.roundToInt(), isAuto, final = true))
            }
            TopParamSlot.WB -> {
                if (wheel?.isWbTintMode == true) {
                    cachedTint = value
                    listener.onUiAction(UiAction.SetTint(value.roundToInt(), isAuto, final = true))
                } else {
                    cachedWB = value
                    listener.onUiAction(UiAction.SetWhiteBalance(value.roundToInt(), isAuto, final = true))
                }
            }
            TopParamSlot.LENS -> {
                cachedZoom = value.toFloat()
                listener.onUiAction(UiAction.JumpToGlobalZoom(value.toFloat()))
            }
            TopParamSlot.SHUTTER -> {
                if (cam.shutterDisplayMode == ShutterDisplayMode.ANGLE) {
                    cachedShutterAngle = value
                    listener.onUiAction(UiAction.SetShutterAngle(value.toFloat(), isAuto, final = true))
                } else {
                    listener.onUiAction(UiAction.SetShutterSpeedDen(value.roundToInt(), isAuto, final = true))
                }
            }
            TopParamSlot.FPS -> Unit
        }
    }

    private fun handleWheelAuto(slot: TopParamSlot, isAuto: Boolean) {
        val cam = state.cameraState
        when (slot) {
            TopParamSlot.ISO -> {
                val v = if (cam.iso > 0) cam.iso else cachedISO.roundToInt()
                listener.onUiAction(UiAction.SetIso(v, isAuto, final = true))
            }
            TopParamSlot.WB -> {
                if (wheel?.isWbTintMode == true) {
                    listener.onUiAction(UiAction.SetTint(cam.tint, isAuto, final = true))
                } else {
                    val v = if (cam.whiteBalanceKelvin > 0) cam.whiteBalanceKelvin else cachedWB.roundToInt()
                    listener.onUiAction(UiAction.SetWhiteBalance(v, isAuto, final = true))
                }
            }
            TopParamSlot.SHUTTER -> {
                if (cam.shutterDisplayMode == ShutterDisplayMode.SPEED) {
                    listener.onUiAction(
                        UiAction.SetShutterSpeedDen(if (cam.shutterSpeedDen > 0) cam.shutterSpeedDen else 48, isAuto, final = true),
                    )
                } else {
                    val angle = if (cam.shutterAngle > 0.1f) cam.shutterAngle else cachedShutterAngle.toFloat()
                    listener.onUiAction(UiAction.SetShutterAngle(angle, isAuto, final = true))
                }
            }
            else -> Unit
        }
    }

    // =====================================================================
    // 视口手势（P1-9 / P1-13）
    // =====================================================================

    private fun handleViewportSingleTap(nx: Float, ny: Float) {
        if (bottomBar?.closePalette()==true) return
        // ① 空白点击先由浮层协调器消费（关闭参数编辑器/迷你配置等，不触发对焦）
        if (coordinator.dismissTop()) return
        // ② 纯净模式 → 退出纯净（不触发 TapFocus）
        if (cleanFeed) {
            toggleCleanFeed()
            return
        }
        requestFocusAt(nx, ny, false)
    }

    private fun focusPoint(nx: Float, ny: Float): Pair<Float,Float>? {
        if (!attached || hostStopped || coordinator.isAnyOpen || state.sessionState != SessionState.PREVIEWING) return null
        val viewport = gestureView ?: return null
        val stream = state.mediaStats
        val decoded = stream.videoWidth > 0 && stream.videoHeight > 0
        val w = if (decoded) stream.videoWidth else state.cameraState.videoWidth
        val h = if (decoded) stream.videoHeight else state.cameraState.videoHeight
        if (w <= 0 || h <= 0 || viewport.width <= 0 || viewport.height <= 0) return null
        // Clean gestures cover the whole display. Map into the actual SurfaceView
        // first, so black bars stay inert even when the image is zoomed in.
        val box = if (cleanFeed) ParamStripMetrics.fullPicture(viewport.width, viewport.height, pictureAspect) else null
        val vw = (box?.width() ?: viewport.width).toFloat()
        val vh = (box?.height() ?: viewport.height).toFloat()
        val px = (nx*viewport.width - (box?.left ?: 0))/vw
        val py = (ny*viewport.height - (box?.top ?: 0))/vh
        if (px !in 0f..1f || py !in 0f..1f) return null
        val uv = RenderMath.buildUvTransform(w.toFloat(), h.toFloat(), vw, vh, currentConfig())
        val x = .5f + uv[0]*(px-.5f) + uv[4]*(py-.5f) + uv[12]
        val y = .5f + uv[1]*(px-.5f) + uv[5]*(py-.5f) + uv[13]
        return if (x in 0f..1f && y in 0f..1f) x to y else null
    }

    private fun requestFocusAt(nx: Float, ny: Float, includeExposure: Boolean) {
        val (x,y) = focusPoint(nx,ny) ?: return
        val viewport = gestureView ?: return
        if (!cleanFeed) scopeOverlay?.showReticle(nx * viewport.width, ny * viewport.height)
        listener.onUiAction(if (includeExposure) UiAction.SingleShotAeAf(x, y) else UiAction.TapFocus(x, y))
    }

    private fun handleViewportDoubleTap(nx: Float, ny: Float) {
        if (coordinator.isAnyOpen) return
        val cfg = currentConfig()
        val next = if (cfg.zoomScale > 1.05f) {
            cfg.copy(zoomScale = 1f, panOffsetX = 0f, panOffsetY = 0f)
        } else {
            cfg.copy(
                zoomScale = 2f,
                panOffsetX = clampPan((nx - 0.5f) * 0.5f, 2f),
                panOffsetY = clampPan((ny - 0.5f) * 0.5f, 2f),
            )
        }
        applyRenderConfig(next)
    }

    private fun handleViewportLongPress(nx: Float, ny: Float) {
        if (coordinator.isAnyOpen) return
        requestFocusAt(nx, ny, !cleanFeed)
    }

    private fun clampPan(offset: Float, zoom: Float): Float {
        val maxOff = max(0f, 0.5f - 0.5f / max(1f, zoom))
        return offset.coerceIn(-maxOff, maxOff)
    }

    private fun currentConfig(): RenderConfig = localConfig

    private fun applyRenderConfig(cfg: RenderConfig) {
        val sanitized = cfg.sanitized()
        localConfig = sanitized
        listener.onUiAction(UiAction.UpdateRenderConfig(sanitized))
    }

    // =====================================================================
    // 纯净模式（P1-9：全屏 contain + HUD 淡出 + 不绘制辅助层 + 240/200ms 动画）
    // =====================================================================

    private fun updateCleanHud() {
        val hud = cleanHud ?: return
        val wasRecording = hud.showsClock
        if (state.sessionState != SessionState.PREVIEWING) gestureView?.cancelCleanFocus()
        hud.bind(state)
        if (wasRecording != hud.showsClock) {
            val lp = topBar?.telemetryBand?.layoutParams as? FrameLayout.LayoutParams
            positionCleanInfo(lp?.topMargin ?: 0)
        }
    }

    private fun positionCleanInfo(infoY: Int) {
        // Use the requested geometry, not the previous frame's bounds on rotation.
        topBar?.telemetryBand?.translationY = if (cleanFeed && cleanHud?.showsClock == true)
            (dp(42f) - infoY).coerceAtLeast(0).toFloat() else 0f
    }

    private fun toggleCleanFeed() {
        root?.cancelCleanShortcut()
        bottomBar?.closePalette(immediate=true)
        val entering = !cleanFeed
        if (entering) {
            // 进入前清空全部临时浮层（OverlayCoordinator.dismissAll）
            coordinator.dismissAll()
            // 若编辑器关闭动画仍在进行，直接结束并恢复槽位
            val oldEditor = editorAnimator
            editorAnimator = null
            oldEditor?.cancel()
            val oldFade = slotFadeAnimator
            slotFadeAnimator = null
            oldFade?.cancel()
            if (wheel?.isZoomInteracting == true) {
                listener.onUiAction(UiAction.EndZoomInteraction(cachedZoom))
            }
            wheel?.visibility = View.GONE
            restoreSlotsImmediate()
            topBar?.activeSlot = null
            stopConnectingTicker()
        }
        gestureView?.resetTapHistory()
        cleanFeed = entering
        gestureView?.canFocus = if (entering) { x, y -> focusPoint(x,y) != null } else null
        gestureView?.recordingHud = if (entering) cleanHud else null
        cleanHud?.visibility = if (entering) View.VISIBLE else View.INVISIBLE
        if (entering) {
            cleanHud?.showFirstHint()
            updateCleanHud()
        } else {
            cleanHud?.reset()
            topBar?.telemetryBand?.translationY = 0f
        }
        scopeOverlay?.applyCleanFeed(entering)
        listener.onUiAction(UiAction.SetCleanFeed(entering))
        relayout(animateWorkspace = true)
    }

    // A single interruptible transition owns picture, overlays, chrome and rail.
    // Start at the displayed geometry, even when a previous animation is reversed.
    private fun transitionWorkspace(W: Int, H: Int, m: ViewportMetrics, animate: Boolean) {
        val previous = workspaceAnimator
        workspaceAnimator = null
        previous?.cancel()
        val full = cleanFeed
        val showRail = !full && state.settings.rightRailExpanded
        val target = if (full) ParamStripMetrics.fullPicture(W,H,pictureAspect) else m.vpRect
        val tw = target.width().coerceAtLeast(1)
        val th = target.height().coerceAtLeast(1)
        val start = RectF(visiblePicture)
        val initialHud = hudAmount
        val initialRail = railAmount
        val finalHud = if (full) 0f else 1f
        val finalRail = if (showRail) 1f else 0f
        val moving = animate && !start.isEmpty && ValueAnimator.areAnimatorsEnabled()
        val tray = m.trayH > 0 || (rail?.let { it.width > it.height } == true && !showRail)
        val shift = if (tray) dp(20f) else dp(16f)
        // Keep one backing size across rail and clean-feed transitions. Android
        // 10+ composites the SurfaceView transform with the rest of the view tree.
        val buffer = ParamStripMetrics.fullPicture(W, H, pictureAspect)
        val bw = buffer.width().coerceAtLeast(1)
        val bh = buffer.height().coerceAtLeast(1)
        placeAt(surfaceView, buffer.left, buffer.top, bw, bh)
        surfaceView?.apply { pivotX = 0f; pivotY = 0f }
        if (full) placeAt(gestureView,0,0,W,H)
        else placeAt(gestureView,target.left,target.top,tw,th)
        val below = H - m.bottomBarH - m.trayH - target.bottom
        val extension = if (!full && below >= dp(144f)) min(below,dp(188f)) else 0
        scopeOverlay?.scopeGutter = extension
        scopeOverlay?.visibility = if (full) View.INVISIBLE else View.VISIBLE
        placeAt(scopeOverlay,target.left,target.top,tw,th+extension)
        val picture = listOfNotNull<View>(scopeOverlay,if (full) null else gestureView)
        for (view in picture) { view.pivotX = 0f; view.pivotY = 0f }
        val bars = listOfNotNull<View>(topBar,bottomBar,bottomBar?.audioMeter)
        if (!full) bars.forEach { it.visibility = View.VISIBLE }
        if (showRail) rail?.visibility = View.VISIBLE
        fun apply(t: Float) {
            val f = 1f - t
            hudAmount = initialHud*f + finalHud*t
            railAmount = initialRail*f + finalRail*t
            val dx = (start.left-target.left)*f
            val dy = (start.top-target.top)*f
            val sx = 1f + (start.width()/tw-1f)*f
            val sy = 1f + (start.height()/th-1f)*f
            visiblePicture.set(target.left+dx,target.top+dy,target.left+dx+tw*sx,target.top+dy+th*sy)
            surfaceView?.apply {
                translationX = visiblePicture.left - buffer.left
                translationY = visiblePicture.top - buffer.top
                scaleX = visiblePicture.width() / bw
                scaleY = visiblePicture.height() / bh
            }
            for (v in picture) {
                v.translationX = dx
                v.translationY = dy
                v.scaleX = sx
                v.scaleY = sy
            }
            if (full) gestureView?.apply { translationX=0f;translationY=0f;scaleX=1f;scaleY=1f }
            for (v in bars) v.alpha = hudAmount
            rail?.apply {
                alpha = railAmount
                translationX = if (tray) 0f else shift*(1f-railAmount)
                translationY = if (tray) shift*(1f-railAmount) else 0f
            }
        }
        fun finish() {
            apply(1f)
            if (full) bars.forEach { it.visibility = View.INVISIBLE }
            if (!showRail) rail?.visibility = View.INVISIBLE
        }
        if (!moving) { finish(); return }
        apply(0f)
        val anim = ValueAnimator.ofFloat(0f,1f)
        workspaceAnimator = anim
        anim.duration = if (initialHud == finalHud) CmMotion.MOTION_RAIL_MS else CmMotion.MOTION_CLEAN_VIEWPORT_MS
        anim.interpolator = CmMotion.cleanViewportInterpolator()
        anim.addUpdateListener { if (workspaceAnimator === anim) apply(it.animatedFraction) }
        anim.addListener(object: AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (workspaceAnimator !== anim) return
                workspaceAnimator = null
                finish()
            }
        })
        anim.start()
    }

    // =====================================================================
    // 底栏工具 + 迷你配置 / 引导面板（P1-10 / P1-11 / P2-2）
    // =====================================================================

    private fun onToolLongPress(tool: MonitorTool, anchorCenterX: Int) {
        miniConfigAnchorX = anchorCenterX
        when (tool) {
            MonitorTool.FRAME_GUIDE -> {
                coordinator.open(OverlayState.GuideConfig)
            }
            MonitorTool.FALSE_COLOR -> {
                // 伪色无配置项（避免空面板）
            }
            else -> {
                // P2-2：打开峰值/斑马配置面板即开启工具（从关到开触发渲染器 180ms 混合 + 220ms 径向揭示）
                val cfg = currentConfig()
                if (tool == MonitorTool.PEAKING && !cfg.peakingEnabled) {
                    applyRenderConfig(cfg.copy(peakingEnabled = true))
                } else if (tool == MonitorTool.ZEBRA && !cfg.zebraEnabled) {
                    applyRenderConfig(cfg.copy(zebraEnabled = true))
                }
                coordinator.open(OverlayState.MiniConfig(tool))
            }
        }
    }

    private fun handleToolTap(tool: MonitorTool) {
        val cfg = currentConfig()
        val next: RenderConfig = when (tool) {
            MonitorTool.PEAKING -> cfg.copy(peakingEnabled = !cfg.peakingEnabled)
            MonitorTool.ZEBRA -> cfg.copy(zebraEnabled = !cfg.zebraEnabled)
            MonitorTool.FALSE_COLOR -> cfg.copy(falseColorEnabled = !cfg.falseColorEnabled)
            MonitorTool.HISTOGRAM -> cfg.copy(
                scopeMode = if (cfg.scopeMode == ScopeMode.HISTOGRAM_LUMA || cfg.scopeMode == ScopeMode.HISTOGRAM_RGB) {
                    ScopeMode.OFF
                } else {
                    ScopeMode.HISTOGRAM_LUMA
                },
            )
            MonitorTool.WAVEFORM -> cfg.copy(
                scopeMode = if (cfg.scopeMode == ScopeMode.WAVEFORM_LUMA) ScopeMode.OFF else ScopeMode.WAVEFORM_LUMA,
            )
            // P1-10 短按：无任何帧辅助 → 仅三分线（画幅保持 NONE、十字/安全框不变）；已有任一帧辅助 → 全部关闭
            MonitorTool.FRAME_GUIDE -> {
                val anyGuide = cfg.frameGuideAspect != FrameGuideAspect.NONE || cfg.ruleOfThirdsEnabled ||
                    cfg.centerCrossEnabled || cfg.safeAreaEnabled
                if (!anyGuide) {
                    cfg.copy(ruleOfThirdsEnabled = true)
                } else {
                    cfg.copy(
                        frameGuideAspect = FrameGuideAspect.NONE,
                        ruleOfThirdsEnabled = false,
                        centerCrossEnabled = false,
                        safeAreaEnabled = false,
                    )
                }
            }
            MonitorTool.LUT -> {
                if (!cfg.lutEnabled) {
                    if (listLocalLuts().isEmpty()) {
                        showToast(L10n.string(activity, "toast.lut_not_loaded"), false)
                        return
                    }
                    if (state.cameraState.cameraLutEnabled) {
                        showToast(
                            String.format(Locale.US, L10n.string(activity, "toast.double_lut_warn"), state.cameraState.cameraLutName ?: "Camera"),
                            false,
                        )
                    }
                }
                cfg.copy(lutEnabled = !cfg.lutEnabled)
            }
            MonitorTool.TRANSFORM -> cfg.copy(mirrorHorizontal = !cfg.mirrorHorizontal)
        }
        applyRenderConfig(next)
    }

    private fun listLocalLuts(): List<File> = try {
        val dir = File(activity.filesDir, "LUTs")
        dir.listFiles()?.filter { it.isFile && it.name.endsWith(".cube", ignoreCase = true) }?.sortedBy { it.name.lowercase(Locale.ROOT) } ?: emptyList()
    } catch (_: Throwable) {
        emptyList()
    }

    /** 展示迷你配置条内容（不改变协调器状态；由 onOverlayTransition 调用）。 */
    private fun showMiniConfigView(tool: MonitorTool) {
        val bar = miniConfig ?: return
        val cfg = currentConfig()
        var widthDp = 290f
        var title: String
        var options: List<MiniOption>
        var extras: List<MiniOption> = emptyList()
        var onOption: (Int) -> Unit = {}
        var onExtra: (Int) -> Unit = {}

        when (tool) {
            MonitorTool.PEAKING -> {
                // P2-2：颜色 RED/GREEN/BLUE/WHITE + 单色底 + 强度 50/75/100%（peakingMix）+ 灵敏度
                widthDp = 440f
                title = L10n.string(activity, "tool.cfg.peaking_title")
                val colorIdx = cfg.peakingColor.ordinal
                options = listOf(
                    MiniOption(L10n.string(activity, "tool.cfg.color_red"), !cfg.peakingMonoBackground && colorIdx == 0),
                    MiniOption(L10n.string(activity, "tool.cfg.color_green"), !cfg.peakingMonoBackground && colorIdx == 1),
                    MiniOption(L10n.string(activity, "tool.cfg.color_blue"), !cfg.peakingMonoBackground && colorIdx == 2),
                    MiniOption(L10n.string(activity, "tool.cfg.color_white"), !cfg.peakingMonoBackground && colorIdx == 3),
                    MiniOption(L10n.string(activity, "tool.cfg.peaking_mono"), cfg.peakingMonoBackground),
                )
                extras = listOf(
                    MiniOption("50%", abs(cfg.peakingMix - 0.5f) < 0.05f),
                    MiniOption("75%", abs(cfg.peakingMix - 0.75f) < 0.05f),
                    MiniOption("100%", abs(cfg.peakingMix - 1.0f) < 0.05f),
                    MiniOption(L10n.string(activity, "x.sens_low"), cfg.peakingSensitivity == PeakingSensitivity.LOW),
                    MiniOption(L10n.string(activity, "x.sens_medium"), cfg.peakingSensitivity == PeakingSensitivity.MEDIUM),
                    MiniOption(L10n.string(activity, "x.sens_high"), cfg.peakingSensitivity == PeakingSensitivity.HIGH),
                )
                onOption = { idx ->
                    val cur = currentConfig()
                    val next = if (idx == 4) {
                        cur.copy(peakingEnabled = true, peakingMonoBackground = !cur.peakingMonoBackground)
                    } else {
                        cur.copy(peakingEnabled = true, peakingMonoBackground = false, peakingColor = PeakingColor.values()[idx.coerceIn(0, 3)])
                    }
                    applyRenderConfig(next)
                    showMiniConfigView(tool)
                }
                onExtra = { idx ->
                    val cur = currentConfig()
                    val next = when (idx) {
                        0 -> cur.copy(peakingEnabled = true, peakingMix = 0.5f)
                        1 -> cur.copy(peakingEnabled = true, peakingMix = 0.75f)
                        2 -> cur.copy(peakingEnabled = true, peakingMix = 1.0f)
                        3 -> cur.copy(peakingEnabled = true, peakingSensitivity = PeakingSensitivity.LOW)
                        4 -> cur.copy(peakingEnabled = true, peakingSensitivity = PeakingSensitivity.MEDIUM)
                        else -> cur.copy(peakingEnabled = true, peakingSensitivity = PeakingSensitivity.HIGH)
                    }
                    applyRenderConfig(next)
                    showMiniConfigView(tool)
                }
            }
            MonitorTool.ZEBRA -> {
                // P2-2：高阈值档 [0.70,0.80,0.85,0.90,0.95,1.00]；中/肤色阈值开关 + 档 [0.60..0.80]
                widthDp = 440f
                title = L10n.string(activity, "tool.cfg.zebra_title")
                val thresholds = floatArrayOf(0.70f, 0.80f, 0.85f, 0.90f, 0.95f, 1.00f)
                val labels = arrayOf("70%", "80%", "85%", "90%", "95%", "100%")
                var sel = 0
                var best = Float.MAX_VALUE
                for (i in thresholds.indices) {
                    val d = abs(cfg.zebraHighThreshold - thresholds[i])
                    if (d < best) { best = d; sel = i }
                }
                options = thresholds.indices.map { i -> MiniOption(labels[i], i == sel) }
                val mids = floatArrayOf(0.60f, 0.65f, 0.70f, 0.75f, 0.80f)
                val midLabels = arrayOf("60%", "65%", "70%", "75%", "80%")
                var midSel = 2
                var midBest = Float.MAX_VALUE
                for (i in mids.indices) {
                    val d = abs(cfg.zebraMidThreshold - mids[i])
                    if (d < midBest) { midBest = d; midSel = i }
                }
                extras = ArrayList<MiniOption>().apply {
                    add(MiniOption(L10n.string(activity, "x.zebra_mid"), cfg.zebraMidEnabled))
                    for (i in mids.indices) add(MiniOption(midLabels[i], cfg.zebraMidEnabled && i == midSel))
                }
                onOption = { idx ->
                    applyRenderConfig(currentConfig().copy(zebraEnabled = true, zebraHighThreshold = thresholds[idx.coerceIn(0, thresholds.size - 1)]))
                    showMiniConfigView(tool)
                }
                onExtra = { idx ->
                    val cur = currentConfig()
                    val next = if (idx == 0) {
                        cur.copy(zebraEnabled = true, zebraMidEnabled = !cur.zebraMidEnabled)
                    } else {
                        cur.copy(zebraEnabled = true, zebraMidEnabled = true, zebraMidThreshold = mids[(idx - 1).coerceIn(0, mids.size - 1)])
                    }
                    applyRenderConfig(next)
                    showMiniConfigView(tool)
                }
            }
            MonitorTool.HISTOGRAM -> {
                widthDp = 220f
                title = L10n.string(activity, "tool.cfg.hist_title")
                val rgb = cfg.scopeMode == ScopeMode.HISTOGRAM_RGB
                options = listOf(
                    MiniOption(L10n.string(activity, "tool.cfg.hist_luma"), !rgb),
                    MiniOption(L10n.string(activity, "tool.cfg.hist_rgb"), rgb),
                )
                onOption = { idx ->
                    applyRenderConfig(currentConfig().copy(scopeMode = if (idx == 1) ScopeMode.HISTOGRAM_RGB else ScopeMode.HISTOGRAM_LUMA))
                    coordinator.dismiss(OverlayKind.MINI_CONFIG)
                }
            }
            MonitorTool.WAVEFORM -> {
                widthDp = 260f
                title = L10n.string(activity, "x.wave_title")
                val on = cfg.scopeMode == ScopeMode.WAVEFORM_LUMA
                options = listOf(
                    MiniOption(L10n.string(activity, "tool.cfg.off"), !on),
                    MiniOption(L10n.string(activity, "scope.wave_ire"), on),
                )
                onOption = { idx ->
                    applyRenderConfig(currentConfig().copy(scopeMode = if (idx == 1) ScopeMode.WAVEFORM_LUMA else ScopeMode.OFF))
                    coordinator.dismiss(OverlayKind.MINI_CONFIG)
                }
            }
            MonitorTool.FRAME_GUIDE -> {
                // 长按走 GuideConfigPanel；此处仅兜底
                widthDp = 420f
                title = L10n.string(activity, "tool.cfg.frame_title")
                options = emptyList()
            }
            MonitorTool.TRANSFORM -> {
                widthDp = 320f
                title = L10n.string(activity, "tool.cfg.transform_title")
                options = listOf(
                    MiniOption(L10n.string(activity, "tool.cfg.mirror"), cfg.mirrorHorizontal),
                    MiniOption(L10n.string(activity, "tool.cfg.flip"), cfg.flipVertical),
                    MiniOption(L10n.string(activity, "tool.cfg.rot180"), cfg.rotation == VideoRotation.ROTATION_180),
                    MiniOption(L10n.string(activity, "tool.cfg.reset"), false),
                )
                onOption = { idx ->
                    val cur = currentConfig()
                    val next = when (idx) {
                        0 -> cur.copy(mirrorHorizontal = !cur.mirrorHorizontal)
                        1 -> cur.copy(flipVertical = !cur.flipVertical)
                        2 -> cur.copy(rotation = if (cur.rotation == VideoRotation.ROTATION_180) VideoRotation.ROTATION_0 else VideoRotation.ROTATION_180)
                        else -> cur.copy(mirrorHorizontal = false, flipVertical = false, rotation = VideoRotation.ROTATION_0, zoomScale = 1f, panOffsetX = 0f, panOffsetY = 0f)
                    }
                    applyRenderConfig(next)
                    coordinator.dismiss(OverlayKind.MINI_CONFIG)
                }
            }
            MonitorTool.LUT -> {
                val files = listLocalLuts()
                val opts = ArrayList<MiniOption>()
                opts.add(MiniOption(L10n.string(activity, "tool.cfg.lut_none"), !cfg.lutEnabled))
                for (f in files.take(4)) {
                    val name = f.nameWithoutExtension
                    opts.add(MiniOption(name, cfg.lutEnabled && name == currentLutName))
                }
                opts.add(MiniOption(L10n.string(activity, "x.lut_import"), false))
                options = opts
                widthDp = (options.size * 88f).coerceIn(280f, 420f)
                title = L10n.string(activity, "tool.cfg.lut_title")
                onOption = { idx ->
                    if (idx == 0) {
                        applyRenderConfig(currentConfig().copy(lutEnabled = false))
                        coordinator.dismiss(OverlayKind.MINI_CONFIG)
                    } else if (idx >= 1 && idx <= minOf(4, files.size)) {
                        val file = files[idx - 1]
                        if (state.cameraState.cameraLutEnabled) {
                            showToast(
                                String.format(Locale.US, L10n.string(activity, "toast.double_lut_warn"), state.cameraState.cameraLutName ?: "Camera"),
                                false,
                            )
                        }
                        currentLutName = file.nameWithoutExtension
                        listener.onUiAction(UiAction.ImportCubeLut(Uri.fromFile(file).toString(), file.name))
                        coordinator.dismiss(OverlayKind.MINI_CONFIG)
                    } else {
                        coordinator.dismiss(OverlayKind.MINI_CONFIG)
                        launchLutPicker()
                    }
                }
            }
            MonitorTool.FALSE_COLOR -> return
        }

        miniConfigWidthPx = (widthDp * density).roundToInt()
        bar.configure(title, options, extras, onOption, onExtra)
        val barH = bar.preferredHeightPx(extras.size)
        val barLp = bar.layoutParams as? FrameLayout.LayoutParams ?: FrameLayout.LayoutParams(miniConfigWidthPx, barH)
        barLp.width = miniConfigWidthPx
        barLp.height = barH
        bar.layoutParams = barLp
        bar.visibility = View.VISIBLE
        positionMiniConfig(root?.width ?: 0, root?.height ?: 0)
    }

    private fun positionMiniConfig(W: Int, H: Int) {
        val bar = miniConfig ?: return
        val barW = miniConfigWidthPx
        val barH = (bar.layoutParams?.height ?: bar.preferredHeightPx(1)).coerceAtLeast(1)
        val margin = dp(12f)
        val x = (miniConfigAnchorX - barW / 2).coerceIn(margin, max(margin, W - barW - margin))
        val y = min((currentMetrics?.topBarH ?: 0)+dp(6f),H-barH-margin)
        val side = currentMetrics?.dockWidth ?: 0
        val left = if (side > 0) (W - side - barW - dp(6f)).coerceAtLeast(dp(4f)) else x
        placeAt(bar, left, y.coerceAtLeast(0), barW, min(H, barH))
    }

    private fun launchLutPicker() {
        val ok = LutPickerBridge.launch(activity) { uri ->
            if (uri == null) return@launch
            val name = queryDisplayName(uri)
            currentLutName = name.substringBeforeLast('.').ifEmpty { name }
            listener.onUiAction(UiAction.ImportCubeLut(uri.toString(), name))
        }
        if (!ok) {
            showToast(L10n.string(activity, "x.lut_import_unavailable"), true)
        }
    }

    private fun queryDisplayName(uri: Uri): String {
        return try {
            activity.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) ?: uri.lastPathSegment ?: "lut.cube" else uri.lastPathSegment ?: "lut.cube"
            } ?: (uri.lastPathSegment ?: "lut.cube")
        } catch (_: Throwable) {
            uri.lastPathSegment ?: "lut.cube"
        }
    }

    // =====================================================================
    // short_tier_actions 标签 / 录制
    // =====================================================================

    private fun updateShortTierLabels(cam: CameraState) {
        btnShortClean?.let { tv ->
            val t = L10n.string(activity, "tool.clean")
            tv.setTextIfChanged(t)
            tv.contentDescription = t
        }
        btnShortFrontRear?.let { tv ->
            val t = L10n.string(activity, "lens.switch_front_rear")
            tv.setTextIfChanged(t)
            tv.contentDescription = t
        }
        btnShortRecord?.let { tv ->
            val t = L10n.string(activity, if (cam.isRecording) "x.rec.stop" else "x.rec.start")
            tv.setTextIfChanged(t)
            tv.contentDescription = t
            tv.setTextColor(if (cam.isRecording) CmTheme.RECORD_RED else CmTheme.TEXT_PRIMARY)
        }
    }

    private fun handleRecordTap() {
        if (cleanFeed || hudAmount < .95f) return
        val cam = state.cameraState
        if (com.dsh.cinemonitor.BuildConfig.DEBUG) {
            android.util.Log.i("CineMonitorInput", "record tap recording=${cam.isRecording} safetyLock=${state.settings.recordSafetyLock} shortTier=${currentMetrics?.compactRail}")
        }
        if (cam.isRecording && state.settings.recordSafetyLock) {
            showToast(L10n.string(activity, "toast.rec_hold_hint"), false)
            return
        }
        if (cam.isRecording) listener.onUiAction(UiAction.StopRecording)
        else listener.onUiAction(UiAction.StartRecording(dimScreen = true))
    }

    private fun handleRecordHold() {
        if (cleanFeed || hudAmount < .95f) return
        val cam = state.cameraState
        val stop = cam.isRecording && state.settings.recordSafetyLock
        if (com.dsh.cinemonitor.BuildConfig.DEBUG) {
            android.util.Log.i("CineMonitorInput", "record hold recording=${cam.isRecording} safetyLock=${state.settings.recordSafetyLock} -> ${if (stop) "StopRecording" else "noop"}")
        }
        if (stop) {
            listener.onUiAction(UiAction.StopRecording)
        }
    }

    // =====================================================================
    // MonitorUi 其余回调
    // =====================================================================

    override fun showToast(message: String, isError: Boolean) {
        if (message.isEmpty()) return
        if (isError) lastErrorToast = message
        if (coordinator.current == OverlayState.Diagnostics) diagnostics?.showToast(message, isError)
        val tv = toastBanner ?: return
        tv.text = message
        tv.contentDescription = message
        tv.background = roundedBox(if (isError) CmTheme.RECORD_RED else CmTheme.SURFACE_HIGHLIGHT, radiusPx = CmTheme.dp(activity, 3f))
        tv.setTextColor(if (isError) CmTheme.TEXT_PRIMARY else CmTheme.TEXT_PRIMARY)
        tv.animate().cancel()
        tv.alpha = 1f
        tv.visibility = View.VISIBLE
        lastToastHide?.let { handler.removeCallbacks(it) }
        val hide = Runnable {
            tv.animate().alpha(0f).setDuration(220).withEndAction {
                if (tv.alpha < 0.05f) tv.visibility = View.GONE
            }.start()
        }
        lastToastHide = hide
        handler.postDelayed(hide, 2400L)
    }

    override fun showPinPrompt(host: String, port: Int, deviceName: String?, errorMessage: String?) {
        pinHost = host
        pinPort = port
        pinDevice = deviceName
        pinError = errorMessage
        pendingHost = host
        pendingPort = port
        pendingDeviceName = deviceName
        if (coordinator.current is OverlayState.ConnectionSheet && coordinator.isPinVisible) {
            ensureSheetVisible()
            connectionSheet?.presentPinPrompt(host, port, deviceName, errorMessage)
        } else {
            coordinator.open(OverlayState.ConnectionSheet(pinVisible = true))
        }
        schedulePinWatch()
    }

    override fun notifyPinAuthFailed(message: String?) {
        val msg = message?.takeIf { it.isNotBlank() } ?: L10n.string(activity, "conn.pin_invalid")
        pinError = msg
        if (!coordinator.isPinVisible || coordinator.current !is OverlayState.ConnectionSheet) {
            coordinator.open(OverlayState.ConnectionSheet(pinVisible = true))
        }
        ensureSheetVisible()
        connectionSheet?.notifyPinAuthFailed(msg)
        schedulePinWatch()
    }

    override fun notifyConnectionFailed(reason: String, host: String, port: Int, deviceName: String?) {
        pendingHost = host
        pendingPort = port
        pendingDeviceName = deviceName
        pinError = null
        suppressPinCancelOnce = true
        if (coordinator.current !is OverlayState.ConnectionSheet || coordinator.isPinVisible) {
            coordinator.open(OverlayState.ConnectionSheet(pinVisible = false))
        }
        suppressPinCancelOnce = false
        ensureSheetVisible()
        connectionSheet?.showError(reason, host, port, deviceName)
        showToast(String.format(Locale.US, L10n.string(activity, "toast.conn_failed"), reason.ifBlank { "--" }), true)
    }

    override fun notifyParameterWriteFailed(reason: String) {
        showToast(String.format(Locale.US, L10n.string(activity, "toast.param_write_failed"), reason.ifBlank { "--" }), true)
    }

    override fun notifyParameterWriteFailed(info: WriteFailureInfo) {
        val paramName = paramLabel(info.paramKey)
        val targetText = info.targetValue?.let { formatWriteValue(it, info.paramKey) } ?: "--"
        val rangeMinText = info.rangeMin?.let { formatWriteValue(it, info.paramKey) } ?: "--"
        val rangeMaxText = info.rangeMax?.let { formatWriteValue(it, info.paramKey) } ?: "--"
        val msg: String = when (info.errorCode) {
            WriteErrorCode.OUT_OF_RANGE, WriteErrorCode.INVALID_VALUE -> String.format(
                Locale.US,
                L10n.string(activity, "toast.param_write_failed_range"),
                paramName,
                targetText,
                rangeMinText,
                rangeMaxText,
            )
            WriteErrorCode.READ_ONLY -> String.format(
                Locale.US,
                L10n.string(activity, "toast.param_write_failed_readonly"),
                paramName,
            )
            WriteErrorCode.TIMEOUT -> if (info.paramKey == "focus")
                L10n.string(activity, "toast.focus_unconfirmed") else String.format(
                Locale.US,
                L10n.string(activity, "toast.param_write_failed_timeout"),
                paramName,
                targetText,
            )
            else -> String.format(
                Locale.US,
                L10n.string(activity, "toast.param_write_failed"),
                info.reason.ifBlank { "--" },
            )
        }
        showToast(msg, true)
        if (info.paramKey == "focus") return
        // 已打开的参数编辑器回滚到最近相机确认值（P1-14；不改会话状态，不触发写回调）
        if (coordinator.current is OverlayState.ParamEditor) {
            wheel?.rollbackToConfirmed()
            wheelSyncPending = true
        }
        if (coordinator.current == OverlayState.CameraExtras) {
            val cam = state.cameraState
            val connected = isConnected(state.sessionState)
            cameraExtras?.bind(cam, connected, state.readOnlyProps)
            // 写失败回滚后即使相机状态对象未变化也要强制重绘高亮，确保回到相机确认值。
            cameraExtras?.refreshLanguage()
            lastExtraBindCam = cam
            lastExtraBindConnected = connected
            lastExtraBindReadOnly = state.readOnlyProps
        }
    }

    private fun paramLabel(key: String): String = when (key) {
        "iso" -> L10n.string(activity, "param.iso")
        "wb" -> L10n.string(activity, "param.wb")
        "tint" -> L10n.string(activity, "param.tint")
        "shutter" -> L10n.string(activity, "param.shutter")
        "focus" -> L10n.string(activity, "param.focus")
        "ev" -> L10n.string(activity, "param.ev")
        "stabilization" -> L10n.string(activity, "param.stabilization")
        "aperture" -> L10n.string(activity, "param.aperture")
        "light" -> L10n.string(activity, "param.light")
        "ae_pref" -> L10n.string(activity, "param.ae_pref")
        else -> key
    }

    private fun formatWriteValue(v: Double, paramKey: String? = null): String {
        val r = v.roundToInt()
        if (abs(v - r) < 0.05) {
            when (paramKey) {
                "stabilization" -> return when (r) {
                    1 -> L10n.string(activity, "cam.stab.level1")
                    2 -> L10n.string(activity, "cam.stab.level2")
                    else -> String.format(Locale.US, L10n.string(activity, "cam.stab.level_unknown"), r)
                }
                "ae_pref" -> return when (r) {
                    1 -> L10n.string(activity, "cam.ae.speed")
                    2 -> L10n.string(activity, "cam.ae.balanced")
                    3 -> L10n.string(activity, "cam.ae.quality")
                    else -> String.format(Locale.US, L10n.string(activity, "cam.ae.unknown"), r)
                }
            }
        }
        if (paramKey == "aperture") return String.format(Locale.US, "f/%.2f", v)
        return if (abs(v - r) < 0.05) r.toString() else String.format(Locale.US, "%.2f", v)
    }

    override fun notifyPreviewSwitchCompleted(profile: PreviewProfile, success: Boolean, reason: String?) {
        if (!success) {
            showToast(
                String.format(Locale.US, L10n.string(activity, "toast.preview_switch_failed"), reason?.takeIf { it.isNotBlank() } ?: "--"),
                true,
            )
        } else if (coordinator.current == OverlayState.QuickSettings) {
            quickSettings?.bind(state)
        }
    }

    override fun updateHistogram(bins: IntArray) {
        if (!cleanFeed) scopeOverlay?.updateHistogramBins(bins)
    }

    override fun updateWaveform(grid: IntArray) {
        if (!cleanFeed) scopeOverlay?.updateWaveformGrid(grid)
    }

    override fun release() {
        root?.cancelCleanShortcut()
        root?.canEnterClean = null
        root?.enterClean = null
        gestureView?.canFocus = null
        gestureView?.recordingHud = null
        cleanHud?.reset()
        cleanHud?.onCommand = null
        attached = false
        handler.removeCallbacksAndMessages(null)
        lastToastHide = null
        val oldWorkspace = workspaceAnimator
        workspaceAnimator = null
        oldWorkspace?.cancel()
        editorAnimator?.cancel()
        slotFadeAnimator?.cancel()
        handler.removeCallbacks(pinWatchRunnable)
        editorAnimator = null
        slotFadeAnimator = null
        if (coordinator.current == OverlayState.Diagnostics) diagnostics?.onHidden()
        try {
            if (surface != null) listener.onVideoSurfaceChanged(null, 0, 0)
        } catch (_: Throwable) {
            // 忽略
        }
        surface = null
        lastNotifiedSurface = null
    }

    companion object {
        /** 允许静态检查/调试查询布局基准（dp）。 */
        const val TOP_BAR_HEIGHT_DP = ParamStripMetrics.TOP_BAR_NORMAL_H
        const val BOTTOM_BAR_HEIGHT_DP = ParamStripMetrics.BOTTOM_BAR_NORMAL_H
        const val RIGHT_RAIL_WIDTH_DP = 88f
        const val QUICK_SETTINGS_WIDTH_DP = 368f
        const val QUICK_SETTINGS_HEIGHT_DP = 454f
    }
}

/**
 * 连接/重连卡片与失败横幅的目标解析（纯逻辑，可单测）：
 * 优先当前连接目标（[MonitorUiState.connectionTargetHost]），其次本次 UI 选择的 pending 目标，最后最近连接记录。
 * 三者保持同一来源（host/port/deviceName），避免已连接后重连时 host 取 lastCamera、port 回落默认 2222 的不一致。
 */
internal object ConnectionCardTarget {
    fun resolve(
        s: MonitorUiState,
        pendingHost: String?,
        pendingPort: Int,
        pendingDeviceName: String?,
    ): Triple<String, Int, String?> {
        val lc = s.settings.lastCamera
        val targetHostSet = !s.connectionTargetHost.isNullOrBlank()
        val pendingHostSet = !pendingHost.isNullOrBlank()
        val host = s.connectionTargetHost?.takeIf { it.isNotBlank() }
            ?: pendingHost?.takeIf { it.isNotBlank() }
            ?: lc?.host?.takeIf { it.isNotBlank() }
            ?: ""
        val port = when {
            targetHostSet && s.connectionTargetPort > 0 -> s.connectionTargetPort
            pendingHostSet && pendingPort > 0 -> pendingPort
            lc != null && lc.port > 0 -> lc.port
            s.connectionTargetPort > 0 -> s.connectionTargetPort
            else -> CameraDiscovery.DEFAULT_PORT
        }
        val dev = s.connectionTargetDeviceName?.takeIf { it.isNotBlank() }
            ?: pendingDeviceName?.takeIf { it.isNotBlank() }
            ?: lc?.deviceName?.takeIf { it.isNotBlank() }
        return Triple(host, port, dev)
    }
}
