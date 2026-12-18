package com.dsh.cinemonitor.ui

import com.dsh.cinemonitor.R

import android.app.Activity
import android.content.Context
import android.graphics.Rect
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import com.dsh.cinemonitor.protocol.CameraState
import com.dsh.cinemonitor.protocol.PreviewProfile
import com.dsh.cinemonitor.protocol.SessionState
import com.dsh.cinemonitor.protocol.ShutterDisplayMode
import com.dsh.cinemonitor.protocol.ShootingFrameRateOption
import com.dsh.cinemonitor.render.FrameGuideAspect
import com.dsh.cinemonitor.render.PeakingColor
import com.dsh.cinemonitor.render.PeakingSensitivity
import com.dsh.cinemonitor.render.RenderConfig
import com.dsh.cinemonitor.render.ScopeMode
import com.dsh.cinemonitor.render.VideoRotation
import com.dsh.cinemonitor.settings.AppLanguage
import com.dsh.cinemonitor.settings.PinStore
import com.dsh.cinemonitor.settings.SettingsModule
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 真实监看界面实现（替换脚手架 [StubMonitorUi]；由 [UiModule.create] 返回）。
 *
 * 对齐 iPad 版 v0.4.4 `CMMonitorViewController` + 12 个自绘组件，全部为 Android View / 自定义 View（无 Compose/Material）：
 * - 视口几何（1000×600dp 基准）：顶栏 104dp + 底栏 104dp → 中部 392dp；16:9 画面 696×392dp 居中；
 *   右轨 88dp 展开时按 iPad `viewDidLayoutSubviews` 算法仍为 696×392dp 居中（左移 44dp）；纯净模式隐藏 HUD。
 * - 状态单向流入：[MonitorUi.render] 是唯一状态入口；所有交互经 [MonitorUi.Listener.onUiAction] 发往 App 层。
 * - 主线程约束：全部方法均应在主线程调用（与契约一致）。
 */
class MonitorUiImpl(
    private val activity: Activity,
    private val listener: MonitorUi.Listener,
) : MonitorUi {

    private val density = activity.resources.displayMetrics.density
    private val handler = Handler(Looper.getMainLooper())

    // 视图引用
    private var root: MonitorRootLayout? = null
    private var surfaceView: SurfaceView? = null
    private var gestureView: ViewportGestureView? = null
    private var scopeOverlay: ScopeOverlayView? = null
    private var topBar: TopBarView? = null
    private var wheel: ParameterWheelView? = null
    private var rail: RightControlRailView? = null
    private var bottomBar: BottomToolbarView? = null
    private var miniConfig: ToolMiniConfigBar? = null
    private var quickSettings: QuickSettingsPanel? = null
    private var toastBanner: TextView? = null
    private var connectionSheet: ConnectionSheetView? = null
    private var diagnostics: DiagnosticsView? = null

    // 状态
    private var state: MonitorUiState = MonitorUiState()
    private var localConfig: RenderConfig = RenderConfig.DEFAULT
    private var attached = false
    private var lastLanguage: AppLanguage? = null
    private var appliedBrightness = Float.NaN
    private var initialAutoSheetDone = false

    // 浮层
    private var cleanFeed = false
    private var wheelOpenSlot: TopParamSlot? = null
    private var quickSettingsOpen = false
    private var diagnosticsOpen = false
    private var sheetOpen = false
    private var miniConfigTool: MonitorTool? = null
    private var miniConfigAnchorX = 0
    private var miniConfigWidthPx = 0
    private var lastRailExpanded = false
    private var lastToastHide: Runnable? = null

    // 参数缓存（对齐 iPad CMMonitorViewController cached*）
    private var isLensLocked = false
    private var cachedZoom = 1f
    private var cachedISO = 800.0
    private var cachedWB = 5600.0
    private var cachedShutterAngle = 180.0
    private var pinchStartScale = 1f
    private var currentLutName: String? = null
    private var lastCameraState: CameraState? = null
    private var lastConnected = false
    private var prevSessionState: SessionState = SessionState.IDLE
    private var pendingHost: String? = null
    private var pendingPort: Int = 2222
    private var pendingDeviceName: String? = null
    private var lastErrorToast: String? = null

    // Surface 通知
    private var surface: Surface? = null
    private var surfaceW = 0
    private var surfaceH = 0
    private var lastNotifiedSurface: Surface? = null
    private var lastSurfaceW = -1
    private var lastSurfaceH = -1

    // 视口几何缓存（px），避免重复设置 LayoutParams 造成布局抖动
    private val lastViewport = Rect(-1, -1, -1, -1)
    private var lastRootW = -1
    private var lastRootH = -1

    private val pinStore: PinStore? by lazy {
        try {
            SettingsModule.createPinStore(activity.applicationContext)
        } catch (_: Throwable) {
            null
        }
    }

    // =====================================================================
    // MonitorUi 生命周期
    // =====================================================================

    override fun attach() {
        if (attached) return
        L10n.bind(activity)
        try {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } catch (_: Throwable) {
            // 忽略
        }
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
        miniConfig = r.findViewById(R.id.tool_mini_config)
        quickSettings = r.findViewById(R.id.quick_settings_panel)
        toastBanner = r.findViewById(R.id.toast_banner)
        connectionSheet = r.findViewById(R.id.connection_sheet)
        diagnostics = r.findViewById(R.id.diagnostics_view)

        setupSurface()
        setupListeners()

        r.backHandler = { handleBack() }
        r.addOnLayoutChangeListener { _, l, t, rr, bb, ol, ot, or, ob ->
            if (rr - l != or - ol || bb - t != ob - ot) relayout()
        }
        r.post { relayout() }
        attached = true
    }

    private fun setupSurface() {
        val sv = surfaceView ?: return
        sv.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                surface = holder.surface
                surfaceW = sv.width
                surfaceH = sv.height
                notifySurface(true)
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                surface = holder.surface
                surfaceW = width
                surfaceH = height
                notifySurface(true)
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
        if (!force && s === lastNotifiedSurface && surfaceW == lastSurfaceW && surfaceH == lastSurfaceH) return
        lastNotifiedSurface = s
        lastSurfaceW = surfaceW
        lastSurfaceH = surfaceH
        listener.onVideoSurfaceChanged(s, surfaceW, surfaceH)
    }

    private fun setupListeners() {
        topBar?.listener = object : TopBarView.Listener {
            override fun onTopParamSlotClick(slot: TopParamSlot) = onParamSlotClick(slot)
            override fun onTopConnectClick() = openConnectionSheet()
            override fun onTopSettingsClick() { if (quickSettingsOpen) closeQuickSettings() else openQuickSettings() }
        }

        wheel?.listener = object : ParameterWheelView.Listener {
            override fun onWheelValue(slot: TopParamSlot, value: Double, label: String, isAuto: Boolean) =
                handleWheelValue(slot, value, isAuto)

            override fun onWheelAuto(slot: TopParamSlot, isAuto: Boolean) = handleWheelAuto(slot, isAuto)

            override fun onWheelDismiss() = dismissWheel()

            override fun onWheelSelectLens(cameraId: String, lockLens: Boolean) {
                isLensLocked = lockLens
                listener.onUiAction(UiAction.SelectPhysicalLens(cameraId, lockLens))
            }

            override fun onWheelEnableAutoLens() {
                isLensLocked = false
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
                listener.onUiAction(UiAction.SetShutterSpeedDen(den, isAuto))
            }

            override fun onWheelSelectShutterAngle(angle: Float, isAuto: Boolean) {
                cachedShutterAngle = angle.toDouble()
                listener.onUiAction(UiAction.SetShutterAngle(angle, isAuto))
            }
        }

        rail?.listener = object : RightControlRailView.Listener {
            override fun onRailRecordTap() = handleRecordTap()
            override fun onRailRecordHold() = handleRecordHold()
            override fun onRailToggleFrontRear() = listener.onUiAction(UiAction.ToggleFrontRearCamera)
            override fun onRailBeginZoom() = listener.onUiAction(UiAction.BeginZoomInteraction)
            override fun onRailUpdateZoomTarget(globalZoom: Float) {
                cachedZoom = globalZoom
                listener.onUiAction(UiAction.UpdateZoomTarget(globalZoom))
            }

            override fun onRailEndZoom(finalZoom: Float) {
                cachedZoom = finalZoom
                listener.onUiAction(UiAction.EndZoomInteraction(finalZoom))
            }

            override fun onRailJumpToZoom(globalZoom: Float) {
                cachedZoom = globalZoom
                isLensLocked = false
                listener.onUiAction(UiAction.JumpToGlobalZoom(globalZoom))
            }

            override fun onRailFocusChanged(focusValue: Float) = listener.onUiAction(UiAction.SetFocus(focusValue, false))
            override fun onRailToggleAutoFocus(autoFocus: Boolean) =
                listener.onUiAction(UiAction.SetFocus(state.cameraState.focusValue, autoFocus))

            override fun onRailCleanTap() = toggleCleanFeed()
        }

        bottomBar?.listener = object : BottomToolbarView.Listener {
            override fun onToolTap(tool: MonitorTool) = handleToolTap(tool)
            override fun onToolLongPress(tool: MonitorTool, anchorCenterX: Int) = showMiniConfig(tool, anchorCenterX)
            override fun onAudioMeterTap() = listener.onUiAction(UiAction.SetAudioMuted(!state.settings.audioMuted))
            override fun onCleanTap() = toggleCleanFeed()
            override fun onRailTap() = listener.onUiAction(UiAction.SetRightRailExpanded(!state.settings.rightRailExpanded))
            override fun onRecordTap() = handleRecordTap()
            override fun onRecordHold() = handleRecordHold()
        }

        quickSettings?.listener = object : QuickSettingsPanel.Listener {
            override fun onProfileSelected(profile: PreviewProfile) = listener.onUiAction(UiAction.SelectPreviewProfile(profile))
            override fun onVolumeChanged(volume: Float) = listener.onUiAction(UiAction.SetMonitorVolume(volume))
            override fun onBrightnessChanged(value: Float) {
                applyBrightness(value)
                appliedBrightness = value
                listener.onUiAction(UiAction.SetScreenBrightness(value))
            }

            override fun onSafetyLockChanged(enabled: Boolean) = listener.onUiAction(UiAction.SetRecordSafetyLock(enabled))
            override fun onAutoConnectChanged(enabled: Boolean) = listener.onUiAction(UiAction.SetAutoConnect(enabled))
            override fun onLanguageSelected(language: AppLanguage) = listener.onUiAction(UiAction.SetLanguage(language))
            override fun onOpenDiagnostics() {
                closeQuickSettings()
                openDiagnostics()
            }

            override fun onResetAssist() {
                listener.onUiAction(UiAction.ResetAssistTools)
                closeQuickSettings()
            }
        }

        connectionSheet?.listener = object : ConnectionSheetView.Listener {
            override fun onConnRefresh() = listener.onUiAction(UiAction.RequestRefreshDiscovery)
            override fun onConnClose() = closeConnectionSheet()
            override fun onConnConnectCamera(camera: com.dsh.cinemonitor.protocol.DiscoveredCamera) {
                pendingHost = camera.host
                pendingPort = camera.port
                pendingDeviceName = camera.displayName
                lastErrorToast = null
                listener.onUiAction(UiAction.Connect(camera, null))
            }

            override fun onConnConnectManual(host: String, port: Int, deviceName: String?, pin: String?) {
                pendingHost = host
                pendingPort = port
                pendingDeviceName = deviceName
                lastErrorToast = null
                listener.onUiAction(UiAction.ConnectManual(host, port, deviceName, pin))
            }

            override fun onConnForgetPin(host: String, port: Int, deviceName: String?) =
                listener.onUiAction(UiAction.ForgetPin(host, port, deviceName))

            override fun onConnIsHostPaired(host: String): Boolean = try {
                pinStore?.hasPin(host) == true
            } catch (_: Throwable) {
                false
            }
        }

        diagnostics?.apply {
            onCopy = { listener.onUiAction(UiAction.CopyDiagnosticsReport) }
            onExport = { listener.onUiAction(UiAction.ExportDiagnosticsReport) }
            onClear = { listener.onUiAction(UiAction.ClearDiagnosticsLogs) }
            onClose = { closeDiagnostics() }
            onTick = { listener.onUiAction(UiAction.RefreshDiagnostics) }
        }

        gestureView?.callback = object : ViewportGestureView.Callback {
            override fun onViewportSingleTap(nx: Float, ny: Float) = handleViewportSingleTap(nx, ny)
            override fun onViewportDoubleTap(nx: Float, ny: Float) = handleViewportDoubleTap(nx, ny)
            override fun onViewportLongPress(nx: Float, ny: Float) = handleViewportLongPress(nx, ny)
            override fun onViewportPinchBegin() {
                pinchStartScale = localConfig.zoomScale
            }

            override fun onViewportPinch(scale: Float) {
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
                val cfg = localConfig
                if (cfg.zoomScale < 1.08f) {
                    if (cfg.zoomScale != 1f || cfg.panOffsetX != 0f || cfg.panOffsetY != 0f) {
                        applyRenderConfig(cfg.copy(zoomScale = 1f, panOffsetX = 0f, panOffsetY = 0f))
                    }
                }
            }

            override fun onViewportPanBegin() = Unit

            override fun onViewportPan(dxPx: Float, dyPx: Float) {
                val cfg = localConfig
                if (cfg.zoomScale <= 1.05f) return
                val vw = max(1f, scopeOverlay?.width?.toFloat() ?: 1f)
                val vh = max(1f, scopeOverlay?.height?.toFloat() ?: 1f)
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

    override fun render(state: MonitorUiState) {
        if (!attached) return
        this.state = state
        val cam = state.cameraState
        val camChanged = lastCameraState != cam
        lastCameraState = cam

        // 1. 语言（实时切换，无需重建 Activity）
        val langChanged = L10n.setLanguage(activity, state.settings.language)
        if (langChanged || lastLanguage == null) {
            lastLanguage = state.settings.language
            refreshAllLanguage()
        }

        // 2. 屏幕亮度（-1 跟随系统）
        applyBrightness(state.settings.screenBrightness)

        // 3. 连接成功（状态跃迁到 CONNECTED/PREVIEWING）时自动关闭连接页 / PIN 弹窗；
        //    已连接后用户再次打开连接页切换相机时不被 1Hz 快照误关。
        val nowConnected = isConnected(state.sessionState)
        if (nowConnected && !lastConnected) {
            if (connectionSheet?.isPinPromptVisible == true) connectionSheet?.dismissPinPrompt()
            if (sheetOpen) {
                sheetOpen = false
                connectionSheet?.clearError()
                connectionSheet?.visibility = View.GONE
            }
        }
        lastConnected = nowConnected

        // 3b. 连接失败（CONNECTING/AUTH/... → DISCONNECTED/ERROR，且非自动重连）：连接页显示错误横幅（重试 / 重新配对）。
        //     协议层 TCP 失败以 onError + DISCONNECTED 上报时 App 不会回调 notifyConnectionFailed，界面层据此兜底。
        val prev = prevSessionState
        prevSessionState = state.sessionState
        val connectingNow = state.sessionState == SessionState.CONNECTING ||
            state.sessionState == SessionState.AUTHENTICATING || state.sessionState == SessionState.NEGOTIATING
        val connectingBefore = prev == SessionState.CONNECTING ||
            prev == SessionState.AUTHENTICATING || prev == SessionState.NEGOTIATING
        if (connectingBefore && !connectingNow && !nowConnected && state.sessionState != SessionState.RECONNECTING) {
            if (sheetOpen && connectionSheet?.isErrorBannerVisible != true) {
                val reason = lastErrorToast ?: state.sessionDetail ?: "连接失败"
                val host = pendingHost ?: state.settings.lastCamera?.host ?: ""
                val port = if (pendingHost != null) pendingPort else (state.settings.lastCamera?.port ?: 2222)
                val dev = pendingDeviceName ?: state.settings.lastCamera?.deviceName
                connectionSheet?.showError(reason, host, port, dev)
            }
        }

        // 4. 首次进入：无自动连接目标时展示连接页（对齐 iPad 启动即扫描局域网）
        if (!initialAutoSheetDone) {
            initialAutoSheetDone = true
            val willAutoConnect = state.settings.autoConnect && state.settings.lastCamera != null
            if (!willAutoConnect && !sheetOpen && !diagnosticsOpen) openConnectionSheet()
        }

        // 5. 参数缓存
        if (cam.iso > 0) cachedISO = cam.iso.toDouble()
        if (cam.whiteBalanceKelvin > 0) cachedWB = cam.whiteBalanceKelvin.toDouble()
        if (cam.shutterDisplayMode == ShutterDisplayMode.ANGLE && cam.shutterAngle > 0.1f) {
            cachedShutterAngle = cam.shutterAngle.toDouble()
        } else if (cam.shutterSpeedDen > 0 && cam.frameRate > 0.1) {
            cachedShutterAngle = cam.frameRate / cam.shutterSpeedDen * 360.0
        }
        if (cam.zoomFactor > 0.1f) cachedZoom = cam.zoomFactor
        if (!gestureViewActive()) localConfig = state.renderConfig

        // 6. 右侧轨展开状态 / 视口几何
        val railExpanded = state.settings.rightRailExpanded && !cleanFeed
        if (railExpanded != lastRailExpanded) {
            lastRailExpanded = railExpanded
            rail?.visibility = if (railExpanded) View.VISIBLE else View.GONE
            relayout()
        }
        bottomBar?.rightRailExpanded = state.settings.rightRailExpanded

        // 7. HUD
        topBar?.bind(state)
        bottomBar?.apply {
            isRecording = cam.isRecording
            recordSafetyLockEnabled = state.settings.recordSafetyLock
            audioMuted = state.settings.audioMuted
            syncWithRenderConfig(state.renderConfig)
            updateAudioLevels(state.audioLevels)
        }
        rail?.apply {
            isRecording = cam.isRecording
            recordSafetyLockEnabled = state.settings.recordSafetyLock
            if (camChanged) syncWithCameraState(cam)
        }

        // 8. 视口叠加层
        val switching = state.isSwitchingPreviewProfile
        val waiting = when (state.sessionState) {
            SessionState.IDLE, SessionState.DISCONNECTED, SessionState.ERROR -> 1
            SessionState.CONNECTING, SessionState.AUTHENTICATING, SessionState.NEGOTIATING -> 2
            else -> 0
        }
        val frozen = state.sessionState == SessionState.RECONNECTING
        val overlayCfg = if (gestureViewActive()) localConfig else state.renderConfig
        scopeOverlay?.applyState(overlayCfg, switching, frozen, waiting, state.sessionDetail)

        // 9. 参数滚轮同步
        if (camChanged && wheelOpenSlot == TopParamSlot.LENS && wheel?.visibility == View.VISIBLE) {
            wheel?.syncLensStateFromCamera(cam, isLensLocked)
        }

        // 10. 面板
        if (quickSettingsOpen) quickSettings?.bind(state)
        if (sheetOpen) {
            connectionSheet?.updateCameras(state.discoveredCameras, state.settings.lastCamera?.host, state.settings.lastCamera?.port ?: -1)
            connectionSheet?.updateDiag(state.localWifiIp)
            connectionSheet?.prefillManual(state.settings.lastCamera?.host, state.settings.lastCamera?.port ?: 2222)
        }
        if (diagnosticsOpen) diagnostics?.bind(state)
    }

    private fun gestureViewActive(): Boolean = gestureView?.isGestureActive == true

    private fun isConnected(s: SessionState): Boolean = s == SessionState.CONNECTED || s == SessionState.PREVIEWING

    private fun refreshAllLanguage() {
        topBar?.refreshLanguage()
        bottomBar?.refreshLanguage()
        rail?.refreshLanguage()
        wheel?.refreshLanguage()
        connectionSheet?.refreshLanguage()
        quickSettings?.refreshLanguage()
        diagnostics?.refreshLanguage()
        val tool = miniConfigTool
        if (tool != null && miniConfig?.visibility == View.VISIBLE) {
            showMiniConfig(tool, miniConfigAnchorX, keepOpen = true)
        }
        if (diagnosticsOpen) diagnostics?.bind(state)
        scopeOverlay?.invalidate()
        quickSettings?.invalidate()
        rail?.invalidate()
    }

    private fun applyBrightness(value: Float) {
        if (value == appliedBrightness) return
        appliedBrightness = value
        try {
            val attrs = activity.window.attributes
            attrs.screenBrightness = if (value < 0f) WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE else value.coerceIn(0f, 1f)
            activity.window.attributes = attrs
        } catch (_: Throwable) {
            // 忽略窗口不可用
        }
    }

    // =====================================================================
    // 布局（1000×600dp 零遮挡；对齐 iPad viewDidLayoutSubviews）
    // =====================================================================

    private fun relayout() {
        val r = root ?: return
        val W = r.width
        val H = r.height
        if (W <= 0 || H <= 0) return
        val d = density
        fun dp(v: Float): Int = (v * d).roundToInt()

        val topBarH = dp(104f)
        val bottomBarH = dp(104f)
        val railW = dp(88f)
        val midY = topBarH
        val midH = H - topBarH - bottomBarH

        val railExpanded = state.settings.rightRailExpanded && !cleanFeed
        // 16:9 零遮挡视口（与 iPad 算法逐行一致）
        var vpW: Int
        var vpH: Int
        var vpX: Int
        if (railExpanded) {
            val availW = W - railW
            vpW = availW
            vpH = floor(vpW * 9.0 / 16.0).toInt()
            if (vpH > midH) {
                vpH = midH
                vpW = floor(vpH * 16.0 / 9.0).toInt()
            }
            vpX = floor((availW - vpW) * 0.5).toInt()
        } else {
            vpW = W
            vpH = floor(vpW * 9.0 / 16.0).toInt()
            if (abs(vpH - midH) <= 2) vpH = midH
            if (vpH > midH) {
                vpH = midH
                vpW = floor(vpH * 16.0 / 9.0).toInt()
            }
            vpX = floor((W - vpW) * 0.5).toInt()
        }
        val vpY = midY + floor((midH - vpH) * 0.5).toInt()

        if (lastRootW != W || lastRootH != H || lastViewport.left != vpX || lastViewport.top != vpY || lastViewport.right != vpX + vpW || lastViewport.bottom != vpY + vpH) {
            lastRootW = W
            lastRootH = H
            lastViewport.set(vpX, vpY, vpX + vpW, vpY + vpH)
            placeAt(surfaceView, vpX, vpY, vpW, vpH)
            placeAt(gestureView, vpX, vpY, vpW, vpH)
            placeAt(scopeOverlay, vpX, vpY, vpW, vpH)
        }

        placeAt(topBar, 0, 0, W, topBarH)
        placeAt(bottomBar, 0, H - bottomBarH, W, bottomBarH)
        placeAt(rail, W - railW, midY, railW, midH)
        placeAt(wheel, 0, dp(28f), W, dp(110f))

        val qsW = min(dp(368f), W - dp(28f))
        placeAt(quickSettings, W - qsW - dp(14f), dp(34f), qsW, dp(418f))

        val toastW = min(dp(460f), W - dp(40f))
        placeAt(toastBanner, (W - toastW) / 2, topBarH + dp(12f), toastW, dp(34f))

        if (miniConfig?.visibility == View.VISIBLE) positionMiniConfig(W, H, bottomBarH)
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

    // =====================================================================
    // 返回键 / 浮层
    // =====================================================================

    private fun handleBack(): Boolean {
        return when {
            diagnosticsOpen -> { closeDiagnostics(); true }
            sheetOpen -> {
                if (connectionSheet?.onBack() == true) true else { closeConnectionSheet(); true }
            }
            quickSettingsOpen -> { closeQuickSettings(); true }
            wheelOpenSlot != null -> { dismissWheel(); true }
            miniConfig?.visibility == View.VISIBLE -> { hideMiniConfig(); true }
            cleanFeed -> { toggleCleanFeed(); true }
            else -> false
        }
    }

    private fun toggleCleanFeed() {
        cleanFeed = !cleanFeed
        hideMiniConfig()
        closeQuickSettings()
        dismissWheel()
        val target = if (cleanFeed) 0f else 1f
        for (v in listOf<View?>(topBar, bottomBar, rail)) {
            v?.animate()?.cancel()
            v?.animate()?.alpha(target)?.setDuration(200)?.start()
        }
        val railExpanded = state.settings.rightRailExpanded && !cleanFeed && !cleanFeed
        if (cleanFeed) {
            lastRailExpanded = false
            rail?.visibility = View.GONE
        } else if (state.settings.rightRailExpanded) {
            rail?.visibility = View.VISIBLE
            lastRailExpanded = true
            rail?.alpha = 1f
        }
        relayout()
    }

    private fun openQuickSettings() {
        dismissWheel()
        hideMiniConfig()
        quickSettingsOpen = true
        quickSettings?.bind(state)
        quickSettings?.visibility = View.VISIBLE
    }

    private fun closeQuickSettings() {
        quickSettingsOpen = false
        quickSettings?.visibility = View.GONE
    }

    private fun openDiagnostics() {
        diagnosticsOpen = true
        diagnostics?.refreshLanguage()
        diagnostics?.bind(state)
        diagnostics?.visibility = View.VISIBLE
        diagnostics?.onShown()
        listener.onUiAction(UiAction.RefreshDiagnostics)
    }

    private fun closeDiagnostics() {
        diagnosticsOpen = false
        diagnostics?.onHidden()
        diagnostics?.visibility = View.GONE
    }

    private fun openConnectionSheet() {
        sheetOpen = true
        val sheet = connectionSheet ?: return
        sheet.refreshLanguage()
        sheet.updateCameras(state.discoveredCameras, state.settings.lastCamera?.host, state.settings.lastCamera?.port ?: -1)
        sheet.updateDiag(state.localWifiIp)
        sheet.prefillManual(state.settings.lastCamera?.host, state.settings.lastCamera?.port ?: 2222)
        sheet.visibility = View.VISIBLE
        lastErrorToast = null
        listener.onUiAction(UiAction.RequestRefreshDiscovery)
    }

    private fun closeConnectionSheet() {
        connectionSheet?.dismissPinPrompt()
        connectionSheet?.clearError()
        connectionSheet?.visibility = View.GONE
        sheetOpen = false
    }

    private fun ensureSheetVisible() {
        if (!sheetOpen) {
            sheetOpen = true
            val sheet = connectionSheet ?: return
            sheet.refreshLanguage()
            sheet.updateCameras(state.discoveredCameras, state.settings.lastCamera?.host, state.settings.lastCamera?.port ?: -1)
            sheet.updateDiag(state.localWifiIp)
            sheet.prefillManual(state.settings.lastCamera?.host, state.settings.lastCamera?.port ?: 2222)
            sheet.visibility = View.VISIBLE
        }
    }

    // =====================================================================
    // 顶栏参数 → 参数滚轮
    // =====================================================================

    private fun onParamSlotClick(slot: TopParamSlot) {
        hideMiniConfig()
        closeQuickSettings()
        if (wheelOpenSlot == slot && wheel?.visibility == View.VISIBLE) {
            dismissWheel()
            return
        }
        val w = wheel ?: return
        val cam = state.cameraState
        wheelOpenSlot = slot
        topBar?.activeSlot = slot
        when (slot) {
            TopParamSlot.FPS -> {
                val opts = cam.availableShootingFrameRates.ifEmpty { fallbackFrameRates() }
                w.configureForDiscreteFPS(opts, if (cam.fpsNum > 0) cam.fpsNum else 24, if (cam.fpsDen > 0) cam.fpsDen else 1, cam.isRecording)
            }
            TopParamSlot.SHUTTER -> {
                val den = if (cam.shutterSpeedDen > 0) cam.shutterSpeedDen else 48
                val angle = if (cam.shutterAngle > 0.1f) cam.shutterAngle else cachedShutterAngle.toFloat()
                w.configureForShutter(cam.shutterDisplayMode, den, angle, cam.shutterAuto, cam.availableShutterSpeedDens, cam.availableShutterAngles)
            }
            TopParamSlot.LENS -> {
                val stops = if (cam.isFrontCameraActive) listOf(1f) else cam.rearOpticalZoomStops.ifEmpty { listOf(0.5f, 1f) }
                val zoom = if (cam.zoomFactor > 0.1f) cam.zoomFactor else cachedZoom
                w.configureForLensPicker(
                    cam.availableLenses,
                    cam.activeCameraId,
                    isLensLocked,
                    zoom,
                    if (cam.availableLenses.isNotEmpty()) cam.currentZoomMin else 0.5f,
                    if (cam.availableLenses.isNotEmpty()) cam.currentZoomMax else 15f,
                    stops,
                )
            }
            TopParamSlot.ISO -> w.configureForSlot(TopParamSlot.ISO, cachedISO, cam.isoAuto)
            TopParamSlot.WB -> w.configureForSlot(TopParamSlot.WB, cachedWB, cam.whiteBalanceAuto)
        }
        w.visibility = View.VISIBLE
    }

    private fun fallbackFrameRates(): List<ShootingFrameRateOption> = listOf(
        ShootingFrameRateOption(24000, 1001), ShootingFrameRateOption(24, 1), ShootingFrameRateOption(25, 1),
        ShootingFrameRateOption(30000, 1001), ShootingFrameRateOption(30, 1), ShootingFrameRateOption(50, 1),
        ShootingFrameRateOption(60000, 1001), ShootingFrameRateOption(60, 1),
    )

    private fun dismissWheel() {
        wheelOpenSlot = null
        wheel?.visibility = View.GONE
        topBar?.activeSlot = null
    }

    private fun handleWheelValue(slot: TopParamSlot, value: Double, isAuto: Boolean) {
        when (slot) {
            TopParamSlot.ISO -> {
                cachedISO = value
                listener.onUiAction(UiAction.SetIso(value.roundToInt(), isAuto))
            }
            TopParamSlot.WB -> {
                cachedWB = value
                listener.onUiAction(UiAction.SetWhiteBalance(value.roundToInt(), isAuto))
            }
            TopParamSlot.LENS -> {
                cachedZoom = value.toFloat()
                rail?.mirrorLiveZoomFromPeer(value.toFloat())
                listener.onUiAction(UiAction.JumpToGlobalZoom(value.toFloat()))
            }
            TopParamSlot.SHUTTER -> {
                cachedShutterAngle = value
                listener.onUiAction(UiAction.SetShutterAngle(value.toFloat(), isAuto))
            }
            TopParamSlot.FPS -> Unit
        }
    }

    private fun handleWheelAuto(slot: TopParamSlot, isAuto: Boolean) {
        val cam = state.cameraState
        when (slot) {
            TopParamSlot.ISO -> listener.onUiAction(UiAction.SetIso(cachedISO.roundToInt(), isAuto))
            TopParamSlot.WB -> listener.onUiAction(UiAction.SetWhiteBalance(cachedWB.roundToInt(), isAuto))
            TopParamSlot.SHUTTER -> {
                if (cam.shutterDisplayMode == ShutterDisplayMode.SPEED) {
                    listener.onUiAction(UiAction.SetShutterSpeedDen(if (cam.shutterSpeedDen > 0) cam.shutterSpeedDen else 48, isAuto))
                } else {
                    val angle = if (cam.shutterAngle > 0.1f) cam.shutterAngle else cachedShutterAngle.toFloat()
                    listener.onUiAction(UiAction.SetShutterAngle(angle, isAuto))
                }
            }
            else -> Unit
        }
    }

    // =====================================================================
    // 视口手势
    // =====================================================================

    private fun handleViewportSingleTap(nx: Float, ny: Float) {
        if (quickSettingsOpen) {
            closeQuickSettings()
            return
        }
        if (wheel?.visibility == View.VISIBLE) {
            dismissWheel()
            return
        }
        if (miniConfig?.visibility == View.VISIBLE) {
            hideMiniConfig()
            return
        }
        toggleCleanFeed()
        // 契约：点按（非长按/非双击）= 对焦 TapFocus（POI SINGLE_SHOT_AF）
        listener.onUiAction(UiAction.TapFocus(nx, ny))
    }

    private fun handleViewportDoubleTap(nx: Float, ny: Float) {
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
        val ov = scopeOverlay
        if (ov != null) ov.showReticle(nx * ov.width, ny * ov.height)
        listener.onUiAction(UiAction.SingleShotAeAf(nx, ny))
    }

    private fun clampPan(offset: Float, zoom: Float): Float {
        val maxOff = max(0f, 0.5f - 0.5f / max(1f, zoom))
        return offset.coerceIn(-maxOff, maxOff)
    }

    private fun currentConfig(): RenderConfig = localConfig

    private fun applyRenderConfig(cfg: RenderConfig) {
        localConfig = cfg
        listener.onUiAction(UiAction.UpdateRenderConfig(cfg))
    }

    // =====================================================================
    // 底栏工具 + 迷你配置
    // =====================================================================

    private fun handleToolTap(tool: MonitorTool) {
        hideMiniConfig()
        val cfg = currentConfig()
        val next: RenderConfig = when (tool) {
            MonitorTool.PEAKING -> cfg.copy(peakingEnabled = !cfg.peakingEnabled)
            MonitorTool.ZEBRA -> cfg.copy(zebraEnabled = !cfg.zebraEnabled)
            MonitorTool.FALSE_COLOR -> cfg.copy(falseColorEnabled = !cfg.falseColorEnabled)
            MonitorTool.HISTOGRAM -> cfg.copy(
                scopeMode = if (cfg.scopeMode == ScopeMode.HISTOGRAM_LUMA || cfg.scopeMode == ScopeMode.HISTOGRAM_RGB) ScopeMode.OFF else ScopeMode.HISTOGRAM_LUMA,
            )
            MonitorTool.WAVEFORM -> cfg.copy(
                scopeMode = if (cfg.scopeMode == ScopeMode.WAVEFORM_LUMA) ScopeMode.OFF else ScopeMode.WAVEFORM_LUMA,
            )
            MonitorTool.FRAME_GUIDE -> if (cfg.frameGuideAspect == FrameGuideAspect.NONE && !cfg.ruleOfThirdsEnabled && !cfg.centerCrossEnabled && !cfg.safeAreaEnabled) {
                cfg.copy(frameGuideAspect = FrameGuideAspect.RATIO_239, ruleOfThirdsEnabled = true)
            } else {
                cfg.copy(frameGuideAspect = FrameGuideAspect.NONE, ruleOfThirdsEnabled = false, centerCrossEnabled = false, safeAreaEnabled = false)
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

    private fun showMiniConfig(tool: MonitorTool, anchorCenterX: Int, keepOpen: Boolean = false) {
        if (!keepOpen) {
            dismissWheel()
            closeQuickSettings()
        }
        val bar = miniConfig ?: return
        val cfg = currentConfig()
        miniConfigTool = tool
        miniConfigAnchorX = anchorCenterX
        var widthDp = 290f
        var title: String
        var options: List<MiniOption>
        var extras: List<MiniOption> = emptyList()
        var onOption: (Int) -> Unit = {}
        var onExtra: (Int) -> Unit = {}

        when (tool) {
            MonitorTool.FALSE_COLOR -> {
                hideMiniConfig()
                return
            }
            MonitorTool.PEAKING -> {
                widthDp = 420f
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
                    MiniOption(L10n.string(activity, "x.sens_low"), cfg.peakingSensitivity == PeakingSensitivity.LOW),
                    MiniOption(L10n.string(activity, "x.sens_medium"), cfg.peakingSensitivity == PeakingSensitivity.MEDIUM),
                    MiniOption(L10n.string(activity, "x.sens_high"), cfg.peakingSensitivity == PeakingSensitivity.HIGH),
                )
                onOption = { idx ->
                    val cur = currentConfig()
                    val next = if (idx == 4) {
                        cur.copy(peakingEnabled = true, peakingMonoBackground = !cur.peakingMonoBackground)
                    } else {
                        cur.copy(peakingEnabled = true, peakingColor = PeakingColor.values()[idx.coerceIn(0, 3)])
                    }
                    applyRenderConfig(next)
                    showMiniConfig(tool, anchorCenterX, keepOpen = true)
                }
                onExtra = { idx ->
                    val cur = currentConfig()
                    val sens = when (idx) {
                        0 -> PeakingSensitivity.LOW
                        1 -> PeakingSensitivity.MEDIUM
                        else -> PeakingSensitivity.HIGH
                    }
                    applyRenderConfig(cur.copy(peakingSensitivity = sens))
                    showMiniConfig(tool, anchorCenterX, keepOpen = true)
                }
            }
            MonitorTool.ZEBRA -> {
                widthDp = 290f
                title = L10n.string(activity, "tool.cfg.zebra_title")
                val thresholds = floatArrayOf(0.70f, 0.85f, 0.95f, 0.99f)
                var sel = 2
                var best = Float.MAX_VALUE
                for (i in thresholds.indices) {
                    val d = abs(cfg.zebraHighThreshold - thresholds[i])
                    if (d < best) { best = d; sel = i }
                }
                options = thresholds.indices.map { i -> MiniOption(arrayOf("70%", "85%", "95%", "100%")[i], i == sel) }
                onOption = { idx ->
                    applyRenderConfig(currentConfig().copy(zebraEnabled = true, zebraHighThreshold = thresholds[idx.coerceIn(0, 3)]))
                    hideMiniConfig()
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
                    hideMiniConfig()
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
                    hideMiniConfig()
                }
            }
            MonitorTool.FRAME_GUIDE -> {
                widthDp = 420f
                title = L10n.string(activity, "tool.cfg.frame_title")
                val aspects = listOf(
                    FrameGuideAspect.NONE, FrameGuideAspect.RATIO_239, FrameGuideAspect.RATIO_200,
                    FrameGuideAspect.RATIO_185, FrameGuideAspect.RATIO_916,
                )
                val aspectNames = listOf(
                    L10n.string(activity, "tool.cfg.off"), "2.39:1", "2.00:1", "1.85:1", "9:16",
                )
                options = aspects.indices.map { i -> MiniOption(aspectNames[i], cfg.frameGuideAspect == aspects[i]) }
                extras = listOf(
                    MiniOption(L10n.string(activity, "x.rule_of_thirds"), cfg.ruleOfThirdsEnabled),
                    MiniOption(L10n.string(activity, "x.center_cross"), cfg.centerCrossEnabled),
                    MiniOption(L10n.string(activity, "x.safe_area"), cfg.safeAreaEnabled),
                    MiniOption("50%", abs(cfg.frameMatteOpacity - 0.5f) < 0.01f),
                    MiniOption("75%", abs(cfg.frameMatteOpacity - 0.75f) < 0.01f),
                    MiniOption("100%", abs(cfg.frameMatteOpacity - 1.0f) < 0.01f),
                )
                onOption = { idx ->
                    val cur = currentConfig()
                    applyRenderConfig(cur.copy(frameGuideAspect = aspects[idx.coerceIn(0, 4)]))
                    showMiniConfig(tool, anchorCenterX, keepOpen = true)
                }
                onExtra = { idx ->
                    val cur = currentConfig()
                    val next = when (idx) {
                        0 -> cur.copy(ruleOfThirdsEnabled = !cur.ruleOfThirdsEnabled)
                        1 -> cur.copy(centerCrossEnabled = !cur.centerCrossEnabled)
                        2 -> cur.copy(safeAreaEnabled = !cur.safeAreaEnabled)
                        3 -> cur.copy(frameMatteOpacity = 0.5f)
                        4 -> cur.copy(frameMatteOpacity = 0.75f)
                        else -> cur.copy(frameMatteOpacity = 1.0f)
                    }
                    applyRenderConfig(next)
                    showMiniConfig(tool, anchorCenterX, keepOpen = true)
                }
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
                    hideMiniConfig()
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
                        hideMiniConfig()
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
                        hideMiniConfig()
                    } else {
                        hideMiniConfig()
                        launchLutPicker()
                    }
                }
            }
        }

        miniConfigWidthPx = (widthDp * density).roundToInt()
        bar.configure(title, options, extras, onOption, onExtra)
        val barH = bar.preferredHeightPx(extras.size)
        val lp = bar.layoutParams as? FrameLayout.LayoutParams ?: FrameLayout.LayoutParams(miniConfigWidthPx, barH)
        lp.width = miniConfigWidthPx
        lp.height = barH
        bar.layoutParams = lp
        bar.visibility = View.VISIBLE
        positionMiniConfig(root?.width ?: 0, root?.height ?: 0, (104f * density).roundToInt())
    }

    private fun positionMiniConfig(W: Int, H: Int, bottomBarH: Int) {
        val bar = miniConfig ?: return
        val barW = miniConfigWidthPx
        val extrasVisible = bar.preferredHeightPx(1) // 仅用于高度参考；实际高度已由 configure 设置
        val barH = (bar.layoutParams?.height ?: extrasVisible).coerceAtLeast(1)
        val margin = (12f * density).roundToInt()
        val x = (miniConfigAnchorX - barW / 2).coerceIn(margin, max(margin, W - barW - margin))
        val y = H - bottomBarH - barH - (6f * density).roundToInt()
        placeAt(bar, x, y, barW, barH)
    }

    private fun hideMiniConfig() {
        miniConfigTool = null
        miniConfig?.visibility = View.GONE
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
    // 录制
    // =====================================================================

    private fun handleRecordTap() {
        val cam = state.cameraState
        if (cam.isRecording && state.settings.recordSafetyLock) {
            showToast(L10n.string(activity, "toast.rec_hold_hint"), false)
            return
        }
        if (cam.isRecording) listener.onUiAction(UiAction.StopRecording)
        else listener.onUiAction(UiAction.StartRecording(dimScreen = true))
    }

    private fun handleRecordHold() {
        val cam = state.cameraState
        if (cam.isRecording && state.settings.recordSafetyLock) {
            listener.onUiAction(UiAction.StopRecording)
        }
    }

    // =====================================================================
    // MonitorUi 其余回调
    // =====================================================================

    override fun showToast(message: String, isError: Boolean) {
        if (message.isEmpty()) return
        if (isError) lastErrorToast = message
        if (diagnosticsOpen) diagnostics?.showToast(message, isError)
        val tv = toastBanner ?: return
        tv.text = message
        tv.contentDescription = message
        tv.background = roundedBox(if (isError) CmTheme.RECORD_RED else CmTheme.PARAM_AMBER, radiusPx = CmTheme.dp(activity, 3f))
        tv.setTextColor(if (isError) CmTheme.TEXT_PRIMARY else CmTheme.CANVAS_BLACK)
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
        pendingHost = host
        pendingPort = port
        pendingDeviceName = deviceName
        ensureSheetVisible()
        connectionSheet?.presentPinPrompt(host, port, deviceName, errorMessage)
    }

    override fun notifyPinAuthFailed(message: String?) {
        ensureSheetVisible()
        connectionSheet?.notifyPinAuthFailed(message?.takeIf { it.isNotBlank() } ?: L10n.string(activity, "conn.pin_invalid"))
        if (sheetOpen) connectionSheet?.updateCameras(state.discoveredCameras, state.settings.lastCamera?.host, state.settings.lastCamera?.port ?: -1)
    }

    override fun notifyConnectionFailed(reason: String, host: String, port: Int, deviceName: String?) {
        ensureSheetVisible()
        connectionSheet?.showError(reason, host, port, deviceName)
        showToast(String.format(Locale.US, L10n.string(activity, "toast.conn_failed"), reason.ifBlank { "--" }), true)
    }

    override fun notifyParameterWriteFailed(reason: String) {
        showToast(String.format(Locale.US, L10n.string(activity, "toast.param_write_failed"), reason.ifBlank { "--" }), true)
    }

    override fun notifyPreviewSwitchCompleted(profile: PreviewProfile, success: Boolean, reason: String?) {
        if (!success) {
            showToast(
                String.format(Locale.US, L10n.string(activity, "toast.preview_switch_failed"), reason?.takeIf { it.isNotBlank() } ?: "--"),
                true,
            )
        } else if (quickSettingsOpen) {
            quickSettings?.bind(state)
        }
    }

    override fun updateHistogram(bins: IntArray) {
        scopeOverlay?.updateHistogramBins(bins)
    }

    override fun updateWaveform(grid: IntArray) {
        scopeOverlay?.updateWaveformGrid(grid)
    }

    override fun release() {
        attached = false
        handler.removeCallbacksAndMessages(null)
        lastToastHide = null
        diagnostics?.onHidden()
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
        const val TOP_BAR_HEIGHT_DP = 104f
        const val BOTTOM_BAR_HEIGHT_DP = 104f
        const val RIGHT_RAIL_WIDTH_DP = 88f
        const val QUICK_SETTINGS_WIDTH_DP = 368f
        const val QUICK_SETTINGS_HEIGHT_DP = 418f
    }
}
