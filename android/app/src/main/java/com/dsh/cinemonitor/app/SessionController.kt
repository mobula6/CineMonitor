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
import android.system.Os
import android.system.OsConstants
import android.util.Log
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
import com.dsh.cinemonitor.media.DecodeBackend
import com.dsh.cinemonitor.media.MediaEngine
import com.dsh.cinemonitor.media.MediaStats
import com.dsh.cinemonitor.media.MediaTelemetryMath
import com.dsh.cinemonitor.media.MediaVideoCodec
import com.dsh.cinemonitor.media.NativeWebRtc
import com.dsh.cinemonitor.media.VideoConfig
import com.dsh.cinemonitor.media.WebRtcState
import com.dsh.cinemonitor.protocol.CameraDiscovery
import com.dsh.cinemonitor.protocol.CameraState
import com.dsh.cinemonitor.protocol.ConnectionPhase
import com.dsh.cinemonitor.protocol.ConnectionRequest
import com.dsh.cinemonitor.protocol.ConnectionStep
import com.dsh.cinemonitor.protocol.DiscoveredCamera
import com.dsh.cinemonitor.protocol.SharedPrefsLastCameraMemory
import com.dsh.cinemonitor.protocol.PreviewProfile
import com.dsh.cinemonitor.protocol.ProtocolEngine
import com.dsh.cinemonitor.protocol.RemoteControllerEngine
import com.dsh.cinemonitor.protocol.RemoteVideoCodec
import com.dsh.cinemonitor.protocol.SessionState
import com.dsh.cinemonitor.protocol.WriteErrorCode
import com.dsh.cinemonitor.protocol.WriteFailureInfo
import com.dsh.cinemonitor.protocol.ZoomState
import com.dsh.cinemonitor.render.MonitorRenderer
import com.dsh.cinemonitor.render.RenderConfig
import com.dsh.cinemonitor.render.RenderMath
import com.dsh.cinemonitor.settings.AppLanguage
import com.dsh.cinemonitor.settings.LastCamera
import com.dsh.cinemonitor.settings.SharedPrefsAppSettings
import com.dsh.cinemonitor.ui.CmMotion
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

private const val KEY_LAST_CAMERA_MANUAL = "CM_LastCameraExplicitManual"
private const val AUTO_CONNECT_DISCOVERY_WAIT_MS = 15_000L

/**
 * 一次连接目标的来源信息（主线程/协议重连解析共享只读快照）。
 * manual=true 表示用户手动输入的 host:port（或发现列表中的手动条目），重连/重试不得改写成 SRV 端口。
 */
internal data class SessionTarget(
    val host: String,
    val port: Int,
    val deviceName: String?,
    val modelName: String?,
    val manual: Boolean,
    val cameraKey: String?,
)

/** 纯函数连接目标策略：自动连接资格、发现匹配与手动重试端点选择。 */
internal object SessionConnectPolicy {
    fun targetForDiscovered(
        camera: DiscoveredCamera,
        cameras: List<DiscoveredCamera> = emptyList(),
    ): SessionTarget {
        val key = normalize(camera.cameraKey)
        val latest = if (key != null) {
            cameras.lastOrNull {
                it.isManual == camera.isManual && normalize(it.cameraKey) == key
            }
        } else {
            null
        }
        val c = latest ?: camera
        val host = c.host.trim()
        val name = c.displayName.trim().takeIf { it.isNotEmpty() }
            ?: c.slateName?.trim()?.takeIf { it.isNotEmpty() }
            ?: host
        return SessionTarget(
            host = host,
            port = validPort(c.port),
            deviceName = name,
            modelName = c.modelName,
            manual = c.isManual,
            cameraKey = c.cameraKey.trim().takeIf { it.isNotEmpty() },
        )
    }

    /**
     * UI 的 ConnectManual 同时承载「手动输入 host/port」和失败卡片的「重试」。
     * 手动输入始终保留用户端口；发现来源的重试则优先刷新到同一台相机最新的 SRV 端点。
     */
    fun targetForManualConnect(
        host: String,
        port: Int,
        deviceName: String?,
        previous: SessionTarget?,
        cameras: List<DiscoveredCamera>,
    ): SessionTarget {
        val h = host.trim()
        val name = deviceName?.trim()?.takeIf { it.isNotEmpty() }
        val typedPort = port.takeIf { it in 1..65535 }
        val manualForm = name == null || name.equals(h, ignoreCase = true)
        val prev = previous

        if (prev != null && prev.manual) {
            if (prev.host.equals(h, ignoreCase = true)) {
                return prev.copy(
                    port = typedPort ?: prev.port,
                    deviceName = if (manualForm) prev.deviceName else name ?: prev.deviceName,
                )
            }
            // 用户在手动表单里改成了另一台 host：按新的显式手动目标处理，不继承旧相机身份。
            return SessionTarget(
                host = h,
                port = typedPort ?: CameraDiscovery.DEFAULT_PORT,
                deviceName = name ?: h,
                modelName = null,
                manual = true,
                cameraKey = null,
            )
        }

        if (prev != null && isRetryOfDiscovered(prev, h, name, typedPort, manualForm)) {
            val match = matchDiscoveredTarget(
                host = prev.host,
                cameraKey = prev.cameraKey,
                deviceName = prev.deviceName,
                cameras = cameras,
                includeManual = false,
            ) ?: matchDiscoveredTarget(
                host = h,
                cameraKey = prev.cameraKey,
                deviceName = prev.deviceName ?: name,
                cameras = cameras,
                includeManual = false,
            )
            if (match != null) return targetForDiscovered(match, cameras)
            // 相机暂时离线：保留内存中已刷新的目标，不能倒退回 UI 失败卡片里的旧端口。
            return prev.copy(deviceName = prev.deviceName ?: name)
        }

        if (manualForm) {
            return SessionTarget(
                host = h,
                port = typedPort ?: CameraDiscovery.DEFAULT_PORT,
                deviceName = name ?: h,
                modelName = null,
                manual = true,
                cameraKey = null,
            )
        }

        val match = matchDiscoveredTarget(
            host = h,
            cameraKey = null,
            deviceName = name,
            cameras = cameras,
            includeManual = false,
        )
        if (match != null) return targetForDiscovered(match, cameras)
        return SessionTarget(
            host = h,
            port = typedPort ?: CameraDiscovery.DEFAULT_PORT,
            deviceName = name,
            modelName = null,
            manual = false,
            cameraKey = null,
        )
    }

    /** 仅刷新同一台发现相机的 endpoint；相机离线或身份不明确时保留旧目标。 */
    fun refreshDiscoveredTarget(
        previous: SessionTarget,
        cameras: List<DiscoveredCamera>,
    ): SessionTarget {
        if (previous.manual) return previous
        val match = matchDiscoveredTarget(
            host = previous.host,
            cameraKey = previous.cameraKey,
            deviceName = previous.deviceName,
            cameras = cameras,
            includeManual = false,
        ) ?: return previous
        return targetForDiscovered(match, cameras)
    }

    /**
     * 匹配同一台相机：
     * 服务标识存在时只接受相同标识，防止同型号或同名设备误连。
     * 旧记录没有标识时只接受原地址及兼容的设备名。
     */
    fun matchDiscoveredTarget(
        host: String,
        cameraKey: String?,
        deviceName: String?,
        cameras: List<DiscoveredCamera>,
        includeManual: Boolean = true,
    ): DiscoveredCamera? {
        val candidates = if (includeManual) cameras else cameras.filter { !it.isManual }
        if (candidates.isEmpty()) return null
        val cleanHost = normalizeHost(host)
        val key = normalize(cameraKey)
        val targetName = normalizeText(deviceName)
        val isManualKey = key?.startsWith("manual-", ignoreCase = true) == true

        if (key != null && !isManualKey) {
            return candidates.firstOrNull { normalize(it.cameraKey) == key }
        }
        if (key != null && isManualKey && includeManual) {
            return candidates.firstOrNull { normalize(it.cameraKey) == key }
        }

        if (cleanHost != null) {
            val hostMatches = candidates.filter { normalizeHost(it.host) == cleanHost }
            if (hostMatches.isNotEmpty()) {
                if (targetName == null || targetName == cleanHost) return hostMatches.first()
                hostMatches.firstOrNull { cameraMatchesName(it, targetName) }?.let { return it }
                return null
            }
        }

        return null
    }

    /**
     * 自动连接资格：
     * - 明确手动记录：允许按记录里的 host/port 自动连接（即使当前离线/未扫描到）；
     * - 发现来源记录：必须当前仍在发现列表中匹配到同一台相机，并采用最新 host/SRV 端口；
     * - 旧版本无来源标记且未发现的记录视为不满足条件，不自动发起连接，也不弹窗阻挡用户选择。
     */
    fun targetForAutoConnect(
        last: LastCamera,
        manualRecord: Boolean,
        savedKey: String?,
        cameras: List<DiscoveredCamera>,
    ): SessionTarget? {
        val host = last.host.trim()
        if (host.isEmpty()) return null
        val explicitManual = manualRecord || isExplicitManualRecord(false, savedKey)
        if (explicitManual) {
            return SessionTarget(
                host = host,
                port = validPort(last.port),
                deviceName = last.deviceName,
                modelName = last.modelName,
                manual = true,
                cameraKey = savedKey?.trim()?.takeIf { it.startsWith("manual-", ignoreCase = true) },
            )
        }
        val match = matchDiscoveredTarget(
            host = host,
            cameraKey = savedKey,
            deviceName = last.deviceName,
            cameras = cameras,
            includeManual = false,
        ) ?: return null
        return targetForDiscovered(match, cameras)
    }

    fun isExplicitManualRecord(flag: Boolean, savedKey: String?): Boolean =
        flag || savedKey?.trim()?.startsWith("manual-", ignoreCase = true) == true

    private fun isRetryOfDiscovered(
        previous: SessionTarget,
        host: String,
        name: String?,
        typedPort: Int?,
        manualForm: Boolean,
    ): Boolean {
        val prevHost = normalizeHost(previous.host)
        val newHost = normalizeHost(host)
        val prevName = normalizeText(previous.deviceName)
        val newName = normalizeText(name)
        val sameName = prevName != null && newName != null && prevName == newName
        if (prevHost != null && prevHost == newHost) {
            if (!manualForm) return true
            if (sameName) return true
            if (prevName != null && prevName == prevHost) {
                return typedPort == null || typedPort == previous.port
            }
            return false
        }
        // 失败卡片重试可能仍带着旧 host，但名称仍是上一台已发现相机。
        return sameName && !manualForm
    }

    private fun cameraMatchesName(camera: DiscoveredCamera, targetName: String): Boolean {
        if (cameraExactName(camera, targetName)) return true
        val base = normalizeText(camera.displayName.substringBefore(" ("))
        return base != null && base == targetName
    }

    private fun cameraExactName(camera: DiscoveredCamera, targetName: String): Boolean {
        val names = listOf(
            normalizeText(camera.displayName),
            normalizeText(camera.slateName),
            normalizeText(camera.modelName),
        )
        return names.any { it != null && it == targetName }
    }

    private fun normalize(value: String?): String? =
        value?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }

    private fun normalizeHost(value: String?): String? = normalize(value)

    private fun normalizeText(value: String?): String? =
        normalize(value)?.replace(Regex("""\s+"""), " ")

    private fun validPort(port: Int): Int =
        if (port in 1..65535) port else CameraDiscovery.DEFAULT_PORT
}

/** 凭据判定纯函数：新 PIN 仅认证成功后保存；失败只清除确实使用且被拒的已存 PIN。 */
internal object SessionCredentialPolicy {
    fun resolvePin(suppliedPin: String?, savedPin: String?): String? =
        suppliedPin?.takeIf { it.isNotBlank() } ?: savedPin?.takeIf { it.isNotBlank() }

    fun shouldPersistAfterAuth(savePin: Boolean, suppliedPin: String?): Boolean =
        savePin && !suppliedPin.isNullOrBlank()

    fun shouldDeleteStoredOnAuthFailure(savedPin: String?, attemptedPin: String?): Boolean =
        !savedPin.isNullOrBlank() && !attemptedPin.isNullOrBlank() && savedPin == attemptedPin
}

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
 *    （发送退场消息后异步关闭 DC 和 PC）；进程 SIGTERM/退出钩子 → [shutdownCleanlyForProcessExit]；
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
    private val metaPrefs = app.getSharedPreferences(SharedPrefsAppSettings.PREFS_NAME, Context.MODE_PRIVATE)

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
    /** P1-9 纯净模式（会话级，不持久化）：仅渲染器/Scope 使用 clean 配置副本。 */
    private var cleanFeedActive: Boolean = false
    private var pendingTarget: SessionTarget? = null
    private var previewRequestedForCurrentSession = false
    private var retriedMissingStream = false
    private var previewGeneration = 0

    // A successful control handshake does not prove that a video frame has arrived.
    private fun watchFirstFrame(generation: Int, baseline: Long, attempt: Int = 0) {
        mainHandler.postDelayed({
            if (shuttingDown || generation != previewGeneration ||
                !previewRequestedForCurrentSession || media.decodedFrameCount != baseline ||
                (sessionState != SessionState.CONNECTED && sessionState != SessionState.PREVIEWING)
            ) return@postDelayed
            if (isSwitchingPreviewProfile || lastAttachedSurface == null) {
                watchFirstFrame(generation, baseline, attempt)
            } else if (attempt < 2) {
                diagnostics.warn("Session", "No decoded frame, preview retry ${attempt + 1}")
                if (attempt == 0) {
                    media.requestKeyFrame()
                } else {
                    protocol.stopPreview()
                    // Keep stop/start apart. A queued retry belongs to this stream only.
                    mainHandler.postDelayed({
                        if (!shuttingDown && generation == previewGeneration &&
                            previewRequestedForCurrentSession && media.decodedFrameCount == baseline &&
                            !isSwitchingPreviewProfile && sessionState == SessionState.CONNECTED
                        ) protocol.startPreview(fps = 0, audioChannels = 2)
                    }, 550L)
                }
                watchFirstFrame(generation, baseline, attempt + 1)
            } else {
                previewGeneration++
                if (!retriedMissingStream && !cameraState.isRecording && protocol.retryMissingStream()) {
                    retriedMissingStream = true
                    diagnostics.warn("Session", "No decoded frame after preview retries, releasing session once")
                    return@postDelayed
                }
                val message = L10n.string(app, "conn.no_video")
                lastErrorMessage = message
                pendingTimeoutToError = true
                protocol.disconnect(clean = true)
                notifyConnectionFailed(message)
            }
        }, if (attempt == 0) 4000L else 5000L)
    }
    private var autoConnectAttempted = false
    private var currentConnectIsAuto = false
    private var pendingAutoConnectLast: LastCamera? = null
    private var pendingAutoConnectDeadline: Runnable? = null
    /** 新输入的 PIN 仅保存在内存，待本会话认证成功（CONNECTED）后才写入 PinStore。 */
    private var pendingPinToSave: String? = null
    private var pendingPinHost: String? = null
    /** 本次协议尝试实际使用的凭据，用于认证失败时只清除被拒的已存 PIN，不误删旧有效凭据。 */
    private var attemptedPinHost: String? = null
    private var attemptedPin: String? = null
    /** 抢占自动连接时主动 disconnect(clean=true) 产生的 DISCONNECTED 不得覆盖随后新连接的本地状态。 */
    private var ignoreNextDisconnectedFromAbort = false
    /** 供协议线程重连解析使用：显式手动连接不改写端口；发现来源按 cameraKey/名称刷新 SRV 端口。 */
    @Volatile private var activeTargetManual: Boolean = false
    @Volatile private var activeTargetCameraKey: String? = null
    @Volatile private var activeTargetDeviceName: String? = null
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
    private var lastServiceStartWarned = false
    private var writeFailCount: Int = 0
    private val sessionObservers = CopyOnWriteArrayList<(SessionState) -> Unit>()

    // ---- P1-1 连接阶段 / 步骤 / 超时 / 取消（主线程写，@Volatile 供 buildState 读取） ----
    @Volatile private var connectionPhase: ConnectionPhase = ConnectionPhase.IDLE
    @Volatile private var connectionStep: ConnectionStep = ConnectionStep.NONE
    @Volatile private var connectionStartedAtMs: Long = 0L
    @Volatile private var connectionTargetHost: String? = null
    @Volatile private var connectionTargetPort: Int = CameraDiscovery.DEFAULT_PORT
    @Volatile private var connectionTargetDeviceName: String? = null
    private var pendingConnecting = false
    private var pendingCancelToIdle = false
    /** 20s 连接超时后主动 clean disconnect：把随之而来的 DISCONNECTED 折算回 ERROR（保持错误横幅/重试）。 */
    private var pendingTimeoutToError = false
    private var connectTimeoutRunnable: Runnable? = null
    private var connectToken = 0
    /** 协议 status=3 标记的相机端只读属性（P1-14 / P2-4）。 */
    @Volatile private var readOnlyProps: Set<Int> = emptySet()
    private var lastInfoWriteFailureAtMs = -1L
    private var legacyWriteFailToken = 0

    private val ticker = object : Runnable {
        override fun run() {
            if (shuttingDown) return
            try {
                // P2-3：状态里的 audioLevels 仅 1Hz 供诊断/初始同步；音频表由 UI 15Hz 拉取 media.latestAudioLevels()
                audioLevels = media.latestAudioLevels()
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
        (protocol as? RemoteControllerEngine)?.reconnectEndpointResolver = { host, currentPort ->
            resolveReconnectEndpoint(host, currentPort)
        }

        val snap = prefs.snapshot()
        renderConfig = snap.renderConfig
        protocol.autoReconnect = snap.autoReconnect
        protocol.previewProfile = snap.previewProfile
        media.setAudioMuted(snap.audioMuted)
        media.setMonitorVolume(snap.monitorVolume)
        diagnostics.info(
            "Diag",
            "app=${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE}) android=${Build.VERSION.RELEASE} " +
                "sdk=${Build.VERSION.SDK_INT} page=${pageSizeBytes()} targetSdk=${BuildConfig.TARGET_SDK} " +
                "back=${if (Build.VERSION.SDK_INT >= 33) "OnBackInvokedDispatcher(API33+)" else "onBackPressed(legacy)"}",
        )
        diagnostics.info(
            "App",
            "SessionController init (version=${BuildConfig.VERSION_NAME}, debug=${BuildConfig.DEBUG}, native=$nativeEngineVersion, " +
                "lang=${snap.language}, autoConnect=${snap.autoConnect}, autoReconnect=${snap.autoReconnect}, profile=${snap.previewProfile}, " +
                "brightnessPref=${snap.screenBrightness}, volume=${snap.monitorVolume}, muted=${snap.audioMuted})",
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

        // 启动/待机/连接/重连时需要扫描（连接与重连依赖发现刷新小米相机 SRV 端口）；
        // 已连接会话重建 UI 时不再重复占锁扫描。
        if (shouldKeepDiscoveryRunning()) {
            ensureDiscoveryRunning()
        } else {
            isDiscovering = discovery.isSearching
            localWifiIp = discovery.localWifiIp()
        }
        tryCompletePendingAutoConnect()

        if (!autoConnectAttempted) {
            if (dbg?.hasDebugConnect == true) {
                // CM_DEBUG_HOST / CM_DEBUG_PIN / CM_DEBUG_PORT（debug-only）
                autoConnectAttempted = true
                diagnostics.info("Session", "[AUTO] Connecting via debug extras to ${dbg.debugHost}:${dbg.debugPort}")
                startConnectInternal(
                    dbg.debugHost!!, dbg.debugPort, dbg.debugHost, null, dbg.debugPin,
                    savePin = false, auto = true, manual = true, cameraKey = null,
                )
            } else if (snap.autoConnect) {
                autoConnectAttempted = true
                snap.lastCamera?.let { last -> beginStartupAutoConnect(last) }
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
        lastGpuTrimReleaseAtMs = 0L
        // EXTRA-1：onHostStop 释放瞬态 GPU 资源后，回前台主动让 UI 重发 Surface → attachSurface + applyConfig。
        try {
            ui?.onHostStart()
        } catch (_: Throwable) {
        }
        if (shouldKeepDiscoveryRunning()) ensureDiscoveryRunning()
        tryCompletePendingAutoConnect()
        if (sessionState == SessionState.RECONNECTING) syncCurrentTargetFromDiscovery()
        if (sessionState == SessionState.CONNECTED || sessionState == SessionState.PREVIEWING) {
            try {
                media.requestKeyFrame()
            } catch (_: Throwable) {
            }
        }
        applyRendererConfig(forceRedraw = false)
        renderer.renderCurrentFrame()
        schedulePush()
        diagnostics.info("App", "host start (session=$sessionState)")
    }

    /** Activity onStop：释放 EGL 瞬态 GPU 资源但保留会话（协议/媒体/前台服务继续运行）。 */
    fun onHostStop() {
        renderer.releaseTransientResources()
        lastAttachedSurface = null
        lastAttachedW = -1
        lastAttachedH = -1
        diagnostics.info("App", "host stop: released transient render resources (session=$sessionState)")
    }

    private var lastAttachedSurface: Surface? = null
    private var lastAttachedW = -1
    private var lastAttachedH = -1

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

    /** P2-3：供 UI 音频表 15Hz 时钟拉取最新引擎电平快照（不再每包 post 主线程）。 */
    fun latestAudioLevels(): AudioLevels = media.latestAudioLevels()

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
            val slots = opts.reorderSlots ?: 128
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
            startConnectInternal(
                opts.debugHost!!, opts.debugPort, opts.debugHost, null, opts.debugPin,
                savePin = false, auto = true, manual = true, cameraKey = null,
            )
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
            lastAttachedSurface = null
            lastAttachedW = -1
            lastAttachedH = -1
            renderer.detachSurface()
            return
        }
        val sameSurface = surface === lastAttachedSurface
        if (sameSurface && widthPx == lastAttachedW && heightPx == lastAttachedH) {
            return
        }
        if (sameSurface && widthPx > 0 && heightPx > 0) {
            // 同一 Surface 尺寸变化（右轨展开/纯净模式视口动画/窗口尺寸变化）：仅更新 drawable 尺寸，避免重建 EGLSurface。
            lastAttachedW = widthPx
            lastAttachedH = heightPx
            renderer.updateSurfaceSize(widthPx, heightPx)
            return
        }
        renderer.applyConfig(effectiveRenderConfig())
        lastAttachedSurface = surface
        lastAttachedW = widthPx
        lastAttachedH = heightPx
        renderer.attachSurface(surface, widthPx, heightPx)
        renderer.renderCurrentFrame()
    }

    override fun onUiAction(action: UiAction) {
        when (action) {
            // ---- 连接 / 发现 ----
            is UiAction.RequestRefreshDiscovery -> {
                cancelPendingAutoConnect()
                localWifiIp = discovery.localWifiIp()
                discovery.stopDiscovery()
                discovery.startDiscovery()
                isDiscovering = discovery.isSearching
                diagnostics.info("Discovery", "refresh requested (searching=$isDiscovering, localIp=${localWifiIp ?: "--"})")
                schedulePush()
            }
            is UiAction.Connect -> {
                val c = action.camera
                val target = SessionConnectPolicy.targetForDiscovered(c, discoveredCameras)
                startConnectInternal(
                    target.host, target.port, target.deviceName, target.modelName, action.pin,
                    savePin = !action.pin.isNullOrBlank(), auto = false,
                    manual = target.manual, cameraKey = target.cameraKey,
                )
            }
            is UiAction.ConnectManual -> {
                val host = action.host.trim()
                if (host.isEmpty()) {
                    ui?.showToast("请输入相机 IP 地址", true)
                } else {
                    val previous = pendingTarget
                    val target = SessionConnectPolicy.targetForManualConnect(
                        host, action.port, action.deviceName, previous, discoveredCameras,
                    )
                    startConnectInternal(
                        target.host, target.port, target.deviceName, target.modelName, action.pin,
                        savePin = !action.pin.isNullOrBlank(), auto = false,
                        manual = target.manual, cameraKey = target.cameraKey,
                    )
                }
            }
            is UiAction.ForgetPin -> {
                cancelPendingAutoConnect()
                clearPendingPinToSave()
                clearAttemptedPin()
                val previous = pendingTarget
                val match = SessionConnectPolicy.matchDiscoveredTarget(action.host, previous?.cameraKey, action.deviceName, discoveredCameras)
                val target = when {
                    previous != null && !previous.manual && (previous.host.equals(action.host, true) || match != null) ->
                        SessionConnectPolicy.refreshDiscoveredTarget(previous, discoveredCameras)
                    match != null -> SessionConnectPolicy.targetForDiscovered(match, discoveredCameras)
                    previous != null && previous.host.equals(action.host, true) -> previous
                    else -> SessionTarget(
                        host = action.host.trim(),
                        port = if (action.port > 0) action.port else CameraDiscovery.DEFAULT_PORT,
                        deviceName = action.deviceName,
                        modelName = null,
                        manual = true,
                        cameraKey = null,
                    )
                }
                pinStore.deletePin(action.host)
                if (!target.host.equals(action.host, ignoreCase = true)) pinStore.deletePin(target.host)
                setPendingTarget(target)
                diagnostics.info("Session", "forget PIN for ${action.host}")
                ui?.showPinPrompt(target.host, target.port, target.deviceName, null)
            }
            is UiAction.RequestRetryConnect -> {
                cancelPendingAutoConnect()
                clearPendingPinToSave()
                clearAttemptedPin()
                val previous = pendingTarget
                val t = if (previous != null) {
                    if (previous.manual) previous else SessionConnectPolicy.refreshDiscoveredTarget(previous, discoveredCameras)
                } else {
                    prefs.lastCamera?.let { lc ->
                        val savedKey = metaPrefs.getString(SharedPrefsLastCameraMemory.KEY_LAST_CAMERA_KEY, null)
                        val manualRecord = SessionConnectPolicy.isExplicitManualRecord(
                            metaPrefs.getBoolean(KEY_LAST_CAMERA_MANUAL, false), savedKey,
                        )
                        SessionConnectPolicy.targetForAutoConnect(lc, manualRecord, savedKey, discoveredCameras)
                            ?: SessionTarget(
                                host = lc.host,
                                port = if (lc.port > 0) lc.port else CameraDiscovery.DEFAULT_PORT,
                                deviceName = lc.deviceName,
                                modelName = lc.modelName,
                                manual = false,
                                cameraKey = savedKey?.takeIf { !it.startsWith("manual-", ignoreCase = true) },
                            )
                    }
                }
                if (t == null) {
                    ui?.showToast("没有可重试的连接", true)
                } else {
                    setPendingTarget(t)
                    val pin = pinStore.getPin(t.host)?.takeIf { it.isNotBlank() }
                    if (pin == null) {
                        ui?.showPinPrompt(t.host, t.port, t.deviceName, null)
                    } else {
                        startConnectInternal(
                            t.host, t.port, t.deviceName, t.modelName, pin,
                            savePin = false, auto = false, manual = t.manual, cameraKey = t.cameraKey,
                        )
                    }
                }
            }
            is UiAction.RequestDisconnect -> disconnectUser()
            is UiAction.CancelConnect -> cancelConnecting()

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
                if (!action.enabled) cancelPendingAutoConnect()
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
                // 前台服务通知使用应用内语言（P1-4）：刷新标题/操作按钮文案
                if (serviceRunning) startSessionService(lastServiceTitle ?: cameraTitle(pendingTarget))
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
            is UiAction.SetCleanFeed -> {
                if (cleanFeedActive != action.enabled) {
                    cleanFeedActive = action.enabled
                    diagnostics.info("Render", "cleanFeed=${action.enabled} (renderer clean config, persisted prefs untouched)")
                    applyRendererConfig(forceRedraw = true)
                    schedulePush()
                }
            }

            // ---- 录制 ----
            is UiAction.ToggleRecord -> {
                if (cameraState.isRecording) protocol.stopRecording() else protocol.startRecording(dimScreen = false)
            }
            is UiAction.StartRecording -> protocol.startRecording(action.dimScreen)
            is UiAction.StopRecording -> protocol.stopRecording()
            is UiAction.PauseRecording -> protocol.pauseRecording()

            // ---- 曝光 / 色彩 / 对焦 / 格式 ----
            // 连续参数携带 final（P1-14）：拖动中 false（写合并器节流），松手/预设/点击 final=true（立即补发最终值）。
            is UiAction.SetIso -> protocol.setIso(action.iso, action.isAuto, action.final)
            is UiAction.SetShutterDisplayMode -> protocol.setShutterDisplayMode(action.mode)
            is UiAction.SetShutterSpeedDen -> protocol.setShutterSpeedDenominator(action.den, action.isAuto, action.final)
            is UiAction.SetShutterAngle -> protocol.setShutterAngle(action.angleDegrees, action.isAuto, action.final)
            is UiAction.SetWhiteBalance -> protocol.setWhiteBalanceKelvin(action.kelvin, action.isAuto, action.final)
            is UiAction.SetTint -> protocol.setTint(action.tint, action.isAuto, action.final)
            is UiAction.SetExposureComp -> protocol.setExposureCompensation(action.stops, action.final)
            is UiAction.SetFocus -> protocol.setFocusValue(action.value, action.isAuto, action.final)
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
            is UiAction.SetAperture -> protocol.setAperture(action.aperture)
            is UiAction.SetAutoExposurePreference -> protocol.setAutoExposurePreference(action.pref)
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
                val before = prefs.audioMuted
                prefs.audioMuted = action.muted
                media.setAudioMuted(action.muted)
                diagnostics.info("Audio", "muted $before -> ${action.muted} (UI)")
                ui?.showToast(L10n.string(app, if (action.muted) "x.audio_muted_toast" else "x.audio_unmuted_toast"), false)
                schedulePush()
            }
            is UiAction.SetMonitorVolume -> {
                val wasMuted = prefs.audioMuted
                prefs.monitorVolume = action.volume
                media.setMonitorVolume(action.volume)
                // 任意来源音量 > 0 自动解除静音（契约 §1.2）；AppSettings 已置 audioMuted=false，这里同步引擎。
                if (wasMuted && !prefs.audioMuted) {
                    media.setAudioMuted(false)
                    diagnostics.info("Audio", "auto-unmuted because monitor volume set > 0 (${prefs.monitorVolume})")
                }
                schedulePush()
            }

            // ---- 渲染辅助 / LUT ----
            is UiAction.UpdateRenderConfig -> {
                val sanitized = action.config.sanitized()
                renderConfig = sanitized.copy(
                    isRecording = cameraState.isRecording,
                    isSignalLost = isSignalLost(),
                    isFullRangeYuv = false,
                )
                prefs.renderConfig = sanitized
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
        if (state == SessionState.DISCONNECTED && ignoreNextDisconnectedFromAbort) {
            ignoreNextDisconnectedFromAbort = false
            diagnostics.info("Session", "ignored stale DISCONNECTED from aborted automatic attempt")
            return
        }
        // 20s 超时路径：超时已按 ERROR 上报并主动 clean disconnect，这里把 DISCONNECTED 折算回 ERROR（契约 P1-1：超时 → ERROR）。
        val wasTimeoutDisconnect = state == SessionState.DISCONNECTED && pendingTimeoutToError
        if (wasTimeoutDisconnect) pendingTimeoutToError = false
        // 用户主动取消/断开后协议 clean disconnect 会回调 DISCONNECTED：统一折算回 IDLE（契约 P1-1：用户主动回 IDLE）。
        var effective = state
        if (wasTimeoutDisconnect) {
            effective = SessionState.ERROR
        } else if (pendingCancelToIdle && (state == SessionState.DISCONNECTED || state == SessionState.ERROR)) {
            pendingCancelToIdle = false
            effective = SessionState.IDLE
        }
        val effectiveDetail = if (wasTimeoutDisconnect) lastErrorMessage else detail
        if (effective != SessionState.CONNECTED && effective != SessionState.PREVIEWING) previewGeneration++
        sessionState = effective
        sessionDetail = if (effective == SessionState.IDLE) null else effectiveDetail
        diagnostics.log(
            DiagLogLevel.INFO,
            "Session",
            "state=$effective detail=${effectiveDetail ?: ""}${if (effective != state) " (derived from $state)" else ""}",
        )
        if (BuildConfig.DEBUG) {
            Log.i(LOG_TAG_SESSION, "state=$effective detail=${effectiveDetail ?: ""}${if (effective != state) " (derived from $state)" else ""}")
        }

        when (effective) {
            SessionState.CONNECTING, SessionState.AUTHENTICATING, SessionState.NEGOTIATING -> {
                // 连接尝试中：不清空画面（重连尝试期间保留冻结帧，等待 UI「正在连接相机...」叠层）
                if (effective == SessionState.CONNECTING) {
                    ignoreNextDisconnectedFromAbort = false
                    syncTargetFromConnectingDetail(detail)
                }
                if (connectionStartedAtMs == 0L) connectionStartedAtMs = SystemClock.elapsedRealtime()
                connectionPhase = when (effective) {
                    SessionState.CONNECTING -> ConnectionPhase.CONNECTING
                    SessionState.AUTHENTICATING -> ConnectionPhase.AUTHENTICATING
                    else -> ConnectionPhase.NEGOTIATING
                }
            }
            SessionState.CONNECTED -> {
                reconnectAttempt = 0
                currentConnectIsAuto = false
                lastErrorMessage = null
                clearConnectingState(clearTarget = false)
                val t = pendingTarget
                if (t != null) {
                    commitPendingPinAfterAuth(t.host)
                    clearAttemptedPin()
                    val title = cameraTitle(t)
                    // 重连/错误卡片使用真实设备名（调试直连时 t.deviceName 可能只是 host）：优先发现/手动名称，
                    // 否则用相机上报的 deviceName/modelName。
                    val resolvedDeviceName = t.deviceName?.takeIf { it.isNotBlank() && it != t.host }
                        ?: cameraState.deviceName?.takeIf { it.isNotBlank() }
                        ?: cameraState.modelName?.takeIf { it.isNotBlank() }
                        ?: t.deviceName
                    connectionTargetHost = t.host
                    connectionTargetPort = t.port
                    connectionTargetDeviceName = resolvedDeviceName
                    prefs.lastCamera = LastCamera(
                        host = t.host,
                        port = t.port,
                        deviceName = resolvedDeviceName ?: cameraState.deviceName ?: cameraState.modelName ?: t.host,
                        modelName = t.modelName ?: cameraState.modelName,
                    )
                    persistLastCameraSource(t)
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
                    val baseline = media.decodedFrameCount
                    protocol.startPreview(fps = 0, audioChannels = 2)
                    if (baseline != null) watchFirstFrame(++previewGeneration, baseline)
                }
                debugHooks.onConnected()
            }
            SessionState.PREVIEWING -> {
                previewRequestedForCurrentSession = true
                clearConnectingState(clearTarget = false)
                debugHooks.maybeStartRecordDiagOnPreviewing()
            }
            SessionState.RECONNECTING -> {
                reconnectAttempt++
                previewRequestedForCurrentSession = false
                isSwitchingPreviewProfile = false
                switchingTarget = null
                // 小米相机 SRV 端口随会话变化：重连期间保持发现运行，并用最新发现结果刷新目标端口。
                // Some Android NSD versions report an old SRV port until browsing restarts.
                // Refresh once per outage, before the first backoff expires.
                if (reconnectAttempt == 1 && pendingTarget?.manual == false && discovery.isSearching) {
                    discovery.stopDiscovery()
                }
                ensureDiscoveryRunning()
                syncCurrentTargetFromDiscovery()
                if (pendingConnecting && connectionStartedAtMs > 0L) {
                    // 首次连接尝试中的协议自动重试（TCP 失败/退避）：保持连接加载卡片、目标信息与 20s 超时计时（P1-1）
                    if (connectionPhase == ConnectionPhase.IDLE) connectionPhase = ConnectionPhase.CONNECTING
                } else {
                    cancelConnectTimeout()
                    pendingConnecting = false
                    connectionPhase = ConnectionPhase.IDLE
                    connectionStartedAtMs = 0L
                }
                // 冻结：保留最后一帧，isSignalLost=true → 着色器 0.65 压暗 + UI 冻结横幅/重连胶囊（仅已连接后的重连）
                diagnostics.warn("Session", "reconnecting attempt=$reconnectAttempt detail=${detail ?: ""} pendingInitial=$pendingConnecting")
            }
            SessionState.DISCONNECTED, SessionState.ERROR -> {
                previewRequestedForCurrentSession = false
                reconnectAttempt = 0
                currentConnectIsAuto = false
                isSwitchingPreviewProfile = false
                switchingTarget = null
                clearPendingPinToSave()
                cancelConnectTimeout()
                pendingConnecting = false
                renderer.resetVideoFrame()
                stopSessionService()
                val wasConnecting = prev == SessionState.CONNECTING || prev == SessionState.AUTHENTICATING ||
                    prev == SessionState.NEGOTIATING
                if (effective == SessionState.ERROR) {
                    connectionPhase = ConnectionPhase.ERROR
                    connectionStartedAtMs = 0L
                    val msg = effectiveDetail ?: "连接失败"
                    if (!wasTimeoutDisconnect) {
                        if (isPinAuthError(msg)) {
                            handlePinAuthFailure(msg)
                        } else {
                            notifyConnectionFailed(msg)
                        }
                    }
                } else if (wasConnecting) {
                    connectionPhase = ConnectionPhase.ERROR
                    connectionStartedAtMs = 0L
                    notifyConnectionFailed(lastErrorMessage ?: detail ?: "连接失败")
                } else {
                    connectionPhase = ConnectionPhase.IDLE
                    connectionStep = ConnectionStep.NONE
                    connectionStartedAtMs = 0L
                    clearAttemptedPin()
                }
                if (!shuttingDown) ensureDiscoveryRunning()
            }
            SessionState.IDLE -> {
                reconnectAttempt = 0
                currentConnectIsAuto = false
                isSwitchingPreviewProfile = false
                switchingTarget = null
                clearPendingPinToSave()
                clearAttemptedPin()
                cancelConnectTimeout()
                pendingConnecting = false
                pendingCancelToIdle = false
                pendingTimeoutToError = false
                connectionPhase = ConnectionPhase.IDLE
                connectionStep = ConnectionStep.NONE
                connectionStartedAtMs = 0L
                connectionTargetHost = null
                connectionTargetPort = CameraDiscovery.DEFAULT_PORT
                connectionTargetDeviceName = null
                renderer.resetVideoFrame()
                stopSessionService()
                if (!shuttingDown) ensureDiscoveryRunning()
            }
        }
        applyRendererConfig(forceRedraw = true)
        notifySessionObservers(effective)
        schedulePush()
    }

    /** P1-1：协议层连接步骤回调（WS/HELLO/PIN/SDP/ICE/DTLS/DATA_CHANNEL/PROTO_HELLO/PREVIEW）。 */
    override fun onConnectionStep(step: ConnectionStep) {
        connectionStep = step
        connectionPhase = when (step) {
            ConnectionStep.NONE -> connectionPhase
            ConnectionStep.WS, ConnectionStep.HELLO -> ConnectionPhase.CONNECTING
            ConnectionStep.PIN -> ConnectionPhase.AUTHENTICATING
            ConnectionStep.SDP, ConnectionStep.ICE, ConnectionStep.DTLS,
            ConnectionStep.DATA_CHANNEL, ConnectionStep.PROTO_HELLO, ConnectionStep.PREVIEW -> ConnectionPhase.NEGOTIATING
        }
        if (connectionStartedAtMs == 0L) connectionStartedAtMs = SystemClock.elapsedRealtime()
        diagnostics.info("Session", "connection step=$step phase=$connectionPhase")
        if (BuildConfig.DEBUG) {
            Log.i(LOG_TAG_SESSION, "connection step=$step phase=$connectionPhase target=${connectionTargetHost ?: "--"}:$connectionTargetPort")
        }
        schedulePush()
    }

    override fun onCameraStateChanged(state: CameraState, propertyId: Int) {
        cameraState = state
        // 相机名称在 Hello/属性同步后才有：补齐连接目标/重连卡片的设备名，并更新前台服务通知标题
        val camName = state.deviceName?.takeIf { it.isNotBlank() } ?: state.modelName?.takeIf { it.isNotBlank() }
        if (camName != null) {
            val curName = connectionTargetDeviceName
            if (curName.isNullOrBlank() || curName == connectionTargetHost) {
                connectionTargetDeviceName = camName
                val lc = prefs.lastCamera
                if (lc != null && lc.host == connectionTargetHost && lc.port == connectionTargetPort &&
                    (lc.deviceName.isNullOrBlank() || lc.deviceName == lc.host)
                ) {
                    prefs.lastCamera = lc.copy(
                        deviceName = camName,
                        modelName = lc.modelName?.takeIf { it.isNotBlank() } ?: state.modelName,
                    )
                }
            }
        }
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
        if (errorCode == -101) {
            val busy = L10n.string(app, "conn.camera_busy")
            if (lastErrorMessage != busy) ui?.showToast(busy, true)
            lastErrorMessage = busy
            return
        }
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

    /**
     * P1-14：结构化写失败回调（协议 status=2 越界 / 3 只读 / TTL 超时 / 断开 / 发送失败）。
     * 记录 status=3 的属性为只读（供扩展面板/参数编辑器置灰），转交 UI 按 errorCode 选文案并回滚；绝不改 sessionState。
     */
    override fun onParameterWriteFailed(info: WriteFailureInfo) {
        lastInfoWriteFailureAtMs = SystemClock.elapsedRealtime()
        legacyWriteFailToken++
        writeFailCount++
        diagnostics.warn(
            "Protocol",
            "parameter write failed prop=${info.propertyId} key=${info.paramKey} target=${info.targetValue} " +
                "range=[${info.rangeMin},${info.rangeMax}] auto=${info.isAuto} code=${info.errorCode} status=${info.statusCode} " +
                "reason=${info.reason}",
        )
        if (info.errorCode == WriteErrorCode.READ_ONLY || info.statusCode == 3) {
            readOnlyProps = readOnlyProps + info.propertyId
        }
        ui?.notifyParameterWriteFailed(info)
        schedulePush()
    }

    /**
     * 旧写失败回调（保留兼容）：若同一失败已通过 [onParameterWriteFailed] 上报（80ms 内）则只记日志不重复弹 Toast；
     * 旧协议实现仅回调本方法时仍按旧路径弹字符串 Toast。绝不修改 sessionState。
     */
    override fun onWritePropertyFailed(propertyId: Int, statusCode: Int, reason: String) {
        diagnostics.warn("Protocol", "write property $propertyId failed status=$statusCode reason=$reason")
        if (statusCode == 3) {
            readOnlyProps = readOnlyProps + propertyId
        }
        val token = ++legacyWriteFailToken
        mainHandler.postDelayed({
            if (token != legacyWriteFailToken) return@postDelayed
            val now = SystemClock.elapsedRealtime()
            if (lastInfoWriteFailureAtMs >= 0 && now - lastInfoWriteFailureAtMs < 200L) return@postDelayed
            writeFailCount++
            ui?.notifyParameterWriteFailed(reason)
            schedulePush()
        }, 80L)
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
        // 真机取证可观测性：协议诊断事件（[ZOOM] ACTIVE_CAM/CAM_ZOOM、[WRITE]、[READ]、[DIAG_EVT] 等）
        // 同步输出到 logcat（tag=CineMonitorDiag），避免仅存于 500 行环形日志而难以抓取。
        if (BuildConfig.DEBUG) Log.i(LOG_TAG_DIAG, message)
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
        // P2-3：不再每包 post 主线程触发整页 render；UI 音频表 15Hz 通过 media.latestAudioLevels() 拉取。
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
        tryCompletePendingAutoConnect()
        syncCurrentTargetFromDiscovery()
        schedulePush()
    }

    override fun onDiscoveryError(message: String) {
        diagnostics.warn("Discovery", message)
        isDiscovering = discovery.isSearching
        // NSD→组播回退属于自动降级提示（已切组播发现仍可正常寻找相机），仅记日志避免冷启动红色 Toast 遮挡连接页标题
        val fallbackNotice = message.contains("组播") || message.contains("Bonjour", ignoreCase = true) ||
            message.contains("multicast", ignoreCase = true)
        if (!fallbackNotice) ui?.showToast(message, true)
        schedulePush()
    }

    // =====================================================================
    // 音量键 / 静音（Activity 硬件按键回调；主线程）
    // =====================================================================

    /** 音量键调节独立监听音量（0..1）；音量 > 0 时自动取消静音（契约 §1.2）。返回新音量。 */
    fun adjustMonitorVolume(delta: Float): Float {
        val wasMuted = prefs.audioMuted
        val next = (prefs.monitorVolume + delta).coerceIn(0f, 1f)
        prefs.monitorVolume = next
        media.setMonitorVolume(next)
        if (wasMuted && !prefs.audioMuted) {
            media.setAudioMuted(false)
            diagnostics.info("Audio", "auto-unmuted via volume key (volume=${next})")
        } else if (wasMuted && delta > 0f && next > 0f) {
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

    private fun ensureDiscoveryRunning() {
        localWifiIp = discovery.localWifiIp()
        if (!discovery.isSearching) {
            discovery.startDiscovery()
            diagnostics.info("Discovery", "discovery started (searching=${discovery.isSearching}, localIp=${localWifiIp ?: "--"})")
        }
        isDiscovering = discovery.isSearching
    }

    private fun shouldKeepDiscoveryRunning(): Boolean =
        pendingAutoConnectLast != null ||
            (sessionState != SessionState.CONNECTED && sessionState != SessionState.PREVIEWING)

    private fun setPendingTarget(target: SessionTarget?) {
        pendingTarget = target
        activeTargetManual = target?.manual ?: false
        activeTargetCameraKey = target?.cameraKey
        activeTargetDeviceName = target?.deviceName
    }

    private fun clearPendingPinToSave() {
        pendingPinToSave = null
        pendingPinHost = null
    }

    private fun clearAttemptedPin() {
        attemptedPinHost = null
        attemptedPin = null
    }

    private fun commitPendingPinAfterAuth(host: String) {
        val pin = pendingPinToSave
        val pinHost = pendingPinHost
        clearPendingPinToSave()
        if (pin.isNullOrBlank() || pinHost.isNullOrBlank()) return
        if (!pinHost.equals(host, ignoreCase = true)) return
        pinStore.savePin(host, pin)
        diagnostics.info("Session", "PIN saved after successful auth for $host")
    }

    private fun persistLastCameraSource(target: SessionTarget) {
        val key = target.cameraKey?.takeIf { it.isNotBlank() }
            ?: if (target.manual) "manual-${target.host.lowercase(Locale.ROOT)}:${target.port}" else null
        val editor = metaPrefs.edit()
            .putBoolean(KEY_LAST_CAMERA_MANUAL, target.manual)
        if (key != null) editor.putString(SharedPrefsLastCameraMemory.KEY_LAST_CAMERA_KEY, key)
        else editor.remove(SharedPrefsLastCameraMemory.KEY_LAST_CAMERA_KEY)
        editor.apply()
    }

    private fun cancelPendingAutoConnect() {
        pendingAutoConnectDeadline?.let { mainHandler.removeCallbacks(it) }
        pendingAutoConnectDeadline = null
        pendingAutoConnectLast = null
    }

    private fun beginStartupAutoConnect(last: LastCamera) {
        cancelPendingAutoConnect()
        val savedKey = metaPrefs.getString(SharedPrefsLastCameraMemory.KEY_LAST_CAMERA_KEY, null)
        val manualRecord = SessionConnectPolicy.isExplicitManualRecord(
            metaPrefs.getBoolean(KEY_LAST_CAMERA_MANUAL, false), savedKey,
        )
        if (manualRecord) {
            val target = SessionConnectPolicy.targetForAutoConnect(last, manualRecord = true, savedKey = savedKey, cameras = discoveredCameras)
            if (target != null) launchAutoConnectForTarget(target)
            return
        }
        val match = SessionConnectPolicy.targetForAutoConnect(last, manualRecord = false, savedKey = savedKey, cameras = discoveredCameras)
        if (match != null) {
            launchAutoConnectForTarget(match)
            return
        }
        // 上次是发现来源：必须等发现列表确认同一台相机（拿到最新 SRV 端口/地址）后才自动连接；
        // 等待期间不进入 CONNECTING，不遮挡用户手动选择其它新发现的相机。
        pendingAutoConnectLast = last
        diagnostics.info("Session", "autoConnect deferred: waiting for discovered camera ${last.deviceName ?: last.host}")
        val deadline = Runnable {
            if (pendingAutoConnectLast !== last) return@Runnable
            pendingAutoConnectLast = null
            pendingAutoConnectDeadline = null
            diagnostics.info("Session", "autoConnect skipped: last camera not discovered within ${AUTO_CONNECT_DISCOVERY_WAIT_MS}ms")
            schedulePush()
        }
        pendingAutoConnectDeadline = deadline
        mainHandler.postDelayed(deadline, AUTO_CONNECT_DISCOVERY_WAIT_MS)
    }

    private fun tryCompletePendingAutoConnect() {
        val last = pendingAutoConnectLast ?: return
        if (!prefs.autoConnect || sessionState != SessionState.IDLE) {
            cancelPendingAutoConnect()
            return
        }
        val savedKey = metaPrefs.getString(SharedPrefsLastCameraMemory.KEY_LAST_CAMERA_KEY, null)
        val target = SessionConnectPolicy.targetForAutoConnect(
            last, manualRecord = false, savedKey = savedKey, cameras = discoveredCameras,
        ) ?: return
        cancelPendingAutoConnect()
        launchAutoConnectForTarget(target)
    }

    private fun launchAutoConnectForTarget(target: SessionTarget) {
        val pin = pinStore.getPin(target.host)?.takeIf { it.isNotBlank() }
        if (pin != null) {
            diagnostics.info("Session", "autoConnect to ${target.host}:${target.port} (manual=${target.manual})")
            startConnectInternal(
                target.host, target.port, target.deviceName, target.modelName, pin,
                savePin = false, auto = true, manual = target.manual, cameraKey = target.cameraKey,
            )
        } else {
            setPendingTarget(target)
            clearPendingPinToSave()
            diagnostics.warn("Session", "autoConnect skipped: no saved PIN for ${target.host}")
            schedulePush()
        }
    }

    private fun syncCurrentTargetFromDiscovery() {
        if (sessionState == SessionState.CONNECTING || sessionState == SessionState.AUTHENTICATING ||
            sessionState == SessionState.NEGOTIATING
        ) {
            return
        }
        val t = pendingTarget ?: return
        if (t.manual) return
        val updated = SessionConnectPolicy.refreshDiscoveredTarget(t, discoveredCameras)
        if (updated == t) return
        setPendingTarget(updated)
        if (sessionState == SessionState.RECONNECTING && updated.host == t.host && updated.port != t.port) {
            (protocol as? RemoteControllerEngine)?.onDiscoveredPortChanged(updated.host, updated.port)
        }
        connectionTargetHost = updated.host
        connectionTargetPort = updated.port
        if (!updated.deviceName.isNullOrBlank()) connectionTargetDeviceName = updated.deviceName
        val lc = prefs.lastCamera
        if (lc != null && (lc.host.equals(t.host, true) || lc.host.equals(updated.host, true))) {
            prefs.lastCamera = lc.copy(host = updated.host, port = updated.port)
        }
        diagnostics.info("Session", "target endpoint refreshed ${t.host}:${t.port} -> ${updated.host}:${updated.port}")
    }

    private fun syncTargetFromConnectingDetail(detail: String?) {
        val d = detail?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val idx = d.lastIndexOf(':')
        if (idx <= 0 || idx >= d.length - 1) return
        val host = d.substring(0, idx).trim()
        val port = d.substring(idx + 1).toIntOrNull() ?: return
        if (host.isEmpty() || port !in 1..65535) return
        val t = pendingTarget ?: return
        if (t.manual) return
        if (t.host.equals(host, ignoreCase = true) && t.port == port) return
        val oldHost = t.host
        val updated = t.copy(host = host, port = port)
        setPendingTarget(updated)
        connectionTargetHost = host
        connectionTargetPort = port
        if (!pendingPinToSave.isNullOrBlank() && pendingPinHost.equals(oldHost, ignoreCase = true)) {
            pendingPinHost = host
        }
        val lc = prefs.lastCamera
        if (lc != null && (lc.host.equals(oldHost, ignoreCase = true) || lc.host.equals(host, ignoreCase = true))) {
            prefs.lastCamera = lc.copy(host = host, port = port)
        }
    }

    private fun resolveReconnectEndpoint(host: String, currentPort: Int): Pair<String, Int>? {
        if (activeTargetManual) return null
        val match = SessionConnectPolicy.matchDiscoveredTarget(
            host, activeTargetCameraKey, activeTargetDeviceName, discoveredCameras, includeManual = false,
        ) ?: return null
        val port = if (match.port > 0) match.port else currentPort
        if (port !in 1..65535) return null
        return match.host to port
    }

    private fun abortAutomaticAttemptForUser() {
        clearConnectingState(clearTarget = false)
        clearPendingPinToSave()
        clearAttemptedPin()
        pendingCancelToIdle = false
        previewRequestedForCurrentSession = false
        reconnectAttempt = 0
        lastErrorMessage = null
        currentConnectIsAuto = false
        ignoreNextDisconnectedFromAbort = true
        sessionState = SessionState.IDLE
        sessionDetail = null
        protocol.disconnect(clean = true)
        stopSessionService()
        renderer.resetVideoFrame()
        applyRendererConfig(forceRedraw = true)
        notifySessionObservers(SessionState.IDLE)
    }

    private fun startConnectInternal(
        host: String,
        port: Int,
        deviceName: String?,
        modelName: String?,
        pin: String?,
        savePin: Boolean,
        auto: Boolean,
        manual: Boolean = true,
        cameraKey: String? = null,
    ) {
        val h = host.trim()
        if (h.isEmpty()) return
        val p = if (port > 0) port else CameraDiscovery.DEFAULT_PORT
        if (!auto) cancelPendingAutoConnect()
        // P1-1 幂等：用户发起的连接中忽略重复 Connect；但用户主动选择新目标时可抢占自动连接，避免离线上次设备挡住选择。
        val connectingBusy = pendingConnecting || sessionState == SessionState.CONNECTING ||
            sessionState == SessionState.AUTHENTICATING || sessionState == SessionState.NEGOTIATING
        if (connectingBusy) {
            if (auto || !currentConnectIsAuto) {
                diagnostics.info("Session", "connect ignored (already connecting state=$sessionState pending=$pendingConnecting) -> $h:$p")
                return
            }
            diagnostics.info("Session", "user connect supersedes automatic attempt -> $h:$p")
            abortAutomaticAttemptForUser()
        }
        val target = SessionTarget(
            host = h,
            port = p,
            deviceName = deviceName,
            modelName = modelName,
            manual = manual,
            cameraKey = cameraKey?.takeIf { it.isNotBlank() },
        )
        setPendingTarget(target)
        val suppliedPin = pin?.takeIf { it.isNotBlank() }
        val existingPin = pinStore.getPin(h)
        val resolvedPin = SessionCredentialPolicy.resolvePin(suppliedPin, existingPin)
        if (resolvedPin == null) {
            clearPendingPinToSave()
            clearAttemptedPin()
            currentConnectIsAuto = false
            if (!auto) ui?.showPinPrompt(h, p, deviceName, null)
            schedulePush()
            return
        }
        // 新 PIN 仅在内存暂存，待认证成功（CONNECTED）后再落盘。
        clearPendingPinToSave()
        if (SessionCredentialPolicy.shouldPersistAfterAuth(savePin, suppliedPin)) {
            pendingPinToSave = resolvedPin
            pendingPinHost = h
        }
        attemptedPinHost = h
        attemptedPin = resolvedPin
        lastErrorMessage = null
        pendingCancelToIdle = false
        pendingTimeoutToError = false
        previewRequestedForCurrentSession = false
        reconnectAttempt = 0
        currentConnectIsAuto = auto
        readOnlyProps = emptySet()
        connectionTargetHost = h
        connectionTargetPort = p
        connectionTargetDeviceName = deviceName
        connectionStartedAtMs = SystemClock.elapsedRealtime()
        connectionStep = ConnectionStep.WS
        connectionPhase = ConnectionPhase.CONNECTING
        pendingConnecting = true
        val token = ++connectToken
        retriedMissingStream = false
        scheduleConnectTimeout(token, h, p)
        protocol.autoReconnect = prefs.autoReconnect
        protocol.previewProfile = prefs.previewProfile
        renderer.resetVideoFrame()
        ensureDiscoveryRunning()
        diagnostics.info(
            "Session",
            "connect -> $h:$p (auto=$auto, manual=$manual, savedPin=${pinStore.hasPin(h)}, timeoutMs=${CmMotion.CONNECT_TIMEOUT_MS})",
        )
        protocol.connect(ConnectionRequest(host = h, port = p, pin = resolvedPin, deviceName = deviceName, modelName = modelName))
        schedulePush()
    }

    // ---- P1-1 连接阶段 / 超时 / 取消 ----

    private fun scheduleConnectTimeout(token: Int, host: String, port: Int) {
        cancelConnectTimeout()
        // mDNS may publish after the 14s retry. Leave room for the 29s attempt.
        val timeoutMs = if (pendingTarget?.manual == false) 35_000L else CmMotion.CONNECT_TIMEOUT_MS
        val runnable = Runnable {
            if (token != connectToken || !pendingConnecting) return@Runnable
            if (sessionState == SessionState.CONNECTED || sessionState == SessionState.PREVIEWING ||
                sessionState == SessionState.IDLE
            ) return@Runnable
            val msg = lastErrorMessage?.takeIf { it == L10n.string(app, "conn.camera_busy") } ?: L10n.string(app, "conn.timeout")
            diagnostics.warn(
                "Session",
                "connect timeout after ${timeoutMs}ms ($host:$port step=$connectionStep state=$sessionState)",
            )
            pendingConnecting = false
            connectTimeoutRunnable = null
            clearPendingPinToSave()
            clearAttemptedPin()
            currentConnectIsAuto = false
            connectionPhase = ConnectionPhase.ERROR
            connectionStartedAtMs = 0L // 保持最后步骤 connectionStep（契约 P1-1）
            lastErrorMessage = msg
            pendingTimeoutToError = true
            mainHandler.postDelayed({ pendingTimeoutToError = false }, 1500L)
            sessionState = SessionState.ERROR
            sessionDetail = msg
            reconnectAttempt = 0
            protocol.disconnect(clean = true)
            stopSessionService()
            renderer.resetVideoFrame()
            notifyConnectionFailed(msg)
            applyRendererConfig(forceRedraw = true)
            notifySessionObservers(SessionState.ERROR)
            schedulePush()
        }
        connectTimeoutRunnable = runnable
        mainHandler.postDelayed(runnable, timeoutMs)
    }

    private fun cancelConnectTimeout() {
        connectTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        connectTimeoutRunnable = null
    }

    private fun clearConnectingState(clearTarget: Boolean = true) {
        cancelConnectTimeout()
        connectToken++
        pendingConnecting = false
        pendingCancelToIdle = false
        pendingTimeoutToError = false
        connectionPhase = ConnectionPhase.IDLE
        connectionStep = ConnectionStep.NONE
        connectionStartedAtMs = 0L
        if (clearTarget) {
            connectionTargetHost = null
            connectionTargetPort = CameraDiscovery.DEFAULT_PORT
            connectionTargetDeviceName = null
        }
    }

    /** 连接取消（P1-1 CancelConnect）：取消定时器、清 pending、clean disconnect、回 IDLE、Toast conn.cancelled。 */
    private fun cancelConnecting() {
        diagnostics.info("Session", "user cancelled connect (state=$sessionState step=$connectionStep)")
        clearConnectingState()
        cancelPendingAutoConnect()
        clearPendingPinToSave()
        clearAttemptedPin()
        setPendingTarget(null)
        currentConnectIsAuto = false
        lastErrorMessage = null
        lastErrorToastMsg = null
        previewRequestedForCurrentSession = false
        reconnectAttempt = 0
        pendingCancelToIdle = true
        mainHandler.postDelayed({ pendingCancelToIdle = false }, 1500L)
        sessionState = SessionState.IDLE
        sessionDetail = null
        renderer.resetVideoFrame()
        protocol.disconnect(clean = true)
        stopSessionService()
        ui?.showToast(L10n.string(app, "conn.cancelled"), false)
        applyRendererConfig(forceRedraw = true)
        notifySessionObservers(SessionState.IDLE)
        schedulePush()
    }

    /** 用户主动断开（P1-1：回 IDLE，不动连接页）。 */
    private fun disconnectUser() {
        diagnostics.info("Session", "user requested disconnect (state=$sessionState)")
        clearConnectingState()
        cancelPendingAutoConnect()
        clearPendingPinToSave()
        clearAttemptedPin()
        currentConnectIsAuto = false
        pendingCancelToIdle = true
        mainHandler.postDelayed({ pendingCancelToIdle = false }, 1500L)
        previewRequestedForCurrentSession = false
        lastErrorMessage = null
        sessionState = SessionState.IDLE
        sessionDetail = null
        renderer.resetVideoFrame()
        protocol.disconnect(clean = true)
        stopSessionService()
        applyRendererConfig(forceRedraw = true)
        notifySessionObservers(SessionState.IDLE)
        schedulePush()
    }

    private fun pageSizeBytes(): Long = try {
        Os.sysconf(OsConstants._SC_PAGESIZE)
    } catch (_: Throwable) {
        0L
    }

    private fun isSignalLost(): Boolean = sessionState == SessionState.RECONNECTING

    private fun effectiveRenderConfig(): RenderConfig {
        // P1-9：纯模式使用 clean 配置副本（关闭峰值/斑马/伪色/画幅/辅助线/示波器；保留 LUT/transform/zoom/pan）。
        val base = if (cleanFeedActive) RenderMath.cleanConfig(renderConfig) else renderConfig
        return base.copy(
            isRecording = cameraState.isRecording,
            isSignalLost = isSignalLost(),
            isFullRangeYuv = false,
        )
    }

    private fun applyRendererConfig(forceRedraw: Boolean) {
        val cfg = effectiveRenderConfig()
        if (!forceRedraw && cfg.isRecording == lastRendererRecording && cfg.isSignalLost == lastRendererSignalLost) return
        lastRendererRecording = cfg.isRecording
        lastRendererSignalLost = cfg.isSignalLost
        renderer.applyConfig(cfg)
        renderer.renderCurrentFrame()
    }

    private fun cameraTitle(t: SessionTarget?): String {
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
        val ok = CameraSessionService.start(app, title)
        if (!ok && !lastServiceStartWarned) {
            lastServiceStartWarned = true
            diagnostics.warn("Service", "startForegroundService failed (background restriction/permission?); monitoring continues in Activity")
            ui?.showToast(L10n.string(app, "x_fgs_failed"), true)
        }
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
        clearPendingPinToSave()
        val now = SystemClock.elapsedRealtime()
        if (lastPinFailNotifyMs != 0L && now - lastPinFailNotifyMs < 1500L) return
        lastPinFailNotifyMs = now
        val host = attemptedPinHost ?: pendingTarget?.host ?: prefs.lastCamera?.host
        if (host != null) {
            // 只清除本次确实使用且被拒的已存 PIN；用户临时输入的新 PIN 认证失败时，
            // 不能删除 PinStore 里原本可能仍然有效的旧凭据。
            val saved = pinStore.getPin(host)
            val cleared = SessionCredentialPolicy.shouldDeleteStoredOnAuthFailure(saved, attemptedPin)
            if (cleared) pinStore.deletePin(host)
            diagnostics.warn("Session", "PIN auth failed for $host (clearedSavedPin=$cleared)")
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
        val pageBytes = pageSizeBytes()
        val is16kPage = pageBytes >= 16384L
        val effectiveCodec = if (ms.activeVideoCodec != MediaVideoCodec.UNKNOWN) {
            ms.activeVideoCodec
        } else {
            ms.supportedVideoCodecs.firstOrNull() ?: MediaVideoCodec.UNKNOWN
        }
        val videoCodec = MediaTelemetryMath.videoCodecDisplayText(effectiveCodec, ms.videoProfile)
        val supportedCodecs: List<String> = if (ms.supportedVideoCodecs.isNotEmpty()) {
            ms.supportedVideoCodecs.map { MediaTelemetryMath.videoCodecDisplayText(it, ms.videoProfile) }.distinct()
        } else {
            cameraState.supportedVideoCodecs.map {
                when (it) {
                    RemoteVideoCodec.H264 -> "H.264"
                    RemoteVideoCodec.UNSPECIFIED -> "--"
                    else -> "HEVC"
                }
            }.distinct()
        }
        val audioCh = if (ms.audioChannels > 0) ms.audioChannels else cameraState.audioChannels
        val audioSr = if (ms.audioSampleRate > 0) ms.audioSampleRate else 48000
        val audioCodec = ms.audioCodecName.ifBlank { "Opus" }
        val decoderName = ms.decoderName
        val decodeBackend = ms.decodeBackend
        val colorText = MediaTelemetryMath.colorSpaceDisplayText(cameraState.colorSpace)
        val backPath = if (Build.VERSION.SDK_INT >= 33) "OnBackInvokedDispatcher(API33+)" else "onBackPressed(legacy)"
        val capabilities = buildString {
            append("insets=").append(if (Build.VERSION.SDK_INT >= 30) "API30+" else "systemWindowInsets")
            append(";back=").append(if (Build.VERSION.SDK_INT >= 33) "API33+" else "legacy")
            append(";page=").append(if (is16kPage) "16K" else "4K")
            append(";localNetwork=NSD")
            append(";insetsRaw=").append(MonitorActivity.lastInsetsSummary.ifBlank { "0,0,0,0" })
        }
        val codecPath = if (effectiveCodec == MediaVideoCodec.UNKNOWN) "" else {
            "$videoCodec (${decoderName.ifBlank { "MediaCodec" }}) + $audioCodec ${audioSr / 1000}kHz ${audioCh}ch"
        }
        val snap: DiagnosticSnapshot = base.copy(
            protocolPath = "Blackmagic Remote v5.0 (WS + WebRTC)",
            codecPath = codecPath,
            cameraName = cameraState.deviceName ?: cameraState.slateName ?: t?.deviceName ?: "--",
            cameraHost = t?.host ?: prefs.lastCamera?.host ?: "--",
            sessionStateText = sessionStateLabel(sessionState),

            // ---- P2-1 / §3 遥测新字段 ----
            cameraModel = cameraState.modelName ?: "",
            appVersion = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
            videoCodec = videoCodec,
            decodeBackend = decodeBackend,
            videoDecoderName = decoderName,
            videoDecoderSoftware = decodeBackend == DecodeBackend.SOFT,
            videoDecoderHardwareAccelerated = decodeBackend == DecodeBackend.HARD,
            videoProfile = ms.videoProfile,
            audioCodecName = audioCodec,
            audioSampleRate = audioSr,
            audioChannels = audioCh,
            supportedVideoCodecs = supportedCodecs,
            colorSpace = cameraState.colorSpace,
            colorSpaceText = colorText,
            isOpenGate = cameraState.isOpenGate,

            // ---- P1-15 平台自检 ----
            osVersion = Build.VERSION.RELEASE ?: "",
            osBuild = Build.DISPLAY ?: "",
            deviceModel = Build.MODEL ?: "",
            sdkInt = Build.VERSION.SDK_INT,
            pageSizeBytes = pageBytes.toInt(),
            is16KbPageDevice = is16kPage,
            targetSdk = BuildConfig.TARGET_SDK,
            backNavigationPath = backPath,
            foregroundServiceMode = CameraSessionService.foregroundMode,
            lifecyclePath = "Legacy Activity + OnBackInvokedDispatcher(onBackPressed)",
            safeAreaActive = MonitorActivity.lastSafeAreaActive,
            capabilities = capabilities,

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
            // 1Hz 的 [DIAG] 分桶行只落 perf 文件（cmd 诊断开启时），不再灌入 500 条诊断环形日志，
            // 避免把 [ZOOM]/[WRITE] 等关键事件在约 1 分钟内覆盖掉（真机取证可观测性修复）。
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
        connectionPhase = connectionPhase,
        connectionStep = connectionStep,
        connectionTargetHost = connectionTargetHost,
        connectionTargetPort = connectionTargetPort,
        connectionTargetDeviceName = connectionTargetDeviceName,
        connectionStartedAtMs = connectionStartedAtMs,
        readOnlyProps = readOnlyProps,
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
     * （按相机保留信令或 DC 发送窗口）→ 仅退出线程等待清理 → 释放 GPU/媒体/协议。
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
        // 仅在 JVM shutdown hook 等待最长 3.2 秒的协议清理及调度余量
        try {
            Thread.sleep(3550L)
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
        private const val LOG_TAG_DIAG = "CineMonitorDiag"
        private const val LOG_TAG_SESSION = "CineMonitorSession"

        @Volatile
        private var instance: SessionController? = null

        fun get(app: Application): SessionController =
            instance ?: synchronized(this) {
                instance ?: SessionController(app, AppGraph.get(app)).also { instance = it }
            }
    }
}
