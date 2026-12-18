package com.dsh.cinemonitor.app

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.content.ComponentCallbacks2
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.view.Surface
import androidx.core.content.FileProvider
import com.dsh.cinemonitor.BuildConfig
import com.dsh.cinemonitor.diag.CrashReporter
import com.dsh.cinemonitor.diag.DiagLogLevel
import com.dsh.cinemonitor.diag.DiagnosticLogger
import com.dsh.cinemonitor.diag.DiagnosticSnapshot
import com.dsh.cinemonitor.diag.ProcessCpuSampler
import com.dsh.cinemonitor.media.AccessUnit
import com.dsh.cinemonitor.media.AudioLevels
import com.dsh.cinemonitor.media.MediaEngine
import com.dsh.cinemonitor.media.MediaStats
import com.dsh.cinemonitor.media.MediaVideoCodec
import com.dsh.cinemonitor.media.NativeWebRtc
import com.dsh.cinemonitor.media.VideoConfig
import com.dsh.cinemonitor.media.WebRtcState
import com.dsh.cinemonitor.protocol.CameraDiscovery
import com.dsh.cinemonitor.protocol.CameraState
import com.dsh.cinemonitor.protocol.ConnectionRequest
import com.dsh.cinemonitor.protocol.DiscoveredCamera
import com.dsh.cinemonitor.protocol.PreviewProfile
import com.dsh.cinemonitor.protocol.ProtocolEngine
import com.dsh.cinemonitor.protocol.SessionState
import com.dsh.cinemonitor.protocol.ZoomState
import com.dsh.cinemonitor.render.MonitorRenderer
import com.dsh.cinemonitor.render.RenderConfig
import com.dsh.cinemonitor.settings.AppLanguage
import com.dsh.cinemonitor.settings.LastCamera
import com.dsh.cinemonitor.ui.L10n
import com.dsh.cinemonitor.ui.MonitorUi
import com.dsh.cinemonitor.ui.MonitorUiState
import com.dsh.cinemonitor.ui.UiAction
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * 会话编排器（App 层，对齐 iPad 版 `CMSessionCoordinator` + `AppDelegate` 的胶水与生命周期职责）。
 *
 * 拥有进程级 [ProtocolEngine]、[MediaEngine]、[MonitorRenderer]、[CameraDiscovery]，负责：
 * 1) 启动流程：加载偏好 → 启动发现（含 MulticastLock 的扫描期）→ `autoConnect` 上次相机（或 debug 直连）→
 *    `Discovery → WS → Auth → DataChannel → Protobuf Hello → 属性同步 → StartPreview` 全链路编排；
 * 2) 冻结状态转换：`CONNECTED` 且本会话未请求过预览 → `startPreview(0, 2)` 一次；`RECONNECTING/DISCONNECTED/ERROR`
 *    重置标志并累加重连计数；媒体 `onPreviewStreamRecovered` → `protocol.notifyPreviewStreamRecovered()`；
 * 3) 断线处理：`RECONNECTING` 保留最后一帧 + `isSignalLost=true`（着色器 0.65 压暗 / 冻结），UI 显示冻结横幅与重连胶囊；
 *    指数退避（2s→4s→8s→15s，>30s 健康重置）由协议层执行，App 只读计数与状态；
 *    `DISCONNECTED/ERROR` 清空最后一帧（待机彩条 + 等待相机信号）；PIN 错误（-100）清掉已存错误 PIN 并只提示一次；
 * 4) 优雅退场：通知「断开」/`onTaskRemoved`/`RequestDisconnect` → `protocol.disconnect(clean=true)`
 *    （DisconnectEvent→150ms→关 DC→100ms→关 PC）；进程 SIGTERM/退出钩子 → [shutdownCleanlyForProcessExit]；
 *    `onStop`/`onTrimMemory` 释放 EGL 瞬态 GPU 资源但保留会话（前台服务保活），`lastCamera`/PIN/偏好均不清除（保留可重连状态）；
 * 5) 1Hz 分桶遥测：网络/SRTP/乱序/组装/解码/渲染/音频/CPU/RSS 汇总进 [DiagnosticSnapshot]；
 *    `cm_rec_diag` debug 开关开启时追加 `[PERF]/[DIAG]` 行到 `filesDir/cinemonitor_perf.log`；
 * 6) 诊断中心：500 条脱敏日志、剪贴板复制、FileProvider 分享（失败回退 MediaStore Downloads）。
 *
 * 线程模型：UI 动作、协议/发现/渲染回调均在主线程；媒体回调（电平/统计/首帧恢复/状态）先 post 到主线程；
 * 帧路径 `media.frameSink = renderer` 在解码线程直通。状态推送经 [schedulePush] 合并到主线程。
 */
class SessionController private constructor(
    private val app: Application,
    val graph: AppGraph,
) : ProtocolEngine.Listener, MediaEngine.Listener, MonitorRenderer.Listener,
    MonitorUi.Listener, CameraDiscovery.Listener {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val diagnostics: DiagnosticLogger = graph.diagnostics
    private val prefs get() = graph.settings
    private val pinStore get() = graph.pinStore

    val protocol: ProtocolEngine = graph.createProtocolEngine()
    val media: MediaEngine = graph.createMediaEngine()
    val renderer: MonitorRenderer = graph.createRenderer()
    val discovery: CameraDiscovery = graph.createDiscovery()
    val nativeEngineVersion: String = NativeWebRtc.safeVersion()

    private val perfLog = PerfLog(app)
    private val cpuSampler = ProcessCpuSampler()
    private val debugHooks = DebugHooks(this, mainHandler)
    private var networkMonitor: NetworkMonitor? = null

    private data class PendingTarget(
        val host: String,
        val port: Int,
        val deviceName: String?,
        val modelName: String?,
    )

    // ---- 跨线程可安全读取的状态（@Volatile 供 buildState / debug hooks 读取） ----
    @Volatile private var ui: MonitorUi? = null
    @Volatile private var cameraState: CameraState = CameraState()
    @Volatile private var zoomState: ZoomState = ZoomState()
    @Volatile private var sessionState: SessionState = SessionState.IDLE
    @Volatile private var sessionDetail: String? = null
    @Volatile private var mediaStats: MediaStats = MediaStats.EMPTY
    @Volatile private var audioLevels: AudioLevels = AudioLevels.SILENCE
    @Volatile private var discoveredCameras: List<DiscoveredCamera> = emptyList()
    @Volatile private var isDiscovering: Boolean = false
    @Volatile private var localWifiIp: String? = null
    @Volatile private var reconnectAttempt: Int = 0
    @Volatile private var isSwitchingPreviewProfile: Boolean = false
    @Volatile private var switchingTarget: PreviewProfile? = null
    @Volatile private var logLines: List<String> = emptyList()
    @Volatile private var shuttingDown: Boolean = false

    // ---- 主线程状态 ----
    private var renderConfig: RenderConfig = RenderConfig.DEFAULT
    private var pendingTarget: PendingTarget? = null
    private var previewRequestedForCurrentSession = false
    private var autoConnectAttempted = false
    private var lastRendererRecording = false
    private var lastRendererSignalLost = false
    private val stateScheduled = AtomicBoolean(false)

    private var debugOptions: DebugOptions? = null
    private var lastErrorMessage: String? = null
    private var lastErrorToastMsg: String? = null
    private var lastErrorToastAtMs = 0L
    private var lastPinFailNotifyMs = 0L
    private var serviceRunning = false
    private var lastServiceTitle: String? = null
    private var writeFailCount: Int = 0
    private val sessionObservers = CopyOnWriteArrayList<(SessionState) -> Unit>()

    private val ticker = object : Runnable {
        override fun run() {
            if (shuttingDown) return
            try {
                sampleDiagnostics()
            } catch (_: Throwable) {
            }
            schedulePush()
            mainHandler.postDelayed(this, 1000L)
        }
    }

    init {
        protocol.listener = this
        protocol.transport = media
        protocol.diagEventHandler = { line -> diagnostics.log(DiagLogLevel.INFO, "ProtocolDiag", line) }
        media.listener = this
        media.frameSink = renderer
        renderer.listener = this
        discovery.listener = this

        val snap = prefs.snapshot()
        renderConfig = snap.renderConfig
        protocol.autoReconnect = snap.autoReconnect
        protocol.previewProfile = snap.previewProfile
        media.setAudioMuted(snap.audioMuted)
        media.setMonitorVolume(snap.monitorVolume)
        diagnostics.info(
            "App",
            "SessionController init (version=${BuildConfig.VERSION_NAME}, debug=${BuildConfig.DEBUG}, native=$nativeEngineVersion, " +
                "lang=${snap.language}, autoConnect=${snap.autoConnect}, autoReconnect=${snap.autoReconnect}, profile=${snap.previewProfile})",
        )

        // 网络状态监听（诊断 + 切网记录；恢复由协议层退避重连/媒体失败检测负责）
        networkMonitor = NetworkMonitor(app) { event ->
            mainHandler.post {
                if (shuttingDown) return@post
                when {
                    event == "lost" -> {
                        diagnostics.warn("Net", "network lost (session=$sessionState)")
                        if (sessionState == SessionState.PREVIEWING || sessionState == SessionState.CONNECTED) {
                            diagnostics.warn("Net", "network lost while connected: expecting ICE/heartbeat timeout -> reconnect backoff")
                        }
                    }
                    else -> diagnostics.info("Net", event)
                }
            }
        }.also { it.start() }

        mainHandler.postDelayed(ticker, 1000L)
    }

    // =====================================================================
    // UI 生命周期 / 宿主回调（主线程）
    // =====================================================================

    fun attachUi(newUi: MonitorUi) {
        if (Looper.myLooper() == Looper.getMainLooper()) attachUiOnMain(newUi) else mainHandler.post { attachUiOnMain(newUi) }
    }

    private fun attachUiOnMain(newUi: MonitorUi) {
        ui = newUi
        newUi.attach()
        val dbg = debugOptions
        val snap = prefs.snapshot()
        if (dbg?.hasDebugConnect == true) {
            // 对齐 iPad CMSessionCoordinator.start debug 直连：不弹连接页（首帧仅向 UI 展示等效的 autoConnect 目标）
            val first = buildState()
            newUi.render(
                first.copy(
                    settings = first.settings.copy(
                        autoConnect = true,
                        lastCamera = LastCamera(dbg.debugHost!!, dbg.debugPort, dbg.debugHost, null),
                    ),
                ),
            )
        } else {
            newUi.render(buildState())
        }

        // 启动即开始发现（对齐 CMSessionCoordinator.start；扫描期持有 MulticastLock，CONNECTED 时停止释放）
        startDiscoveryNow()

        if (!autoConnectAttempted) {
            if (dbg?.hasDebugConnect == true) {
                // CM_DEBUG_HOST / CM_DEBUG_PIN / CM_DEBUG_PORT（debug-only）
                autoConnectAttempted = true
                diagnostics.info("Session", "[AUTO] Connecting via debug extras to ${dbg.debugHost}:${dbg.debugPort}")
                startConnectInternal(dbg.debugHost!!, dbg.debugPort, dbg.debugHost, null, dbg.debugPin, savePin = false, auto = true)
            } else if (snap.autoConnect) {
                autoConnectAttempted = true
                snap.lastCamera?.let { last ->
                    val pin = pinStore.getPin(last.host)
                    if (pin != null) {
                        diagnostics.info("Session", "autoConnect to ${last.host}:${last.port}")
                        startConnectInternal(last.host, last.port, last.deviceName, last.modelName, pin, savePin = false, auto = true)
                    } else {
                        diagnostics.warn("Session", "autoConnect skipped: no saved PIN for ${last.host}")
                        newUi.showPinPrompt(last.host, last.port, last.deviceName, null)
                    }
                }
            }
        }
        notifySessionObservers(sessionState)
        schedulePush()
    }

    fun detachUi(target: MonitorUi) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (ui === target) ui = null
        } else {
            mainHandler.post { if (ui === target) ui = null }
        }
    }

    /** Activity onStart：恢复渲染输出并刷新 UI 状态（语言/亮度/叠加层）。 */
    fun onHostStart() {
        renderer.renderCurrentFrame()
        schedulePush()
        diagnostics.info("App", "host start (session=$sessionState)")
    }

    /** Activity onStop：释放 EGL 瞬态 GPU 资源但保留会话（协议/媒体/前台服务继续运行）。 */
    fun onHostStop() {
        renderer.releaseTransientResources()
        diagnostics.info("App", "host stop: released transient render resources (session=$sessionState)")
    }

    private var lastGpuTrimReleaseAtMs = 0L

    /** onTrimMemory：后台/低内存时释放瞬态 GPU 资源（解码器与协议连接保持，供前台服务/回前台恢复）。 */
    fun onTrimMemory(level: Int) {
        val release = level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        if (!release) return
        val now = SystemClock.elapsedRealtime()
        // Application 与 Activity 可能在同一时刻各回调一次：去重
        if (now - lastGpuTrimReleaseAtMs < 800L) return
        lastGpuTrimReleaseAtMs = now
        renderer.releaseTransientResources()
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            diagnostics.info("App", "onTrimMemory($level): released transient GPU resources (ui hidden)")
        } else {
            diagnostics.warn("App", "onTrimMemory($level): released transient GPU resources (critical)")
        }
    }

    /** 供 Activity 观察会话状态（保持屏幕常亮仅连接监看期间、窗口特性等）。主线程回调。 */
    fun addSessionStateListener(listener: (SessionState) -> Unit) {
        sessionObservers.addIfAbsent(listener)
    }

    fun removeSessionStateListener(listener: (SessionState) -> Unit) {
        sessionObservers.remove(listener)
    }

    val currentSessionState: SessionState get() = sessionState
    val currentCameraState: CameraState get() = cameraState
    val currentZoomState: ZoomState get() = zoomState
    val currentWriteFailCount: Int get() = writeFailCount
    val isHostConnected: Boolean
        get() = sessionState == SessionState.CONNECTED || sessionState == SessionState.PREVIEWING ||
            sessionState == SessionState.CONNECTING || sessionState == SessionState.AUTHENTICATING ||
            sessionState == SessionState.NEGOTIATING || sessionState == SessionState.RECONNECTING

    private fun notifySessionObservers(state: SessionState) {
        for (l in sessionObservers) {
            try {
                l(state)
            } catch (_: Throwable) {
            }
        }
    }

    /** Activity 记录生命周期/权限等应用级事件到诊断日志。 */
    fun logAppEvent(category: String, message: String) {
        diagnostics.info(category, message)
    }

    // =====================================================================
    // Debug 开关 / 测试钩子（仅 BuildConfig.DEBUG 生效）
    // =====================================================================

    /** 由 MonitorActivity 根据 Intent extra 调用（[DebugOptions.parse] 已在 release 下返回 null）。 */
    fun applyDebugOptions(opts: DebugOptions) {
        if (!BuildConfig.DEBUG) return
        debugOptions = opts
        debugHooks.configure(opts.verifyLensZoom, opts.verifyV042, opts.recordDiag)
        if (opts.recDiag || opts.recordDiag) setMediaDiagEnabled(true)
        if (opts.reorderSlots != null || opts.reorderMs != null) {
            val slots = opts.reorderSlots ?: 64
            val ms = opts.reorderMs ?: 40
            if (NativeWebRtc.isLoaded) {
                try {
                    NativeWebRtc.nativeSetDebugConfig(slots, ms)
                    diagnostics.info("Diag", "reorder debug config slots=$slots ms=$ms")
                } catch (t: Throwable) {
                    diagnostics.warn("Diag", "reorder debug config failed: ${t.message}")
                }
            } else {
                diagnostics.warn("Diag", "reorder debug config ignored: native lib not loaded")
            }
        }
        if (opts.fgService) {
            CameraSessionService.start(app, "Debug Session")
            diagnostics.info("Diag", "cm_debug_fg_service: started foreground service (debug hook)")
        }
        if (opts.crash) {
            diagnostics.error("Diag", "cm_debug_crash triggered via debug intent extra")
            throw RuntimeException("CM_DEBUG_CRASH triggered via debug intent extra")
        }
        if (opts.exit) {
            diagnostics.info("Diag", "cm_debug_exit: Runtime.exit(0) in 600ms (verify shutdown hook)")
            mainHandler.postDelayed({
                try {
                    Runtime.getRuntime().exit(0)
                } catch (_: Throwable) {
                }
            }, 600L)
        }
        if (opts.hasDebugConnect && autoConnectAttempted && ui != null && sessionState == SessionState.IDLE) {
            diagnostics.info("Session", "[AUTO] Connecting via debug extras (onNewIntent) to ${opts.debugHost}:${opts.debugPort}")
            startConnectInternal(opts.debugHost!!, opts.debugPort, opts.debugHost, null, opts.debugPin, savePin = false, auto = true)
        }
    }

    /** 打开/关闭媒体诊断计数（debug-only Intent extra `cm_rec_diag`；iPad `CM_REC_DIAG`）。 */
    fun setMediaDiagEnabled(enabled: Boolean) {
        media.diagEnabled = enabled
        diagnostics.info("Diag", "media diag enabled=$enabled")
        if (enabled && BuildConfig.DEBUG && !perfLog.enabled) {
            perfLog.open("CineMonitor v${BuildConfig.VERSION_NAME} recDiag=1")
            perfLog.line("[BOOT] perf log opened via cm_rec_diag")
        }
    }

    internal fun debugLog(line: String) {
        diagnostics.info("DiagHook", line)
        perfLog.line(line)
    }

    internal fun debugDisconnectClean() {
        mainHandler.post {
            diagnostics.info("Session", "debug hook: disconnect clean")
            protocol.disconnect(clean = true)
        }
    }

    // =====================================================================
    // MonitorUi.Listener（主线程）
    // =====================================================================

    override fun onVideoSurfaceChanged(surface: Surface?, widthPx: Int, heightPx: Int) {
        if (surface == null) {
            renderer.detachSurface()
        } else {
            renderer.applyConfig(effectiveRenderConfig())
            renderer.attachSurface(surface, widthPx, heightPx)
            renderer.renderCurrentFrame()
        }
    }

    override fun onUiAction(action: UiAction) {
        when (action) {
            // ---- 连接 / 发现 ----
            is UiAction.RequestRefreshDiscovery -> {
                localWifiIp = discovery.localWifiIp()
                discovery.stopDiscovery()
                discovery.startDiscovery()
                isDiscovering = discovery.isSearching
                diagnostics.info("Discovery", "refresh requested (searching=$isDiscovering, localIp=${localWifiIp ?: "--"})")
                schedulePush()
            }
            is UiAction.Connect -> {
                val c = action.camera
                val name = c.displayName.ifBlank { c.slateName?.takeIf { it.isNotBlank() } ?: c.host }
                startConnectInternal(c.host, c.port, name, c.modelName, action.pin, savePin = !action.pin.isNullOrBlank(), auto = false)
            }
            is UiAction.ConnectManual -> {
                val host = action.host.trim()
                if (host.isEmpty()) {
                    ui?.showToast("请输入相机 IP 地址", true)
                } else {
                    val port = if (action.port > 0) action.port else CameraDiscovery.DEFAULT_PORT
                    startConnectInternal(host, port, action.deviceName, null, action.pin, savePin = !action.pin.isNullOrBlank(), auto = false)
                }
            }
            is UiAction.ForgetPin -> {
                pinStore.deletePin(action.host)
                pendingTarget = PendingTarget(action.host, action.port, action.deviceName, null)
                diagnostics.info("Session", "forget PIN for ${action.host}")
                ui?.showPinPrompt(action.host, action.port, action.deviceName, null)
            }
            is UiAction.RequestRetryConnect -> {
                val t = pendingTarget ?: prefs.lastCamera?.let { PendingTarget(it.host, it.port, it.deviceName, it.modelName) }
                if (t == null) {
                    ui?.showToast("没有可重试的连接", true)
                } else {
                    val pin = pinStore.getPin(t.host)
                    if (pin == null) ui?.showPinPrompt(t.host, t.port, t.deviceName, null)
                    else startConnectInternal(t.host, t.port, t.deviceName, t.modelName, pin, savePin = false, auto = false)
                }
            }
            is UiAction.RequestDisconnect -> {
                diagnostics.info("Session", "user requested disconnect")
                previewRequestedForCurrentSession = false
                lastErrorMessage = null
                protocol.disconnect(clean = true)
                stopSessionService()
            }

            // ---- 会话 / 偏好 ----
            is UiAction.SelectPreviewProfile -> {
                protocol.applyPreviewProfile(action.profile)
                if (sessionState != SessionState.PREVIEWING) {
                    // 非预览态协议仅更新 previewProfile；App 同步持久化，下次连接生效
                    prefs.previewProfile = action.profile
                }
                schedulePush()
            }
            is UiAction.SetAutoConnect -> {
                prefs.autoConnect = action.enabled
                diagnostics.info("Settings", "autoConnect=${action.enabled}")
                schedulePush()
            }
            is UiAction.SetAutoReconnect -> {
                prefs.autoReconnect = action.enabled
                protocol.autoReconnect = action.enabled
                diagnostics.info("Settings", "autoReconnect=${action.enabled}")
                schedulePush()
            }
            is UiAction.SetLanguage -> {
                prefs.language = action.language
                diagnostics.info("App", "language=${action.language}")
                schedulePush()
            }
            is UiAction.SetRecordSafetyLock -> {
                prefs.recordSafetyLock = action.enabled
                schedulePush()
            }
            is UiAction.SetRightRailExpanded -> {
                prefs.rightRailExpanded = action.expanded
                schedulePush()
            }
            is UiAction.SetScreenBrightness -> {
                prefs.screenBrightness = action.value
                schedulePush()
            }

            // ---- 录制 ----
            is UiAction.ToggleRecord -> {
                if (cameraState.isRecording) protocol.stopRecording() else protocol.startRecording(dimScreen = false)
            }
            is UiAction.StartRecording -> protocol.startRecording(action.dimScreen)
            is UiAction.StopRecording -> protocol.stopRecording()
            is UiAction.PauseRecording -> protocol.pauseRecording()

            // ---- 曝光 / 色彩 / 对焦 / 格式 ----
            is UiAction.SetIso -> protocol.setIso(action.iso, action.isAuto)
            is UiAction.SetShutterDisplayMode -> protocol.setShutterDisplayMode(action.mode)
            is UiAction.SetShutterSpeedDen -> protocol.setShutterSpeedDenominator(action.den, action.isAuto)
            is UiAction.SetShutterAngle -> protocol.setShutterAngle(action.angleDegrees, action.isAuto)
            is UiAction.SetWhiteBalance -> protocol.setWhiteBalanceKelvin(action.kelvin, action.isAuto)
            is UiAction.SetTint -> protocol.setTint(action.tint, action.isAuto)
            is UiAction.SetExposureComp -> protocol.setExposureCompensation(action.stops)
            is UiAction.SetFocus -> protocol.setFocusValue(action.value, action.isAuto)
            is UiAction.SetFocusLocked -> protocol.setFocusLocked(action.locked)
            is UiAction.SetShootingFrameRate -> {
                if (cameraState.isRecording) {
                    ui?.showToast(L10n.string(app, "wheel.fps_locked_recording"), false)
                } else {
                    protocol.setFrameRate(action.num, action.den)
                }
            }
            is UiAction.SetStabilization -> protocol.setStabilizationLevel(action.level)
            is UiAction.SetTorch -> protocol.setTorchEnabled(action.enabled, action.level)
            is UiAction.SetCameraLut -> protocol.setLutName(action.name, action.display, action.record)

            // ---- 视口点测 ----
            is UiAction.TapFocus -> protocol.tapFocus(action.x, action.y)
            is UiAction.SingleShotAeAf -> protocol.singleShotAeAf(action.x, action.y)
            is UiAction.LockAeAf -> protocol.lockExposureAndFocus(action.x, action.y)
            is UiAction.UnlockAeAf -> protocol.unlockFocusAndExposure()

            // ---- 镜头 / 变焦 ----
            is UiAction.BeginZoomInteraction -> protocol.beginZoomInteraction()
            is UiAction.UpdateZoomTarget -> protocol.updateTargetGlobalZoom(action.globalZoom)
            is UiAction.EndZoomInteraction -> protocol.endZoomInteraction(action.finalGlobalZoom)
            is UiAction.JumpToGlobalZoom -> protocol.jumpToGlobalZoom(action.globalZoom)
            is UiAction.SelectPhysicalLens -> protocol.selectPhysicalLens(action.cameraId, action.lockLens)
            is UiAction.EnableAutoLensSwitching -> protocol.enableAutoLensSwitching()
            is UiAction.SwitchToFrontCamera -> protocol.switchToFrontCamera(action.front)
            is UiAction.ToggleFrontRearCamera -> protocol.toggleFrontRearCamera()

            // ---- 音频 ----
            is UiAction.SetAudioMuted -> {
                prefs.audioMuted = action.muted
                media.setAudioMuted(action.muted)
                schedulePush()
            }
            is UiAction.SetMonitorVolume -> {
                prefs.monitorVolume = action.volume
                media.setMonitorVolume(action.volume)
                schedulePush()
            }

            // ---- 渲染辅助 / LUT ----
            is UiAction.UpdateRenderConfig -> {
                renderConfig = action.config.copy(
                    isRecording = cameraState.isRecording,
                    isSignalLost = isSignalLost(),
                    isFullRangeYuv = false,
                )
                prefs.renderConfig = action.config
                applyRendererConfig(forceRedraw = true)
                schedulePush()
            }
            is UiAction.ResetAssistTools -> {
                renderConfig = RenderConfig.DEFAULT
                prefs.renderConfig = renderConfig
                renderer.clearLut()
                applyRendererConfig(forceRedraw = true)
                schedulePush()
            }
            is UiAction.ImportCubeLut -> importCubeLut(action.uri, action.displayName)
            is UiAction.ClearLut -> {
                renderer.clearLut()
                renderConfig = renderConfig.copy(lutEnabled = false)
                prefs.renderConfig = renderConfig
                applyRendererConfig(forceRedraw = true)
                schedulePush()
            }

            // ---- 诊断 ----
            is UiAction.RefreshDiagnostics -> refreshDiagnostics()
            is UiAction.CopyDiagnosticsReport -> copyDiagnosticsReport()
            is UiAction.ExportDiagnosticsReport -> exportDiagnosticsReport()
            is UiAction.ClearDiagnosticsLogs -> {
                diagnostics.clearLogs()
                logLines = emptyList()
                schedulePush()
            }
        }
    }

    // =====================================================================
    // ProtocolEngine.Listener（主线程）
    // =====================================================================

    override fun onSessionStateChanged(state: SessionState, detail: String?) {
        val prev = sessionState
        sessionState = state
        sessionDetail = detail
        diagnostics.log(DiagLogLevel.INFO, "Session", "state=$state detail=${detail ?: ""}")

        when (state) {
            SessionState.CONNECTING, SessionState.AUTHENTICATING, SessionState.NEGOTIATING -> {
                // 连接尝试中：不清空画面（重连尝试期间保留冻结帧，等待 UI「正在连接相机...」叠层）
            }
            SessionState.CONNECTED -> {
                reconnectAttempt = 0
                lastErrorMessage = null
                val t = pendingTarget
                if (t != null) {
                    val title = cameraTitle(t)
                    prefs.lastCamera = LastCamera(
                        host = t.host,
                        port = t.port,
                        deviceName = t.deviceName ?: cameraState.deviceName ?: cameraState.modelName ?: t.host,
                        modelName = t.modelName ?: cameraState.modelName,
                    )
                    startSessionService(title)
                }
                // 已连上：停止扫描并释放 MulticastLock（省电；连接页再次刷新时会重启）
                if (isDiscovering || discovery.isSearching) {
                    discovery.stopDiscovery()
                    isDiscovering = discovery.isSearching
                    localWifiIp = discovery.localWifiIp()
                }
                if (!previewRequestedForCurrentSession) {
                    previewRequestedForCurrentSession = true
                    diagnostics.info("Session", "Connected -> requesting preview stream per profile (${protocol.previewProfile})")
                    protocol.startPreview(fps = 0, audioChannels = 2)
                }
                debugHooks.onConnected()
            }
            SessionState.PREVIEWING -> {
                previewRequestedForCurrentSession = true
                debugHooks.maybeStartRecordDiagOnPreviewing()
            }
            SessionState.RECONNECTING -> {
                reconnectAttempt++
                previewRequestedForCurrentSession = false
                isSwitchingPreviewProfile = false
                switchingTarget = null
                // 冻结：保留最后一帧，isSignalLost=true → 着色器 0.65 压暗 + UI 冻结横幅/重连胶囊
                diagnostics.warn("Session", "reconnecting attempt=$reconnectAttempt detail=${detail ?: ""}")
            }
            SessionState.DISCONNECTED, SessionState.ERROR -> {
                previewRequestedForCurrentSession = false
                reconnectAttempt = 0
                isSwitchingPreviewProfile = false
                switchingTarget = null
                renderer.resetVideoFrame()
                stopSessionService()
                val wasConnecting = prev == SessionState.CONNECTING || prev == SessionState.AUTHENTICATING ||
                    prev == SessionState.NEGOTIATING
                if (state == SessionState.ERROR) {
                    val msg = detail ?: "连接失败"
                    if (isPinAuthError(msg)) {
                        handlePinAuthFailure(msg)
                    } else {
                        notifyConnectionFailed(msg)
                    }
                } else if (wasConnecting) {
                    notifyConnectionFailed(lastErrorMessage ?: detail ?: "连接失败")
                }
            }
            SessionState.IDLE -> {
                reconnectAttempt = 0
                isSwitchingPreviewProfile = false
                switchingTarget = null
                renderer.resetVideoFrame()
                stopSessionService()
            }
        }
        applyRendererConfig(forceRedraw = true)
        notifySessionObservers(state)
        schedulePush()
    }

    override fun onCameraStateChanged(state: CameraState, propertyId: Int) {
        cameraState = state
        // 相机名称在 Hello/属性同步后才有：更新前台服务通知标题
        if (serviceRunning && !state.deviceName.isNullOrBlank()) {
            val t = pendingTarget
            val title = cameraTitle(t)
            if (title != lastServiceTitle) startSessionService(title)
        }
        applyRendererConfig(forceRedraw = false)
        schedulePush()
    }

    override fun onError(errorCode: Int, message: String) {
        diagnostics.warn("Protocol", "error=$errorCode message=$message")
        lastErrorMessage = message
        if (errorCode == -100) {
            handlePinAuthFailure(message)
            return
        }
        // 连续退避重连期间避免每次重试都弹同一条 Toast
        val now = SystemClock.elapsedRealtime()
        if (message.isNotBlank() && (message != lastErrorToastMsg || now - lastErrorToastAtMs > 5000L)) {
            lastErrorToastMsg = message
            lastErrorToastAtMs = now
            ui?.showToast(message, true)
        }
    }

    override fun onWritePropertyFailed(propertyId: Int, statusCode: Int, reason: String) {
        writeFailCount++
        diagnostics.warn("Protocol", "write property $propertyId failed status=$statusCode reason=$reason")
        ui?.notifyParameterWriteFailed(reason)
        schedulePush()
    }

    override fun onRecordingCommandFailed(isStart: Boolean, statusCode: Int, reason: String) {
        diagnostics.warn("Protocol", "recording ${if (isStart) "start" else "stop"} failed status=$statusCode reason=$reason")
        ui?.showToast(reason, true)
        schedulePush()
    }

    override fun onPreviewSwitchBegan(targetProfile: PreviewProfile) {
        isSwitchingPreviewProfile = true
        switchingTarget = targetProfile
        diagnostics.info("Protocol", "preview switch begin -> $targetProfile")
        schedulePush()
    }

    override fun onPreviewSwitchCompleted(effectiveProfile: PreviewProfile, success: Boolean, reason: String?) {
        isSwitchingPreviewProfile = false
        switchingTarget = null
        // 以协议层当前生效档位为准持久化（成功=新档位；自动回滚=上一档位）
        prefs.previewProfile = protocol.previewProfile
        diagnostics.log(
            if (success) DiagLogLevel.INFO else DiagLogLevel.WARN,
            "Protocol",
            "preview switch completed effective=$effectiveProfile success=$success reason=${reason ?: ""}",
        )
        ui?.notifyPreviewSwitchCompleted(effectiveProfile, success, reason)
        schedulePush()
    }

    override fun onZoomStateChanged(zoomState: ZoomState) {
        this.zoomState = zoomState
        schedulePush()
    }

    override fun onProtocolDiagEvent(message: String) {
        diagnostics.log(DiagLogLevel.INFO, "ProtocolDiag", message)
        if (perfLog.enabled) perfLog.line(message)
    }

    // =====================================================================
    // MediaEngine.Listener（媒体线程 → 主线程）
    // =====================================================================

    override fun onVideoConfig(config: VideoConfig) {
        diagnostics.info(
            "Media",
            "videoConfig codec=${config.codec} ${config.width}x${config.height} sps=${config.sps.size}B pps=${config.pps.size}B vps=${config.vps?.size ?: 0}B",
        )
    }

    override fun onAccessUnit(au: AccessUnit) = Unit

    override fun onPreviewStreamRecovered(width: Int, height: Int) {
        mainHandler.post {
            diagnostics.info("Media", "preview stream recovered ${width}x${height}")
            protocol.notifyPreviewStreamRecovered()
        }
    }

    override fun onAudioLevels(levels: AudioLevels) {
        mainHandler.post {
            audioLevels = levels
            schedulePush()
        }
    }

    override fun onMediaStats(stats: MediaStats) {
        mainHandler.post {
            mediaStats = stats
            schedulePush()
        }
    }

    override fun onMediaStateChanged(state: WebRtcState, detail: String?) {
        mainHandler.post {
            diagnostics.log(
                if (state == WebRtcState.FAILED) DiagLogLevel.WARN else DiagLogLevel.INFO,
                "Media",
                "webrtc state=$state detail=${detail ?: ""}",
            )
        }
    }

    override fun onMediaDiagEvent(message: String) {
        diagnostics.log(DiagLogLevel.INFO, "MediaDiag", message)
        if (perfLog.enabled) perfLog.line(message)
    }

    // =====================================================================
    // MonitorRenderer.Listener（主线程）
    // =====================================================================

    override fun onHistogramUpdated(bins: IntArray) {
        ui?.updateHistogram(bins)
    }

    override fun onWaveformUpdated(grid: IntArray) {
        ui?.updateWaveform(grid)
    }

    override fun onLutLoadFailed(message: String) {
        ui?.showToast(message, true)
    }

    override fun onRendererStateChanged(ready: Boolean, error: String?) {
        if (error != null) {
            diagnostics.warn("Render", "renderer error: $error")
            ui?.showToast(error, true)
        }
    }

    // =====================================================================
    // CameraDiscovery.Listener（主线程）
    // =====================================================================

    override fun onCamerasUpdated(cameras: List<DiscoveredCamera>) {
        discoveredCameras = cameras
        isDiscovering = discovery.isSearching
        localWifiIp = discovery.localWifiIp()
        schedulePush()
    }

    override fun onDiscoveryError(message: String) {
        diagnostics.warn("Discovery", message)
        isDiscovering = discovery.isSearching
        ui?.showToast(message, true)
        schedulePush()
    }

    // =====================================================================
    // 音量键 / 静音（Activity 硬件按键回调；主线程）
    // =====================================================================

    /** 音量键调节独立监听音量（0..1）；上调时如处于静音则自动取消静音。返回新音量。 */
    fun adjustMonitorVolume(delta: Float): Float {
        val next = (prefs.monitorVolume + delta).coerceIn(0f, 1f)
        prefs.monitorVolume = next
        media.setMonitorVolume(next)
        if (prefs.audioMuted && delta > 0f) {
            prefs.audioMuted = false
            media.setAudioMuted(false)
        }
        val pct = (next * 100f).roundToInt()
        ui?.showToast(L10n.string(app, "x.monitor_volume", pct), false)
        diagnostics.info("Audio", "monitor volume -> $pct% via key")
        schedulePush()
        return next
    }

    /** 音量静音键切换静音（解码/电平继续）。返回新静音状态。 */
    fun toggleAudioMuted(): Boolean {
        val next = !prefs.audioMuted
        prefs.audioMuted = next
        media.setAudioMuted(next)
        ui?.showToast(L10n.string(app, if (next) "x.audio_muted_toast" else "x.audio_unmuted_toast"), false)
        schedulePush()
        return next
    }

    // =====================================================================
    // 内部实现
    // =====================================================================

    private fun startDiscoveryNow() {
        localWifiIp = discovery.localWifiIp()
        discovery.startDiscovery()
        isDiscovering = discovery.isSearching
        diagnostics.info("Discovery", "startup discovery started (searching=$isDiscovering, localIp=${localWifiIp ?: "--"})")
    }

    private fun startConnectInternal(
        host: String,
        port: Int,
        deviceName: String?,
        modelName: String?,
        pin: String?,
        savePin: Boolean,
        auto: Boolean,
    ) {
        val h = host.trim()
        if (h.isEmpty()) return
        val p = if (port > 0) port else CameraDiscovery.DEFAULT_PORT
        pendingTarget = PendingTarget(h, p, deviceName, modelName)
        val resolvedPin = pin?.takeIf { it.isNotBlank() } ?: pinStore.getPin(h)
        if (resolvedPin == null) {
            ui?.showPinPrompt(h, p, deviceName, null)
            return
        }
        if (savePin && !pin.isNullOrBlank()) pinStore.savePin(h, resolvedPin)
        lastErrorMessage = null
        previewRequestedForCurrentSession = false
        reconnectAttempt = 0
        protocol.autoReconnect = prefs.autoReconnect
        protocol.previewProfile = prefs.previewProfile
        renderer.resetVideoFrame()
        diagnostics.info("Session", "connect -> $h:$p (auto=$auto, savedPin=${pinStore.hasPin(h)})")
        protocol.connect(ConnectionRequest(host = h, port = p, pin = resolvedPin, deviceName = deviceName, modelName = modelName))
    }

    private fun isSignalLost(): Boolean = sessionState == SessionState.RECONNECTING

    private fun effectiveRenderConfig(): RenderConfig = renderConfig.copy(
        isRecording = cameraState.isRecording,
        isSignalLost = isSignalLost(),
        isFullRangeYuv = false,
    )

    private fun applyRendererConfig(forceRedraw: Boolean) {
        val cfg = effectiveRenderConfig()
        if (!forceRedraw && cfg.isRecording == lastRendererRecording && cfg.isSignalLost == lastRendererSignalLost) return
        lastRendererRecording = cfg.isRecording
        lastRendererSignalLost = cfg.isSignalLost
        renderer.applyConfig(cfg)
        renderer.renderCurrentFrame()
    }

    private fun cameraTitle(t: PendingTarget?): String {
        val name = cameraState.slateName?.takeIf { it.isNotBlank() }
            ?: t?.deviceName?.takeIf { it.isNotBlank() }
            ?: cameraState.deviceName?.takeIf { it.isNotBlank() }
            ?: cameraState.modelName?.takeIf { it.isNotBlank() }
            ?: t?.host
            ?: "CineMonitor"
        return name
    }

    private fun startSessionService(title: String) {
        lastServiceTitle = title
        serviceRunning = true
        CameraSessionService.start(app, title)
    }

    private fun stopSessionService() {
        if (!serviceRunning) return
        serviceRunning = false
        lastServiceTitle = null
        CameraSessionService.stop(app)
    }

    private fun isPinAuthError(message: String): Boolean {
        val lower = message.lowercase(Locale.ROOT)
        return lower.contains("pin") || message.contains("密码") || message.contains("认证") ||
            lower.contains("auth") || message.contains("-100")
    }

    /** PIN 认证失败（-100）：协议最终状态 ERROR("PIN 认证失败") 与 onError(-100) 可能先后到达，去重只提示一次。 */
    private fun handlePinAuthFailure(message: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastPinFailNotifyMs < 1500L) return
        lastPinFailNotifyMs = now
        val host = pendingTarget?.host ?: prefs.lastCamera?.host
        if (host != null) {
            // 清除已保存的错误 PIN，避免自动连接/重试反复使用错误凭据（Android 侧安全改进，iPad 保留旧 PIN）
            val had = pinStore.hasPin(host)
            pinStore.deletePin(host)
            diagnostics.warn("Session", "PIN auth failed for $host (clearedSavedPin=$had)")
        }
        ui?.notifyPinAuthFailed(message)
        schedulePush()
    }

    private fun notifyConnectionFailed(reason: String) {
        val t = pendingTarget
        val host = t?.host ?: prefs.lastCamera?.host ?: ""
        val port = t?.port ?: prefs.lastCamera?.port ?: CameraDiscovery.DEFAULT_PORT
        val dev = t?.deviceName ?: prefs.lastCamera?.deviceName
        diagnostics.warn("Session", "connection failed: $reason ($host:$port)")
        ui?.notifyConnectionFailed(reason, host, port, dev)
    }

    private fun importCubeLut(uriString: String, displayName: String) {
        try {
            val uri = Uri.parse(uriString)
            val safeName = displayName.substringAfterLast('/').ifBlank { "lut.cube" }
                .replace(Regex("[^A-Za-z0-9._-]"), "_")
                .let { if (it.endsWith(".cube", ignoreCase = true)) it else "$it.cube" }
            val dir = File(app.filesDir, "LUTs").apply { mkdirs() }
            val out = File(dir, safeName)
            val srcFile = if (uri.scheme == "file") uri.path?.let { File(it) } else null
            val sameFile = srcFile != null && try {
                srcFile.canonicalPath == out.canonicalPath
            } catch (_: Throwable) {
                false
            }
            if (!sameFile) {
                app.contentResolver.openInputStream(uri)?.use { input ->
                    out.outputStream().use { o -> input.copyTo(o) }
                } ?: throw IOException("无法读取所选的 .cube 文件")
            } else if (!out.isFile) {
                throw IOException("LUT 文件不存在")
            }
            if (renderer.loadCubeLutFile(safeName, out)) {
                renderConfig = renderConfig.copy(lutEnabled = true)
                prefs.renderConfig = renderConfig
                applyRendererConfig(forceRedraw = true)
                diagnostics.info("LUT", "imported $safeName (${out.length()}B)")
            }
        } catch (t: Throwable) {
            diagnostics.warn("LUT", "import failed: ${t.message}")
            ui?.showToast(t.message ?: "LUT 导入失败", true)
        }
        schedulePush()
    }

    private fun refreshDiagnostics() {
        logLines = diagnostics.allLogLines()
        sampleDiagnostics()
        schedulePush()
    }

    private fun copyDiagnosticsReport() {
        val report = diagnostics.generateFormattedReport(prefs.language)
        try {
            val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("CineMonitor Diagnostic Report", report))
            ui?.showToast(L10n.string(app, "toast.report_copied"), false)
            diagnostics.info("Diag", "report copied to clipboard (${report.length} chars)")
        } catch (t: Throwable) {
            ui?.showToast(t.message ?: "复制失败", true)
        }
        logLines = diagnostics.allLogLines()
        schedulePush()
    }

    private fun exportDiagnosticsReport() {
        val report = diagnostics.generateFormattedReport(prefs.language)
        val fileName = "cinemonitor-report-${System.currentTimeMillis()}.txt"
        var shared = false
        try {
            val dir = File(app.filesDir, "diagnostics").apply { mkdirs() }
            val file = File(dir, fileName)
            file.writeText(report, Charsets.UTF_8)
            val uri = FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", file)
            shared = shareReportUri(uri)
            if (shared) diagnostics.info("Diag", "report exported via FileProvider: ${file.name}")
        } catch (t: Throwable) {
            diagnostics.warn("Diag", "FileProvider export failed: ${t.message}")
        }
        if (!shared) {
            try {
                val uri = saveReportToMediaStore(fileName, report)
                if (uri != null) {
                    shared = shareReportUri(uri)
                    diagnostics.info("Diag", "report exported via MediaStore Downloads: $uri")
                }
            } catch (t: Throwable) {
                diagnostics.warn("Diag", "MediaStore export failed: ${t.message}")
            }
        }
        if (!shared) ui?.showToast("导出失败", true)
        schedulePush()
    }

    private fun shareReportUri(uri: Uri): Boolean = try {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "CineMonitor Diagnostic Report")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        app.startActivity(chooser)
        true
    } catch (t: Throwable) {
        diagnostics.warn("Diag", "share intent failed: ${t.message}")
        false
    }

    /** Android 10+ MediaStore Downloads 兜底写入（无需存储权限）；失败返回 null。 */
    private fun saveReportToMediaStore(fileName: String, report: String): Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val resolver = app.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/CineMonitor")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
        try {
            resolver.openOutputStream(uri)?.use { it.write(report.toByteArray(Charsets.UTF_8)) }
                ?: throw IOException("openOutputStream returned null")
            val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            return uri
        } catch (t: Throwable) {
            try {
                resolver.delete(uri, null, null)
            } catch (_: Throwable) {
            }
            throw t
        }
    }

    /** 1Hz 分桶遥测：汇总协议/媒体/渲染/系统资源到诊断快照；debug 诊断开启时追加 [PERF]/[DIAG] 落盘。 */
    private fun sampleDiagnostics() {
        val ms = mediaStats
        val ps = ms.pipeline
        val rs = renderer.stats()
        val base = diagnostics.currentSnapshot()
        val t = pendingTarget
        val snap: DiagnosticSnapshot = base.copy(
            protocolPath = "Blackmagic Remote v5.0 (WS + WebRTC)",
            codecPath = when (ms.activeVideoCodec) {
                MediaVideoCodec.HEVC -> "HEVC Main (MediaCodec) + Opus 48kHz Stereo"
                MediaVideoCodec.H264 -> "H.264 (MediaCodec) + Opus 48kHz Stereo"
                MediaVideoCodec.UNKNOWN -> ""
            },
            cameraName = cameraState.deviceName ?: cameraState.slateName ?: t?.deviceName ?: "--",
            cameraHost = t?.host ?: prefs.lastCamera?.host ?: "--",
            sessionStateText = sessionStateLabel(sessionState),
            videoWidth = if (ms.videoWidth > 0) ms.videoWidth else cameraState.videoWidth,
            videoHeight = if (ms.videoHeight > 0) ms.videoHeight else cameraState.videoHeight,
            effectiveFps = ms.videoFps,
            bitrateMbps = (ms.videoBitrateKbps + ms.audioBitrateKbps) / 1000.0,
            rttMs = ms.rttMs.roundToInt(),
            udpPacketsRx = ps.udpPacketsRx,
            srtpOk = ps.srtpOk,
            srtpFail = ps.srtpFail,
            rtpVideoRx = ps.rtpVideoRx,
            rtpSeqGaps = ps.rtpSeqGaps,
            rtpReordered = ps.rtpReordered,
            rtpDuplicates = ps.rtpDuplicates,
            auAssembledOk = ps.auAssembledOk,
            auDroppedIncomplete = ps.auDroppedIncomplete,
            auDroppedWaitingIrap = ps.auDroppedWaitingIrap,
            auDroppedBackpressure = ps.auDroppedBackpressure,
            framesSent = ps.framesSent,
            framesOut = ps.framesOut,
            framesCorrupt = ps.framesCorrupt,
            decodeAvgMs = ps.decodeAvgMs,
            decodeP95Ms = ps.decodeP95Ms,
            decodeMaxMs = ps.decodeMaxMs,
            renderAvgMs = rs.avgRenderMs,
            pliSentCount = ps.pliSentCount,
            audioFramesRx = ps.audioFramesRx,
            audioUnderruns = ps.audioUnderruns,
            audioOverruns = ps.audioOverruns,
            cpuPercent = cpuSampler.sample(),
            rssMb = ProcessCpuSampler.readRssMb(),
            uptimeSeconds = ProcessCpuSampler.uptimeSeconds(),
        )
        diagnostics.updateSnapshot(snap)
        if (perfLog.enabled) emitPerfAndDiagLines(ms, rs, snap)
    }

    private fun sessionStateLabel(s: SessionState): String = when (s) {
        SessionState.IDLE -> "Idle"
        SessionState.CONNECTING -> "Connecting"
        SessionState.AUTHENTICATING -> "Authenticating"
        SessionState.NEGOTIATING -> "Negotiating"
        SessionState.CONNECTED -> "Connected"
        SessionState.PREVIEWING -> "Previewing"
        SessionState.RECONNECTING -> "Reconnecting"
        SessionState.DISCONNECTED -> "Disconnected"
        SessionState.ERROR -> "Error"
    }

    private fun emitPerfAndDiagLines(ms: MediaStats, rs: com.dsh.cinemonitor.render.RenderStats, snap: DiagnosticSnapshot) {
        try {
            val p = ms.pipeline
            val bitrate = (ms.videoBitrateKbps + ms.audioBitrateKbps) / 1000.0
            perfLog.line(
                String.format(
                    Locale.US,
                    "[PERF] state=%s fps=%.1f res=%dx%d render_avg=%.2f bitrate=%.2f rss=%.1f cpu=%.1f " +
                        "net(udp=%d srtpOk=%d srtpFail=%d vRtp=%d gaps=%d reord=%d dup=%d wrap=%d) " +
                        "au(ok=%d inc=%d irap=%d bp=%d) " +
                        "dec(sent=%d out=%d corrupt=%d avg=%.2f p95=%.2f max=%.2f q=%d) " +
                        "recov(pli=%d avg=%.0f max=%.0f) aud(rx=%d und=%d ovr=%d)",
                    sessionState.name, ms.videoFps, snap.videoWidth, snap.videoHeight, rs.avgRenderMs, bitrate, snap.rssMb, snap.cpuPercent,
                    p.udpPacketsRx, p.srtpOk, p.srtpFail, p.rtpVideoRx, p.rtpSeqGaps, p.rtpReordered, p.rtpDuplicates, p.rtpSeqWraps,
                    p.auAssembledOk, p.auDroppedIncomplete, p.auDroppedWaitingIrap, p.auDroppedBackpressure,
                    p.framesSent, p.framesOut, p.framesCorrupt, p.decodeAvgMs, p.decodeP95Ms, p.decodeMaxMs, p.decodeQueueDepth,
                    p.pliSentCount, p.keyframeRecoveryAvgMs, p.keyframeRecoveryMaxMs,
                    p.audioFramesRx, p.audioUnderruns, p.audioOverruns,
                ),
            )
            val pd = protocol.consumeDiagSnapshot()
            val md = media.consumeMediaDiagSnapshot()
            val hist = StringBuilder()
            for (i in pd.propertyHistogram.indices) {
                if (pd.propertyHistogram[i] > 0) hist.append(i).append(':').append(pd.propertyHistogram[i]).append(',')
            }
            val avgAu = if (md.auCount > 0) md.auBytesSum.toDouble() / md.auCount else 0.0
            val diag = String.format(
                Locale.US,
                "[DIAG] dc(total=%d read=%d chg=%d recState=%d recFmt=%d other=%d framesDropEvt=%d lastFramesDrop=%d sdpReq=%d) " +
                    "ph[%s] stream(ssrcChg=%d ptChg=%d seqReset=%d srtpFail=%d replayOld=%d sdpReneg=%d decReset=%d bp=%d engPli=%d resChg=%d) " +
                    "au(cnt=%d avgB=%.0f maxB=%d maxPending=%d) now(ssrc=%d seq=%d pt=%d)",
                pd.totalMessages, pd.readPropResp, pd.propChanged, pd.recordingStateMsgs, pd.recordingFormatMsgs,
                pd.otherPropMsgs, pd.framesDroppedEvents, pd.lastFramesDropped, pd.sdpRequests,
                if (hist.isEmpty()) "-" else hist.toString(),
                md.ssrcChanges, md.payloadTypeChanges, md.seqResets, md.srtpFailCount, md.srtpReplayOldCount,
                md.sdpRenegotiations, md.decoderResets, md.bpDrops, md.enginePliSent, md.resChanges,
                md.auCount, avgAu, md.maxAuBytes, md.maxPending, md.lastSsrc, md.lastSeq, md.lastVideoPt,
            )
            perfLog.line(diag)
            diagnostics.info("Diag", diag)
        } catch (_: Throwable) {
        }
    }

    private fun buildState(): MonitorUiState = MonitorUiState(
        sessionState = sessionState,
        sessionDetail = sessionDetail,
        cameraState = cameraState,
        zoomState = zoomState,
        mediaStats = mediaStats,
        audioLevels = audioLevels,
        renderConfig = effectiveRenderConfig(),
        settings = prefs.snapshot(),
        discoveredCameras = discoveredCameras,
        isDiscovering = isDiscovering,
        localWifiIp = localWifiIp,
        reconnectAttempt = reconnectAttempt,
        isSwitchingPreviewProfile = isSwitchingPreviewProfile,
        switchingTargetProfile = switchingTarget,
        activePreviewProfile = protocol.previewProfile,
        diagnosticSnapshot = diagnostics.currentSnapshot(),
        diagnosticLogLines = logLines,
        appVersionName = BuildConfig.VERSION_NAME,
        nativeEngineVersion = nativeEngineVersion,
    )

    private fun schedulePush() {
        if (!stateScheduled.compareAndSet(false, true)) return
        mainHandler.post {
            stateScheduled.set(false)
            ui?.render(buildState())
        }
    }

    // =====================================================================
    // 优雅退场 / 释放
    // =====================================================================

    /**
     * 进程退出钩子（`Runtime.addShutdownHook` / SIGTERM 尽力而为路径；对齐 iPad AppDelegate SIGTERM 处理）。
     * 可在任意线程调用：停止发现 → 若调试自动录制在录则停录 → `protocol.disconnect(clean=true)`
     * （DisconnectEvent → 150ms → 关 DC → 100ms → 关 PC）→ 等待 350ms → 释放 GPU/媒体/协议。
     * **不清理** `lastCamera` / PIN / 偏好（保留可重连状态）。
     */
    fun shutdownCleanlyForProcessExit() {
        if (shuttingDown) return
        shuttingDown = true
        try {
            mainHandler.removeCallbacks(ticker)
        } catch (_: Throwable) {
        }
        try {
            diagnostics.info("App", "shutdownCleanly: graceful exit requested")
        } catch (_: Throwable) {
        }
        try {
            debugHooks.onShutdown()
        } catch (_: Throwable) {
        }
        try {
            perfLog.line("[SHUTDOWN] graceful_exit")
        } catch (_: Throwable) {
        }
        try {
            discovery.stopDiscovery()
        } catch (_: Throwable) {
        }
        try {
            protocol.disconnect(clean = true)
        } catch (_: Throwable) {
        }
        try {
            CameraSessionService.stop(app)
        } catch (_: Throwable) {
        }
        // 给协议层 150ms 关 DC + 100ms 关 PC 的时间窗
        try {
            Thread.sleep(350L)
        } catch (_: Throwable) {
        }
        try {
            renderer.releaseTransientResources()
        } catch (_: Throwable) {
        }
        try {
            renderer.release()
        } catch (_: Throwable) {
        }
        try {
            media.release()
        } catch (_: Throwable) {
        }
        try {
            protocol.release()
        } catch (_: Throwable) {
        }
        try {
            Thread.sleep(80L)
        } catch (_: Throwable) {
        }
        try {
            perfLog.close()
        } catch (_: Throwable) {
        }
    }

    /** 应用退出/测试收尾：释放全部线程与资源（正常生命周期中会话随进程常驻）。 */
    fun release() {
        shuttingDown = true
        mainHandler.removeCallbacksAndMessages(null)
        debugHooks.cancelAll()
        networkMonitor?.stop()
        networkMonitor = null
        ui = null
        try {
            debugHooks.onShutdown()
        } catch (_: Throwable) {
        }
        stopSessionService()
        discovery.stopDiscovery()
        protocol.release()
        media.release()
        renderer.release()
        perfLog.close()
    }

    companion object {
        @Volatile
        private var instance: SessionController? = null

        fun get(app: Application): SessionController =
            instance ?: synchronized(this) {
                instance ?: SessionController(app, AppGraph.get(app)).also { instance = it }
            }
    }
}
