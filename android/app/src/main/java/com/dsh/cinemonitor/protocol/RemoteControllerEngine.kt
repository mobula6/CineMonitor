package com.dsh.cinemonitor.protocol

import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** P1-14 写合并器常量（60–80ms 节流窗口；TTL 2000ms；结算窗口 300ms）。 */
const val PARAM_WRITE_THROTTLE_MS = 66L
const val PARAM_WRITE_TTL_MS = 2000L
const val PARAM_SETTLE_WINDOW_MS = 300L
/** P1-7：角度写 field3 未响应时回退等效 speed 写的超时（300ms）。 */
const val SHUTTER_ANGLE_FALLBACK_TIMEOUT_MS = 300L
/** P1-7：快门松手后的回读结算窗口（250ms 内只接受匹配目标 ±0.5° / den ±1 或 ±2% 的回读为确认）。 */
const val SHUTTER_SETTLE_WINDOW_MS = 250L
/** P2-4：扩展属性读取清单 2s 无响应标记 unsupported。 */
const val EXTENDED_READ_TIMEOUT_MS = 2000L
/** 优雅断连：DisconnectEvent 本地发送失败时的总尝试次数（含首次）。 */
private const val GRACEFUL_DISCONNECT_SEND_ATTEMPTS = 3
private const val GRACEFUL_DISCONNECT_RETRY_INTERVAL_MS = 100L
/** 优雅断连：DisconnectEvent 后 WS/DC 保持 400ms，再等 800ms 关闭 PC。 */
private const val GRACEFUL_WS_HOLD_MS = 400L
private const val PREVIEW_DRAIN_MS = 2_000L
private const val GRACEFUL_PC_CLOSE_DELAY_MS = 800L

/** P1-14 合并器中的待写/在途记录（对齐契约 §5 P1-14）。 */
data class PendingWrite(
    val propId: Int,
    val msgId: Long,
    val paramKey: String,
    val targetValue: Double?,
    val rangeMin: Double?,
    val rangeMax: Double?,
    val sentAtMs: Long,
    val isFinal: Boolean,
)

/**
 * Blackmagic Camera Remote Protocol v5.0 会话控制器（1:1 移植 iPad `CMRemoteController.m`）。
 *
 * 负责：明文 WebSocket 信令（hello/conn 认证）、WebRTC 交接（SDP Answer / ICE 双向路由）、
 * DataChannel Protobuf 控制面、2s 心跳与 12s 看门狗、写属性回读与失败回滚、预览档位热切换
 * （StopPreviewResponse 或 450ms 兜底 → 120ms → StartPreview → 4.5s 恢复看门狗/自动回滚）、
 * 录制 5s 在途保护、优雅断连（DisconnectEvent 失败有限补发或 WS bye 兜底→400ms→关 WS/DC→800ms→关 PC；
 * DC 未开时 bye_message→0.3s）、
 * 指数退避重连（2s→4s→8s→15s，健康 >30s 重置）、28 个核心属性读取与 64 桶属性直方图诊断。
 *
 * ### 线程模型
 * - 公开方法任意线程可调用：内部通过 [scheduler] 投递到单线程协议状态队列（Android 默认 `cm-protocol` HandlerThread）；
 * - [ProtocolEngine.Listener] 回调全部经 [ProtocolScheduler.runOnMain] 投递主线程，严格有序；
 * - [WebRtcTransport.Listener] 回调来自媒体线程，同样先投递到协议状态线程再处理。
 *
 * ### 构造参数（集成层一般使用默认参数）
 * @param listener 协议回调监听器（主线程）
 * @param controllerName 控制器名：默认 [ProtocolEngine.CONTROLLER_NAME]=`CineMonitor-iPad`（iPad 互操作标识），
 *   用于 `hello_request.device_name/slate_name` 与 Protobuf `HelloRequest.app.device_model`
 * @param scheduler 线程/定时调度器（测试可注入虚拟时钟实现）
 * @param socketFactory WebSocket 工厂（测试可注入假 socket）
 * @param diagEnabled 是否统计/发出协议诊断计数与 `[DIAG_EVT]` 事件（release 应为 false）
 * @param lastCameraMemory 上次连接相机记忆（可空；不落盘 PIN）
 */
class RemoteControllerEngine(
    override var listener: ProtocolEngine.Listener? = null,
    private val controllerName: String = ProtocolEngine.CONTROLLER_NAME,
    private val scheduler: ProtocolScheduler = AndroidProtocolScheduler(),
    private val socketFactory: (SignalSocketListener) -> SignalSocket = { listener -> WebSocketClient(listener) },
    private val diagEnabled: Boolean = false,
    private val lastCameraMemory: LastCameraMemory? = null,
) : ProtocolEngine, WebRtcTransport.Listener, ZoomHost {

    private val controllerUuid: String = RemoteAuth.generateControllerUuid()

    @Volatile
    override var cameraState: CameraState = CameraStateReducer.initialState()
        private set

    private val zoomController = ZoomController(this, scheduler)

    @Volatile
    private var zoomStateField: ZoomState = ZoomState(effectiveMinGlobalZoom = 1.0f, effectiveMaxGlobalZoom = 1.0f)

    override val zoomState: ZoomState
        get() = zoomStateField

    @Volatile
    override var sessionState: SessionState = SessionState.IDLE
        private set

    @Volatile
    override var isSwitchingPreviewProfile: Boolean = false
        private set

    @Volatile
    override var autoReconnect: Boolean = true

    /**
     * 重连端点解析器（由 App 注入）：仅在协议自动重连尝试时调用，不用于首次 connect。
     * 小米相机 SRV 端口每次会话可能变化，返回 null 或非法端点时沿用当前 host/port。
     */
    @Volatile
    var reconnectEndpointResolver: ((host: String, currentPort: Int) -> Pair<String, Int>?)? = null

    @Volatile
    override var previewProfile: PreviewProfile = PreviewProfile.AUTO_CAP30

    @Volatile
    override var diagEventHandler: ((String) -> Unit)? = null

    @Volatile
    override var readOnlyProps: Set<Int> = emptySet()
        private set

    @Volatile
    private var transportField: WebRtcTransport? = null

    override var transport: WebRtcTransport?
        get() = transportField
        set(value) {
            transportField = value
            value?.transportListener = this
        }

    // -------------------------------------------------------------------------
    // 状态（仅在协议状态线程读写）
    // -------------------------------------------------------------------------

    private var previousPreviewProfile = PreviewProfile.AUTO_CAP30
    private var pendingPreviewProfile = PreviewProfile.AUTO_CAP30
    private var previewSwitchSeq = 0L
    private var previewSwitchIsRollback = false
    private var awaitingStopPreviewResponse = false

    private var targetHost: String? = null
    private var targetPort: Int = ProtocolEngine.DEFAULT_PORT
    private var targetPin: String? = null
    private var wantConnected = false

    private var ws: SignalSocket? = null
    private var wsAuthorized = false
    private var dcOpen = false
    private var helloCompleted = false
    private var recCommandInFlight = false
    private var recCommandIsStart = false
    private var recCommandSeq = 0L
    private var nextMsgId = 0L
    private var sessionGen = 0L

    private val pendingWritePropByMsgId = LinkedHashMap<Long, PendingWrite>()
    /** 每个可合并写属性槽位（ISO/WB/Tint/Shutter/EV/Focus/Stabilization/Aperture/Light/AE pref）。 */
    private val writeSlots = HashMap<Int, ParamSlot>()
    /** 在途写的编码上下文（按 msgId；与 pendingWritePropByMsgId 同步增删）。 */
    private val inFlightSpecs = HashMap<Long, WriteSpec>()
    /** 角度写回退上下文（按 msgId）。 */
    private val shutterAngleCtxByMsgId = HashMap<Long, ShutterAngleCtx>()
    private var shutterAngleSeq = 0L
    /** P1-14：已发出的属性读取请求（msgId → propId），用于按 controller_message_id 匹配/丢弃过期响应。 */
    private val pendingReadProps = LinkedHashMap<Long, Int>()

    private var extendedReadSeq = 0L
    private val extendedPendingIds = HashSet<Int>()

    private var heartbeatToken = 0L
    private var lastRxMonotonicMs = 0L
    private var connectedAtMonotonicMs = 0L
    private var reconnectBackoffMs = INITIAL_BACKOFF_MS
    /** 自动重连计时器令牌：只允许最后一次排程生效，成功/断开/新 connect 后递增失效。 */
    private var reconnectToken = 0L
    /** 会话拆除代际：延迟关闭 DC/PC 的定时任务仅对发起拆除的会话生效。 */
    private var teardownEpoch = 0L
    /** 优雅清理代际：非 0 表示旧会话的 WS/DC/PC 清理尚未完成，新连接必须等待其完成。 */
    private var gracefulTeardownEpoch = 0L
    /** 旧会话优雅清理期间收到的最新 connect 请求，待清理完成后启动。 */
    private var pendingConnect: ConnectionRequest? = null
    /** 当前会话的 WebRTC 传输已由本会话 preparePeerConnection 成功建立。 */
    private var transportReady = false
    /** 当前会话是否仍占用共享传输（用于新 connect 抢占时立即清理旧 PC）。 */
    private var transportInUse = false
    /** 传输回调代际：媒体线程入口捕获，避免旧会话排队回调误拆新会话。 */
    @Volatile
    private var transportGeneration = 0L

    // 诊断计数（synchronized 读写，对齐 iPad @synchronized(self)）
    private val diagLock = Any()
    private var diagTotalMessages = 0L
    private var diagReadPropResp = 0L
    private var diagPropChanged = 0L
    private var diagSdpRequests = 0L
    private var diagFramesDroppedEvents = 0L
    private var diagLastFramesDropped = 0L
    private var diagRecordingStateMsgs = 0L
    private var diagRecordingFormatMsgs = 0L
    private var diagOtherPropMsgs = 0L
    private var diagUnmatchedWriteResponses = 0L
    private val diagPropertyHistogram = LongArray(64)

    private val wsListener = object : SignalSocketListener {
        override fun onOpen(socket: SignalSocket) {
            scheduler.runOnState {
                if (socket !== ws) return@runOnState
                handleWsOpen(socket)
            }
        }

        override fun onText(socket: SignalSocket, text: String) {
            scheduler.runOnState {
                if (socket !== ws) return@runOnState
                handleWsText(socket, text)
            }
        }

        override fun onBinary(socket: SignalSocket, data: ByteArray) {
            // iPad 版未实现 WebSocket 二进制回调：忽略（信令均为 JSON 文本帧）。
        }

        override fun onClose(socket: SignalSocket, code: Int, reason: String?) {
            scheduler.runOnState {
                if (socket !== ws) return@runOnState
                if (!dcOpen && wantConnected) {
                    teardownSessionClean(clean = false, shouldReconnect = true)
                }
            }
        }

        override fun onError(socket: SignalSocket, code: Int, message: String) {
            scheduler.runOnState {
                if (socket !== ws) return@runOnState
                if (!dcOpen && wantConnected) {
                    notifyErrorCode(code, message)
                    teardownSessionClean(clean = false, shouldReconnect = true)
                }
            }
        }
    }

    init {
        zoomStateField = zoomController.snapshot()
    }

    // =========================================================================
    // Connection lifecycle
    // =========================================================================

    override fun connect(request: ConnectionRequest) {
        scheduler.runOnState {
            reconnectToken++
            if (gracefulTeardownEpoch != 0L) {
                queuePendingConnect(request)
                return@runOnState
            }
            val hasGracefulOldSession = dcOpen || (wsAuthorized && ws?.isOpen == true)
            if (hasGracefulOldSession) {
                // 主动切换目标同样先优雅退场，待旧 WS/DC/PC 清理完成后再连接新目标。
                queuePendingConnect(request)
                teardownSessionClean(
                    clean = true,
                    shouldReconnect = false,
                    keepPendingConnect = true,
                )
                return@runOnState
            }
            abortActiveSessionForNewConnect()
            pendingConnect = null
            targetHost = request.host
            targetPort = if (request.port > 0) request.port else ProtocolEngine.DEFAULT_PORT
            targetPin = request.pin
            wantConnected = true
            reconnectBackoffMs = INITIAL_BACKOFF_MS
            sessionGen++
            startAttemptForGeneration(sessionGen, resolveReconnectPort = false)
        }
    }

    private fun queuePendingConnect(request: ConnectionRequest) {
        val port = if (request.port > 0) request.port else ProtocolEngine.DEFAULT_PORT
        pendingConnect = request.copy(port = port)
        wantConnected = true
        updateSessionState(SessionState.CONNECTING, "${request.host}:$port")
    }

    /**
     * 用户重新发起 connect（切换相机/手动重试）时静默清理旧会话：
     * 不发送 DISCONNECTED 中间态（避免 App 把旧会话拆除误判为新连接失败），但立即关闭旧 WS/DC/PC，
     * 使旧传输回调失去会话上下文，不会误伤新会话。
     */
    private fun abortActiveSessionForNewConnect() {
        reconnectToken++
        teardownEpoch++
        transportGeneration++
        stopHeartbeatTimer()
        val hadTransport = transportReady || dcOpen || wsAuthorized || transportInUse
        val wasDcOpen = dcOpen
        val oldWs = ws
        val oldTransport = transportField

        ws = null
        wsAuthorized = false
        dcOpen = false
        helloCompleted = false
        transportReady = false
        transportInUse = false
        recCommandInFlight = false
        isSwitchingPreviewProfile = false
        previewSwitchSeq++
        awaitingStopPreviewResponse = false
        previewSwitchIsRollback = false
        connectedAtMonotonicMs = 0L
        zoomController.resetForDisconnect()
        resetWriteState(clearReadOnly = true)
        cameraState = CameraStateReducer.initialState()

        if (wasDcOpen && oldTransport != null) {
            try {
                oldTransport.sendDataChannelData(ProtobufCodec.encodeDisconnectEvent(++nextMsgId))
            } catch (_: Throwable) {
            }
        }
        try {
            oldWs?.close()
        } catch (_: Throwable) {
        }
        if (hadTransport && oldTransport != null) {
            try {
                oldTransport.closeDataChannel()
            } catch (_: Throwable) {
            }
            try {
                oldTransport.closePeerConnection()
            } catch (_: Throwable) {
            }
        }
    }

    private fun startAttemptForGeneration(
        gen: Long,
        resolveReconnectPort: Boolean = false,
        announceState: Boolean = true,
    ) {
        if (gen != sessionGen || !wantConnected) return
        reconnectToken++
        teardownEpoch++
        transportGeneration++
        if (resolveReconnectPort) {
            val host = targetHost
            if (!host.isNullOrBlank()) {
                val oldPort = targetPort
                val resolved = try {
                    reconnectEndpointResolver?.invoke(host, oldPort)
                } catch (_: Throwable) {
                    null
                }
                val newHost = resolved?.first?.trim()?.takeIf { it.isNotEmpty() } ?: host
                val newPort = resolved?.second ?: oldPort
                if (newPort in 1..65535 && (newHost != host || newPort != oldPort)) {
                    targetHost = newHost
                    targetPort = newPort
                    logDiagEvent("[RECONNECT] endpoint updated $host:$oldPort -> $newHost:$newPort")
                }
            }
        }
        stopHeartbeatTimer()
        val oldWs = ws
        ws = null
        try {
            oldWs?.close()
        } catch (_: Throwable) {
        }
        wsAuthorized = false
        dcOpen = false
        transportReady = false
        helloCompleted = false
        recCommandInFlight = false
        isSwitchingPreviewProfile = false
        previewSwitchSeq++
        awaitingStopPreviewResponse = false
        previewSwitchIsRollback = false
        resetWriteState(clearReadOnly = true)

        if (announceState) {
            updateSessionState(SessionState.CONNECTING, "${targetHost ?: ""}:$targetPort")
        }
        emitConnectionStep(ConnectionStep.WS)

        val socket = socketFactory(wsListener)
        ws = socket
        transportField?.let { it.transportListener = this }
        socket.connect(targetHost ?: "", targetPort, "/", 10.0)
    }

    /** A fresh SRV for the same selected camera need not wait for the next 15s backoff. */
    internal fun onDiscoveredPortChanged(host: String, port: Int) {
        scheduler.runOnState {
            if (sessionState != SessionState.RECONNECTING || !wantConnected ||
                gracefulTeardownEpoch != 0L || host != targetHost || port == targetPort ||
                port !in 1..65535) return@runOnState
            val token = reconnectToken
            val generation = sessionGen
            // Allow the old DC and PC to finish closing. Recheck the selected identity.
            scheduler.schedule(350L) {
                if (token != reconnectToken || generation != sessionGen || !wantConnected ||
                    sessionState != SessionState.RECONNECTING || gracefulTeardownEpoch != 0L) return@schedule
                val resolved = runCatching { reconnectEndpointResolver?.invoke(host, targetPort) }.getOrNull()
                if (resolved != (host to port)) return@schedule
                logDiagEvent("[RECONNECT] fresh SRV port $targetPort -> $port")
                targetPort = port
                reconnectBackoffMs = INITIAL_BACKOFF_MS
                startAttemptForGeneration(generation)
            }
        }
    }

    override fun retryMissingStream(): Boolean {
        if (!autoReconnect || cameraState.isRecording || cameraState.isRecordingPaused) return false
        scheduler.runOnState {
            if (!wantConnected || !dcOpen || gracefulTeardownEpoch != 0L ||
                cameraState.isRecording || cameraState.isRecordingPaused || recCommandInFlight) return@runOnState
            sessionGen++
            teardownSessionClean(clean = true, shouldReconnect = true, missingPreview = true)
        }
        return true
    }

    override fun disconnect(clean: Boolean) {
        scheduler.runOnState {
            wantConnected = false
            pendingConnect = null
            reconnectToken++
            if (gracefulTeardownEpoch != 0L) {
                // 旧会话的优雅清理已在途：只取消待连请求，不打断 WS→DC→PC 的延迟清理。
                sessionGen++
                updateSessionState(SessionState.DISCONNECTED, null)
                return@runOnState
            }
            sessionGen++
            teardownSessionClean(clean = clean, shouldReconnect = false)
        }
    }

    private fun teardownSessionClean(
        clean: Boolean,
        shouldReconnect: Boolean,
        finalStateOverride: SessionState? = null,
        finalDetailOverride: String? = null,
        keepPendingConnect: Boolean = false,
        missingPreview: Boolean = false,
    ) {
        stopHeartbeatTimer()
        reconnectToken++
        val epoch = ++teardownEpoch
        transportGeneration++
        val teardownGen = sessionGen
        val wasOpenDc = dcOpen
        val wasAuthWs = wsAuthorized && (ws?.isOpen == true)
        val wsLocal = ws
        val transportLocal = transportField

        dcOpen = false
        helloCompleted = false
        wsAuthorized = false
        transportReady = false
        recCommandInFlight = false
        isSwitchingPreviewProfile = false
        previewSwitchSeq++
        awaitingStopPreviewResponse = false
        previewSwitchIsRollback = false
        ws = null
        zoomController.resetForDisconnect()
        resetWriteState(clearReadOnly = false)

        // 上一会话健康 >30s 时重置退避
        if (connectedAtMonotonicMs > 0L && (scheduler.nowMs() - connectedAtMonotonicMs) > 30_000L) {
            reconnectBackoffMs = INITIAL_BACKOFF_MS
        }
        connectedAtMonotonicMs = 0L

        if (!wasOpenDc && wasAuthWs) {
            // DC 建立前中止：发 bye_message 让相机端重置监听状态
            if (clean) gracefulTeardownEpoch = epoch
            sendWsJson(RemoteAuth.byeMessageJson(), wsLocal)
            scheduler.schedule(300L) {
                if (teardownEpoch != epoch) return@schedule
                if (clean && gracefulTeardownEpoch != epoch) return@schedule
                wsLocal?.close()
                transportLocal?.closePeerConnection()
                transportInUse = false
                if (clean) completeGracefulTeardown(epoch)
            }
        } else if (wasOpenDc && transportLocal != null) {
            if (clean) {
                // 优雅退场：先确保 DisconnectEvent 发出，WS/DC 保持 400ms 后一起关闭，再等 800ms 关 PC。
                gracefulTeardownEpoch = epoch
                // Blackmagic Camera 3.3.2 on Xiaomi can withdraw its listener after
                // DisconnectEvent. Stop only the preview, then relinquish the paired
                // signaling session. Other cameras retain the DataChannel path.
                val camera = cameraState
                val useSignaling = wasAuthWs && wsLocal != null && listOf(camera.deviceName, camera.modelName)
                    .any { it?.startsWith("Xiaomi", ignoreCase = true) == true }
                if (useSignaling) {
                    runCatching { transportLocal.sendDataChannelData(ProtobufCodec.encodeStopPreview(++nextMsgId)) }
                    scheduler.schedule(PREVIEW_DRAIN_MS) {
                        if (gracefulTeardownEpoch == epoch) {
                            val sent = runCatching {
                                wsLocal.isOpen && wsLocal.sendText(RemoteAuth.byeMessageJson())
                            }.getOrDefault(false)
                            if (!sent) sendDisconnectEventForGracefulTeardown(transportLocal, wsLocal, epoch)
                        }
                    }
                } else {
                    sendDisconnectEventForGracefulTeardown(transportLocal, wsLocal, epoch)
                }
                val holdMs = GRACEFUL_WS_HOLD_MS + if (useSignaling) PREVIEW_DRAIN_MS else 0L
                scheduler.schedule(holdMs) {
                    if (teardownEpoch != epoch || gracefulTeardownEpoch != epoch) return@schedule
                    try {
                        wsLocal?.close()
                    } catch (_: Throwable) {
                    }
                    try {
                        transportLocal.closeDataChannel()
                    } catch (_: Throwable) {
                    }
                    scheduler.schedule(GRACEFUL_PC_CLOSE_DELAY_MS) {
                        if (teardownEpoch != epoch || gracefulTeardownEpoch != epoch) return@schedule
                        try {
                            transportLocal.closePeerConnection()
                        } catch (_: Throwable) {
                        }
                        transportInUse = false
                        completeGracefulTeardown(epoch)
                    }
                }
            } else {
                // 非正常断开保持原有快速清理：立即关 WS → 150ms 关 DC → 100ms 关 PC
                wsLocal?.close()
                scheduler.schedule(150L) {
                    if (sessionGen != teardownGen || teardownEpoch != epoch) return@schedule
                    transportLocal.closeDataChannel()
                    scheduler.schedule(100L) {
                        if (sessionGen != teardownGen || teardownEpoch != epoch) return@schedule
                        transportLocal.closePeerConnection()
                        transportInUse = false
                    }
                }
            }
        } else {
            wsLocal?.close()
            transportLocal?.closePeerConnection()
            transportInUse = false
            if (pendingConnect != null) {
                gracefulTeardownEpoch = epoch
                completeGracefulTeardown(epoch)
            }
        }

        if (shouldReconnect && wantConnected && autoReconnect) {
            val delay = if (missingPreview || (clean && wasAuthWs && wasOpenDc &&
                listOf(cameraState.deviceName, cameraState.modelName).any { it?.startsWith("Xiaomi", true) == true })
            ) maxOf(11_000L, reconnectBackoffMs) else reconnectBackoffMs
            reconnectBackoffMs = min(reconnectBackoffMs * 2L, MAX_BACKOFF_MS)
            val gen = sessionGen
            val token = ++reconnectToken
            updateSessionState(
                SessionState.RECONNECTING,
                String.format(Locale.US, "Reconnecting in %.0fs", delay / 1000.0),
            )
            scheduler.schedule(delay) {
                if (token != reconnectToken || gen != sessionGen || !wantConnected) return@schedule
                startAttemptForGeneration(gen, resolveReconnectPort = true)
            }
        } else if (!keepPendingConnect) {
            wantConnected = false
            if (finalStateOverride != null) {
                updateSessionState(finalStateOverride, finalDetailOverride)
            } else {
                updateSessionState(SessionState.DISCONNECTED, null)
            }
        }
    }

    /**
     * 优雅断开期间确保 DisconnectEvent 送达：本地 DC 发送返回 false 时有限补发（同一消息），
     * 仍失败则在 WS 保持窗口内改用信令 bye_message 兜底。
     */
    private fun sendDisconnectEventForGracefulTeardown(
        transport: WebRtcTransport,
        wsSocket: SignalSocket?,
        epoch: Long,
    ) {
        val payload = ProtobufCodec.encodeDisconnectEvent(++nextMsgId)
        var attemptsLeft = GRACEFUL_DISCONNECT_SEND_ATTEMPTS
        fun trySend() {
            if (teardownEpoch != epoch || gracefulTeardownEpoch != epoch) return
            val sent = try {
                transport.sendDataChannelData(payload)
            } catch (_: Throwable) {
                false
            }
            if (sent) return
            attemptsLeft--
            if (attemptsLeft > 0) {
                scheduler.schedule(GRACEFUL_DISCONNECT_RETRY_INTERVAL_MS) { trySend() }
                return
            }
            try {
                sendWsJson(RemoteAuth.byeMessageJson(), wsSocket)
            } catch (_: Throwable) {
            }
        }
        trySend()
    }

    /** 旧会话清理全部完成：允许新连接启动；若有排队的切换请求则立即开始连接新目标。 */
    private fun completeGracefulTeardown(epoch: Long) {
        if (gracefulTeardownEpoch != epoch) return
        gracefulTeardownEpoch = 0L
        val request = pendingConnect ?: return
        pendingConnect = null
        if (!wantConnected) return
        targetHost = request.host
        targetPort = if (request.port > 0) request.port else ProtocolEngine.DEFAULT_PORT
        targetPin = request.pin
        reconnectBackoffMs = INITIAL_BACKOFF_MS
        sessionGen++
        startAttemptForGeneration(sessionGen, resolveReconnectPort = false, announceState = false)
    }

    // =========================================================================
    // WebSocket signaling
    // =========================================================================

    private fun handleWsOpen(socket: SignalSocket) {
        updateSessionState(SessionState.AUTHENTICATING, "Handshake")
        emitConnectionStep(ConnectionStep.HELLO)
        val info = RemoteAuth.participantInfo(
            uuid = controllerUuid,
            deviceName = controllerName,
            modelName = "iPad Pro",
            slateName = controllerName,
        )
        val nonceHex = RemoteAuth.generateClientNonceHex()
        sendWsJson(RemoteAuth.helloRequestJson(info, nonceHex), socket)
    }

    private fun handleWsText(socket: SignalSocket, text: String) {
        val msg = MiniJson.parseObjectOrNull(text) ?: return
        val type = msg["type"] as? String ?: return
        val payload = (msg["data"] as? Map<*, *>) ?: emptyMap<String, Any?>()

        if (diagEnabled && (type == "sdp_offer" || type == "bye_message")) {
            val sdpLen = (payload["value"] as? String)?.length ?: 0
            diagEmitEvent("[DIAG_EVT] ws_$type len=$sdpLen")
        }

        when (type) {
            "hello_response" -> {
                val remoteInfo = (payload["info"] as? Map<*, *>) ?: emptyMap<String, Any?>()
                cameraState = cameraState.copy(
                    deviceName = remoteInfo["device_name"] as? String,
                    modelName = remoteInfo["model_name"] as? String,
                    slateName = (remoteInfo["slate_name"] as? String)?.takeUnless { sensitiveSlate.containsMatchIn(it) },
                )
                if ((payload["status"] as? String) == "busy") {
                    notifyErrorCode(ERR_BUSY, MSG_BUSY)
                    teardownSessionClean(clean = false, shouldReconnect = true)
                    return
                }
                val nonceHex = payload["nonce"] as? String
                val pwHash = RemoteAuth.passwordHashForPIN(targetPin ?: "", nonceHex)
                if (pwHash == null) {
                    notifyErrorCode(ERR_INVALID_NONCE, MSG_INVALID_NONCE)
                    teardownSessionClean(clean = false, shouldReconnect = false)
                    return
                }
                emitConnectionStep(ConnectionStep.PIN)
                sendWsJson(RemoteAuth.connRequestJson(pwHash), socket)
            }

            "conn_response" -> {
                when (payload["status"] as? String) {
                    "authorized" -> {
                        wsAuthorized = true
                        updateSessionState(SessionState.NEGOTIATING, cameraState.deviceName)
                        emitConnectionStep(ConnectionStep.SDP)
                        val t = transportField
                        if (t != null) {
                            t.transportListener = this
                            val prepared = t.preparePeerConnection()
                            transportInUse = prepared
                            transportReady = prepared
                            if (!prepared) {
                                notifyErrorCode(ERR_WEBRTC_INIT, MSG_WEBRTC_INIT)
                                teardownSessionClean(clean = false, shouldReconnect = true)
                            }
                        }
                    }
                    "busy" -> {
                        notifyErrorCode(ERR_BUSY, MSG_BUSY)
                        teardownSessionClean(clean = false, shouldReconnect = true)
                    }
                    else -> {
                        // 错误 PIN：不自动重连；按契约进入 ERROR("PIN 认证失败")
                        wantConnected = false
                        teardownSessionClean(
                            clean = false,
                            shouldReconnect = false,
                            finalStateOverride = SessionState.ERROR,
                            finalDetailOverride = MSG_PIN_AUTH_FAILED,
                        )
                        notifyErrorCode(ERR_WRONG_PIN, MSG_WRONG_PIN)
                    }
                }
            }

            "sdp_offer" -> {
                val sdp = payload["value"] as? String ?: return
                // 相机端有时先发不含 m= 的空 Offer
                if (!sdp.contains("\nm=")) {
                    sendWsJson(RemoteAuth.sdpAnswerJson(RemoteAuth.EMPTY_SDP_ANSWER), socket)
                    return
                }
                transportField?.handleRemoteSdpOffer(sdp, 0L)
            }

            "ice_candidate" -> {
                val cand = payload["value"] as? String
                if (cand != null && cand.startsWith("candidate:")) {
                    transportField?.addRemoteIceCandidate(cand, null, 0)
                }
            }

            "bye_message" -> {
                if (!dcOpen) {
                    teardownSessionClean(clean = false, shouldReconnect = true)
                }
            }
        }
    }

    private fun sendWsJson(json: String, target: SignalSocket?) {
        if (target == null || !target.isOpen) return
        target.sendText(json)
    }

    // =========================================================================
    // WebRtcTransport.Listener（媒体线程 → 协议状态线程）
    // =========================================================================

    override fun onSdpAnswer(sdpAnswer: String, subordinateMsgId: Long) {
        val generation = transportGeneration
        scheduler.runOnState {
            if (generation != transportGeneration || !wantConnected || !transportReady || !wsAuthorized) return@runOnState
            if (subordinateMsgId == 0L) {
                sendWsJson(RemoteAuth.sdpAnswerJson(sdpAnswer), ws)
            } else if (dcOpen) {
                val t = transportField ?: return@runOnState
                val payload = ProtobufCodec.encodeWebrtcSdpResponse(
                    ++nextMsgId,
                    subordinateMsgId,
                    sdpAnswer.toByteArray(Charsets.UTF_8),
                )
                t.sendDataChannelData(payload)
            }
        }
    }

    override fun onLocalIceCandidate(candidateSdp: String, sdpMid: String?, sdpMLineIndex: Int) {
        val generation = transportGeneration
        scheduler.runOnState {
            if (generation != transportGeneration || !wantConnected || !transportReady || !wsAuthorized) return@runOnState
            val s = ws
            if (s != null && s.isOpen && candidateSdp.isNotEmpty()) {
                sendWsJson(RemoteAuth.iceCandidateJson(candidateSdp), s)
            }
        }
    }

    override fun onDataChannelOpen() {
        val generation = transportGeneration
        scheduler.runOnState {
            if (generation != transportGeneration || !wantConnected || !transportReady || !wsAuthorized || dcOpen) return@runOnState
            dcOpen = true
            lastRxMonotonicMs = scheduler.nowMs()
            emitConnectionStep(ConnectionStep.DATA_CHANNEL)
            val payload = ProtobufCodec.encodeHelloRequest(++nextMsgId, controllerName)
            sendDc(payload)
        }
    }

    override fun onDataChannelData(data: ByteArray) {
        if (data.isEmpty()) return
        val copied = data.copyOf()
        val generation = transportGeneration
        scheduler.runOnState {
            if (generation != transportGeneration || !wantConnected || !transportReady || !dcOpen) return@runOnState
            lastRxMonotonicMs = scheduler.nowMs()
            for (message in ProtobufCodec.decodeSubordinateMessages(copied)) {
                handleSubordinateMessage(message)
            }
        }
    }

    override fun onDataChannelClosed() {
        val generation = transportGeneration
        scheduler.runOnState {
            if (generation == transportGeneration && wantConnected && transportReady && dcOpen) {
                teardownSessionClean(clean = false, shouldReconnect = wantConnected)
            }
        }
    }

    override fun onTransportStateChanged(state: String) {
        val generation = transportGeneration
        scheduler.runOnState {
            if (generation != transportGeneration || !wantConnected || !transportReady || !wsAuthorized) return@runOnState
            if (state == "ICE_CONNECTED") emitConnectionStep(ConnectionStep.ICE)
            if (state == "DTLS_CONNECTED") emitConnectionStep(ConnectionStep.DTLS)
            // 对齐 iPad CMRemoteController.m:435：只处理 failed / closed（disconnected 不触发拆除，ICE 可自行恢复）。
            if (state.equals("failed", ignoreCase = true) || state.equals("closed", ignoreCase = true)) {
                if (dcOpen || wsAuthorized) {
                    teardownSessionClean(clean = false, shouldReconnect = wantConnected)
                }
            }
        }
    }

    // =========================================================================
    // Protobuf message dispatch
    // =========================================================================

    private fun sendDc(payload: ByteArray): Boolean =
        transportField?.sendDataChannelData(payload) ?: false

    private fun handleSubordinateMessage(m: PbSubordinateMessage) {
        if (diagEnabled) {
            synchronized(diagLock) { diagTotalMessages++ }
        }
        when (m.kind) {
            SubKind.HEARTBEAT_REQUEST -> {
                sendDc(ProtobufCodec.encodeHeartbeatResponse(++nextMsgId, m.messageId))
            }

            SubKind.HELLO_RESPONSE -> {
                helloCompleted = true
                connectedAtMonotonicMs = scheduler.nowMs()
                if (m.appVersion.isNotEmpty()) {
                    cameraState = cameraState.copy(appVersion = m.appVersion)
                }
                if (m.deviceModel.isNotEmpty() && cameraState.modelName.isNullOrEmpty()) {
                    cameraState = cameraState.copy(modelName = m.deviceModel)
                }
                val codecs = ArrayList<RemoteVideoCodec>(m.codecs.size)
                for (wire in m.codecs) {
                    RemoteVideoCodec.values().firstOrNull { it.wire == wire }?.let { codecs.add(it) }
                }
                cameraState = cameraState.copy(supportedVideoCodecs = codecs)

                // 记住上次连接相机元数据（PIN 永不在此处）
                val host = targetHost
                if (!host.isNullOrEmpty()) {
                    val camKey = "manual-${host.lowercase(Locale.ROOT)}:$targetPort"
                    lastCameraMemory?.save(camKey, host, targetPort, cameraState.deviceName)
                }

                startHeartbeatTimer()
                readAllPropertiesInternal()
                emitConnectionStep(ConnectionStep.PROTO_HELLO)
                updateSessionState(SessionState.CONNECTED, cameraState.deviceName)
            }

            SubKind.READ_PROPERTY_RESPONSE, SubKind.PROPERTY_CHANGED_EVENT -> {
                if (diagEnabled) {
                    synchronized(diagLock) {
                        if (m.kind == SubKind.READ_PROPERTY_RESPONSE) diagReadPropResp++ else diagPropChanged++
                        val prop = m.property
                        if (prop != null) {
                            val pid = prop.id
                            if (pid in 0..63) diagPropertyHistogram[pid]++
                            when (pid) {
                                PropId.RECORDING_STATE -> diagRecordingStateMsgs++
                                PropId.RECORDING_FORMAT -> diagRecordingFormatMsgs++
                                else -> diagOtherPropMsgs++
                            }
                        }
                    }
                }
                // P1-14：READ_PROPERTY_RESPONSE 按 controller_message_id 精确匹配请求；不匹配/过期请求丢弃。
                // 注：实测相机（Xiaomi 3.3.2）read response 的 controller_message_id 为 0，此时按属性值接受。
                if (m.kind == SubKind.READ_PROPERTY_RESPONSE && m.controllerMessageId > 0L) {
                    val expectedPid = pendingReadProps.remove(m.controllerMessageId)
                    if (expectedPid == null) {
                        logDiagEvent("[READ] stale/unmatched read response cmid=${m.controllerMessageId}")
                        return
                    }
                    val prop = m.property
                    if (prop != null && prop.id != expectedPid) {
                        logDiagEvent("[READ] mismatched property cmid=${m.controllerMessageId} expected=$expectedPid got=${prop.id}")
                        return
                    }
                }
                val prop = m.property
                if (prop != null) {
                    if (m.kind == SubKind.READ_PROPERTY_RESPONSE && m.controllerMessageId == 0L) {
                        // 兼容 controller_message_id=0：移除该属性最早的待匹配读取请求
                        val it = pendingReadProps.entries.iterator()
                        while (it.hasNext()) {
                            if (it.next().value == prop.id) {
                                it.remove()
                                break
                            }
                        }
                    }
                    if (prop.id == PropId.CAM_FOCUS && m.kind == SubKind.READ_PROPERTY_RESPONSE &&
                        m.controllerMessageId > 0 && verifyFocusRead(m.controllerMessageId, prop)) return
                    extendedPendingIds.remove(prop.id)
                    applyPropertyFromCamera(prop, scheduler.nowMs())
                }
            }

            SubKind.WRITE_PROPERTY_RESPONSE -> handleWritePropertyResponse(m)

            SubKind.START_PREVIEW_RESPONSE -> {
                if (m.statusCode != 0 && m.statusCode != 1 && isSwitchingPreviewProfile) {
                    handlePreviewSwitchFailure("相机拒绝该监看帧率，已恢复上一档位")
                }
            }

            SubKind.STOP_PREVIEW_RESPONSE -> {
                if (isSwitchingPreviewProfile && awaitingStopPreviewResponse) {
                    awaitingStopPreviewResponse = false
                    val gen = sessionGen
                    val swSeq = previewSwitchSeq
                    scheduler.schedule(120L) {
                        sendStartPreviewForSwitchGen(gen, swSeq)
                    }
                }
            }

            SubKind.WEBRTC_SDP_REQUEST -> {
                val sdpBytes = m.sdp
                if (sdpBytes != null && sdpBytes.isNotEmpty()) {
                    if (diagEnabled) {
                        synchronized(diagLock) { diagSdpRequests++ }
                        diagEmitEvent("[DIAG_EVT] dc_sdp_request msgid=${m.messageId} len=${sdpBytes.size}")
                    }
                    val sdp = String(sdpBytes, Charsets.UTF_8)
                    transportField?.handleRemoteSdpOffer(sdp, m.messageId)
                    updateSessionState(SessionState.PREVIEWING, cameraState.deviceName)
                }
            }

            SubKind.FRAMES_DROPPED_EVENT -> {
                if (diagEnabled) {
                    synchronized(diagLock) {
                        diagFramesDroppedEvents++
                        diagLastFramesDropped = m.framesDropped
                    }
                    diagEmitEvent("[DIAG_EVT] frames_dropped_event count=${m.framesDropped}")
                }
            }

            SubKind.START_RECORDING_RESPONSE,
            SubKind.STOP_RECORDING_RESPONSE,
            SubKind.PAUSE_RECORDING_RESPONSE -> {
                val wasStart = m.kind == SubKind.START_RECORDING_RESPONSE
                recCommandInFlight = false
                if (m.statusCode != 0 && m.statusCode != 1) {
                    notifyRecordingFailure(wasStart, m.statusCode)
                }
                // 始终回读相机权威录制状态（不做乐观更新）
                sendReadProperty(PropId.RECORDING_STATE)
            }

            SubKind.DISCONNECT_EVENT -> {
                teardownSessionClean(clean = false, shouldReconnect = wantConnected)
            }

            SubKind.ERROR_EVENT -> {
                notifyErrorCode(m.statusCode, "相机错误事件（${m.statusCode}）")
            }

            else -> Unit
        }
    }

    // =========================================================================
    // Write response handling (P1-14 / P1-7 / P2-4)
    // =========================================================================

    private fun handleWritePropertyResponse(m: PbSubordinateMessage) {
        val cmid = m.controllerMessageId
        var pending: PendingWrite? = null
        if (cmid > 0L) {
            pending = pendingWritePropByMsgId.remove(cmid)
        } else {
            // 实测 Blackmagic Camera 3.3.2（Xiaomi）：所有 WRITE_PROPERTY_RESPONSE 的 controller_message_id=0，
            // 成功响应不带 property 回显，失败响应（status=2/3/4）可带 property。归属策略：
            //   1) 响应带 property → 按属性 id 匹配对应槽位最早在途写；
            //   2) 响应不带 property → 按发送顺序 FIFO 匹配最早在途写（相机按顺序逐条应答；仅 1 条在途时等价精确匹配）。
            val respPropId = m.property?.id ?: PropId.UNSPECIFIED
            if (respPropId != PropId.UNSPECIFIED) {
                val match = pendingWritePropByMsgId.entries.firstOrNull { it.value.propId == respPropId }
                if (match != null) pending = pendingWritePropByMsgId.remove(match.key)
            }
            if (pending == null && m.property == null) {
                val first = pendingWritePropByMsgId.entries.firstOrNull()
                if (first != null) pending = pendingWritePropByMsgId.remove(first.key)
            }
        }
        if (pending == null) {
            // P1-14：不匹配/过期响应 → 仅计数并记录日志，不清其它 pending。
            synchronized(diagLock) { diagUnmatchedWriteResponses++ }
            logDiagEvent("[WRITE] unmatched response cmid=$cmid status=${m.statusCode}")
            return
        }
        val matchedMsgId = pending.msgId
        inFlightSpecs.remove(matchedMsgId)
        val pid = pending.propId
        val ok = m.statusCode == 0 || m.statusCode == 1
        val now = scheduler.nowMs()
        if (cmid == 0L) {
            logDiagEvent("[WRITE] cmid=0 matched msg=$matchedMsgId prop=$pid status=${m.statusCode} hasProp=${m.property != null}")
        }

        if (pid == PropId.ACTIVE_CAM) {
            zoomController.handleActiveCamWriteCompletedSuccess(ok)
            if (ok) {
                val prop = m.property
                if (prop != null) applyPropertyFromCamera(prop, now) else sendReadProperty(pid)
            } else {
                val prop = m.property
                if (prop != null) applyPropertyFromCamera(prop, now) else sendReadProperty(pid)
                notifyWriteFailureForProperty(pid, m.statusCode, pending, null)
            }
            return
        }

        if (pid == PropId.CAM_ZOOM) {
            val silentlyRetried = zoomController.handleZoomWriteCompleted(matchedMsgId, ok)
            if (ok) {
                val prop = m.property
                if (prop != null) applyPropertyFromCamera(prop, now)
                // P1-13 规则 9：写成功且无 property 回读时不再立即回读（由 280ms 校准/失败回读负责）
            } else if (!silentlyRetried) {
                val prop = m.property
                if (prop != null) applyPropertyFromCamera(prop, now) else sendReadProperty(pid)
                notifyWriteFailureForProperty(pid, m.statusCode, pending, null)
            }
            return
        }

        val slot = writeSlots[pid]
        if (slot != null) {
            // 角度写特定处理：status=2 → 自动回退 speed 一次（不先报失败）
            val angleCtx = if (pid == PropId.CAM_SHUTTER) shutterAngleCtxByMsgId.remove(matchedMsgId) else null
            if (!ok && pid == PropId.CAM_SHUTTER && angleCtx != null && !angleCtx.isFallback) {
                if (m.statusCode == 2) {
                    slot.inFlight = null
                    slot.inFlightSpec = null
                    slot.ttlSeq++
                    val prop = m.property
                    if (prop != null) applyPropertyFromCamera(prop, now)
                    triggerShutterAngleFallback(slot, angleCtx)
                    return
                }
            }
            if (ok) {
                val ackedSpec = if (slot.inFlight?.msgId == matchedMsgId) slot.inFlightSpec else null
                if (slot.inFlight?.msgId == matchedMsgId) {
                    slot.inFlight = null
                    slot.inFlightSpec = null
                }
                slot.ttlSeq++
                val prop = m.property
                if (prop != null) applyPropertyFromCamera(prop, now)
                onSlotAckSuccess(slot, pending, ackedSpec, angleCtx, now)
                if (m.property == null && slot.inFlight == null && slot.latestSpec == null) {
                    // 成功但无 echo property：回读确认相机值（old 行为保留；结算窗口会过滤旧回读）
                    sendReadProperty(pid)
                }
            } else {
                if (slot.inFlight?.msgId == matchedMsgId) {
                    slot.inFlight = null
                    slot.inFlightSpec = null
                }
                slot.ttlSeq++
                slot.settle = null
                val prop = m.property
                if (prop != null) applyPropertyFromCamera(prop, now) else sendReadProperty(pid)
                if (m.statusCode == 3) markReadOnly(pid, slot)
                notifyWriteFailureForProperty(pid, m.statusCode, pending, angleCtx)
                // 用户继续拖产生的新 pending 不覆盖；单飞行释放后继续发送最新
                val latest = slot.latestSpec
                if (latest != null) {
                    if (latest.isFinal) {
                        slot.latestSpec = null
                        slot.sendAfterAck = false
                        sendSpec(slot, latest)
                    } else {
                        maybeSendTrailing(slot, now)
                    }
                }
            }
            return
        }

        // 非合并写（LUT / POI / Framerate 等）：精确匹配后按旧语义回执/回读/失败回调
        if (!ok) {
            val prop = m.property
            if (prop != null) applyPropertyFromCamera(prop, now) else sendReadProperty(pid)
            notifyWriteFailureForProperty(pid, m.statusCode, pending, null)
        } else {
            val prop = m.property
            if (prop != null) applyPropertyFromCamera(prop, now) else sendReadProperty(pid)
        }
    }

    // =========================================================================
    // Property apply with settle-window filter (P1-14)
    // =========================================================================

    private fun applyPropertyFromCamera(prop: PbProperty, now: Long): Boolean {
        val slot = writeSlots[prop.id]
        if (slot != null) {
            val settle = slot.settle
            if (settle != null) {
                if (now >= settle.untilMs) {
                    slot.settle = null
                } else if (!matchesSettle(prop, settle)) {
                    // 结算窗口内的旧/不匹配回读：忽略，不覆盖相机确认值
                    return false
                } else {
                    slot.settle = null
                }
            }
        }
        cameraState = CameraStateReducer.apply(cameraState, prop, now)
        zoomController.handleCameraPropertyUpdated(prop.id)
        notifyPropertyUpdate(prop.id)
        return true
    }

    private fun matchesSettle(prop: PbProperty, settle: SettleState): Boolean {
        if (prop.id == PropId.CAM_SHUTTER) {
            if (settle.angleTarget) {
                if (prop.hasShutterAngle && abs(prop.shutterAngle.toDouble() - settle.target) <= 0.5) return true
                val den = settle.altTarget
                if (den != null && prop.hasShutterSpeed && prop.shutterSpeed.den > 0 &&
                    abs(prop.shutterSpeed.den.toDouble() - den) <= max(1.0, den * 0.02)
                ) return true
                return false
            } else {
                if (prop.hasShutterSpeed && prop.shutterSpeed.den > 0 &&
                    abs(prop.shutterSpeed.den.toDouble() - settle.target) <= max(1.0, settle.target * 0.02)
                ) return true
                if (prop.hasShutterAngle && prop.shutterAngle > 0f) {
                    val expected = ShutterMath.angleForDenominator(settle.target.toInt(), cameraState.frameRate)
                    if (abs(prop.shutterAngle.toDouble() - expected) <= 1.0) return true
                }
                return false
            }
        }
        val incoming = comparableValueFor(prop) ?: return true
        return abs(incoming - settle.target) <= settle.tolerance
    }

    private fun comparableValueFor(prop: PbProperty): Double? = when (prop.id) {
        PropId.CAM_SENSIBILITY -> if (prop.iso > 0) prop.iso.toDouble() else null
        PropId.CAM_WHITE_BALANCE -> if (prop.whiteBalanceKelvin > 0) prop.whiteBalanceKelvin.toDouble() else null
        PropId.CAM_TINT -> prop.tint.toDouble()
        PropId.CAM_SHUTTER -> when {
            prop.hasShutterAngle -> prop.shutterAngle.toDouble()
            prop.hasShutterSpeed && prop.shutterSpeed.den > 0 -> prop.shutterSpeed.den.toDouble()
            else -> null
        }
        PropId.CAM_EXPOSURE_COMP -> prop.exposureCompStops.toDouble()
        PropId.CAM_FOCUS -> if (prop.hasFocusValue) prop.focusValue.toDouble() else null
        PropId.CAM_STABILIZATION -> prop.stabilizationLevel.toDouble()
        PropId.CAM_APERTURE -> prop.aperture.toDouble()
        PropId.CAM_LIGHT -> prop.lightValue.toDouble()
        PropId.CAM_AUTO_EXPOSURE_PREFERENCE -> prop.autoExposurePreference.toDouble()
        else -> null
    }

    // =========================================================================
    // Heartbeat (2s interval / 12s watchdog)
    // =========================================================================

    private fun startHeartbeatTimer() {
        stopHeartbeatTimer()
        val token = ++heartbeatToken
        scheduleHeartbeatTick(token)
    }

    private fun scheduleHeartbeatTick(token: Long) {
        scheduler.schedule(HEARTBEAT_INTERVAL_MS) {
            if (token != heartbeatToken) return@schedule
            if (dcOpen) {
                if ((scheduler.nowMs() - lastRxMonotonicMs) > HEARTBEAT_WATCHDOG_MS) {
                    teardownSessionClean(clean = true, shouldReconnect = wantConnected)
                    return@schedule
                }
                sendDc(ProtobufCodec.encodeHeartbeatRequest(++nextMsgId))
            }
            scheduleHeartbeatTick(token)
        }
    }

    private fun stopHeartbeatTimer() {
        heartbeatToken++
    }

    // =========================================================================
    // Preview & property reads
    // =========================================================================

    private fun preferredVideoCodec(): Int =
        if (cameraState.supportedVideoCodecs.contains(RemoteVideoCodec.H264)) PbCodec.H264 else PbCodec.H265_MAIN

    private fun resolvedPreviewFps(fps: Int): Int {
        if (fps > 0) return fps
        return when (previewProfile) {
            PreviewProfile.FPS24 -> 24
            PreviewProfile.FPS30 -> 30
            PreviewProfile.FPS60 -> 60
            PreviewProfile.AUTO_CAP30 -> {
                val s = cameraState
                var camFps = if (s.fpsDen > 0) s.fpsNum / s.fpsDen else 30
                if (camFps == 0) camFps = 30
                if (camFps > 30) 30 else camFps
            }
        }
    }

    override fun startPreview(fps: Int, audioChannels: Int) {
        scheduler.runOnState {
            if (!dcOpen) return@runOnState
            val num = resolvedPreviewFps(fps)
            val payload = ProtobufCodec.encodeStartPreview(
                ++nextMsgId,
                preferredVideoCodec(),
                num,
                1,
                if (audioChannels > 0) audioChannels else 2,
            )
            sendDc(payload)
            emitConnectionStep(ConnectionStep.PREVIEW)
        }
    }

    override fun applyPreviewProfile(profile: PreviewProfile) {
        scheduler.runOnState {
            if (!dcOpen) {
                previewProfile = profile
                return@runOnState
            }
            val wasPreviewing = sessionState == SessionState.PREVIEWING
            if (!wasPreviewing) {
                previewProfile = profile
                return@runOnState
            }
            if (isSwitchingPreviewProfile && pendingPreviewProfile == profile) {
                return@runOnState
            }
            if (!isSwitchingPreviewProfile) {
                previousPreviewProfile = previewProfile
            }
            pendingPreviewProfile = profile
            previewProfile = profile
            isSwitchingPreviewProfile = true
            previewSwitchIsRollback = false
            notifyBeginSwitchingPreviewProfile(profile)
            executePreviewRenegotiationForProfile(profile, isRollback = false)
        }
    }

    private fun sendStartPreviewForSwitchGen(gen: Long, swSeq: Long) {
        if (sessionGen != gen || previewSwitchSeq != swSeq || !dcOpen) return
        awaitingStopPreviewResponse = false
        val num = resolvedPreviewFps(0)
        val payload = ProtobufCodec.encodeStartPreview(++nextMsgId, preferredVideoCodec(), num, 1, 2)
        sendDc(payload)
        emitConnectionStep(ConnectionStep.PREVIEW)
    }

    private fun executePreviewRenegotiationForProfile(profile: PreviewProfile, isRollback: Boolean) {
        val gen = sessionGen
        val swSeq = ++previewSwitchSeq
        awaitingStopPreviewResponse = true

        // 通知媒体层重置解包器/解码器，同时保留最后一帧画面
        transportField?.prepareForPreviewRenegotiation()

        sendDc(ProtobufCodec.encodeStopPreview(++nextMsgId))

        // 等 StopPreviewResponse；450ms 兜底（二者互斥，谁先到谁触发，不得重复发 StartPreview）
        scheduler.schedule(450L) {
            if (awaitingStopPreviewResponse) {
                sendStartPreviewForSwitchGen(gen, swSeq)
            }
        }

        // 4.5s 恢复看门狗：新流未恢复则自动回滚到上一档位
        scheduler.schedule(4500L) {
            if (sessionGen != gen || previewSwitchSeq != swSeq || !isSwitchingPreviewProfile) return@schedule
            if (!isRollback) {
                handlePreviewSwitchFailure("切换监看帧率超时，已自动回退至上一档位")
            } else {
                isSwitchingPreviewProfile = false
                notifyCompleteSwitchingPreviewProfile(
                    previewProfile,
                    success = false,
                    reason = "监看流恢复超时，请检查网络连接",
                )
            }
        }
    }

    private fun handlePreviewSwitchFailure(reason: String) {
        if (!isSwitchingPreviewProfile) return
        if (previewSwitchIsRollback) {
            isSwitchingPreviewProfile = false
            notifyCompleteSwitchingPreviewProfile(previewProfile, success = false, reason = reason)
            return
        }
        previewSwitchIsRollback = true
        val fallback = previousPreviewProfile
        previewProfile = fallback
        pendingPreviewProfile = fallback
        notifyCompleteSwitchingPreviewProfile(fallback, success = false, reason = reason)
        executePreviewRenegotiationForProfile(fallback, isRollback = true)
    }

    override fun notifyPreviewStreamRecovered() {
        scheduler.runOnState {
            if (!isSwitchingPreviewProfile) return@runOnState
            isSwitchingPreviewProfile = false
            previewSwitchSeq++
            val wasRollback = previewSwitchIsRollback
            previewSwitchIsRollback = false
            if (!wasRollback) {
                notifyCompleteSwitchingPreviewProfile(previewProfile, success = true, reason = null)
            }
        }
    }

    override fun stopPreview() {
        scheduler.runOnState {
            if (!dcOpen) return@runOnState
            sendDc(ProtobufCodec.encodeStopPreview(++nextMsgId))
            if (sessionState == SessionState.PREVIEWING) {
                updateSessionState(SessionState.CONNECTED, cameraState.deviceName)
            }
        }
    }

    override fun readAllProperties() {
        scheduler.runOnState { readAllPropertiesInternal() }
    }

    private fun readAllPropertiesInternal() {
        if (!dcOpen) return
        for (pid in CORE_PROPERTY_IDS) {
            sendReadProperty(pid)
        }
        // P2-4：核心列表之后读取扩展属性（2s 无响应标记 unsupported，不阻塞核心连接）。
        for (pid in EXTENDED_PROPERTY_IDS) {
            extendedPendingIds.add(pid)
            sendReadProperty(pid)
        }
        // 43 CONTINUOUS_RECORDING / 44 FLICKER_FREE_SHUTTER：小米 Blackmagic Camera 3.3.2 的 CameraControl.PropertyId
        // proto 枚举未定义这两个值，收到 READ_PROPERTY 会在相机端 setNumber 抛 IllegalArgumentException 导致相机进程崩溃
        // （真机 BUG_xiaomi_camera_crash_by_app.txt）。因此不发送读取，仅等待 2s 超时标记 unsupported（若相机主动推送则正常解析）。
        extendedPendingIds.add(PropId.CONTINUOUS_RECORDING)
        extendedPendingIds.add(PropId.FLICKER_FREE_SHUTTER)
        armExtendedReadTimeout()
    }

    private fun armExtendedReadTimeout() {
        val seq = ++extendedReadSeq
        scheduler.schedule(EXTENDED_READ_TIMEOUT_MS) {
            if (seq != extendedReadSeq) return@schedule
            if (extendedPendingIds.isEmpty()) return@schedule
            val now = scheduler.nowMs()
            if (extendedPendingIds.remove(PropId.CONTINUOUS_RECORDING)) {
                cameraState = cameraState.copy(continuousRecordingUnsupported = true)
                notifyPropertyUpdate(PropId.CONTINUOUS_RECORDING)
            }
            if (extendedPendingIds.remove(PropId.FLICKER_FREE_SHUTTER)) {
                cameraState = cameraState.copy(flickerFreeShutterUnsupported = true)
                notifyPropertyUpdate(PropId.FLICKER_FREE_SHUTTER)
            }
            extendedPendingIds.clear()
            if (diagEnabled) {
                logDiagEvent("[EXT] read timeout at ${now}ms; unsupported flags updated")
            }
        }
    }

    private fun sendReadProperty(propId: Int) {
        if (!dcOpen) return
        val msgId = ++nextMsgId
        // 同一属性新的读取使旧请求过期；用写入覆盖时同样作废旧读取
        invalidatePendingReadsForProp(propId)
        pendingReadProps[msgId] = propId
        while (pendingReadProps.size > 128) {
            val oldest = pendingReadProps.keys.firstOrNull() ?: break
            pendingReadProps.remove(oldest)
        }
        sendDc(ProtobufCodec.encodeReadProperty(msgId, propId))
    }

    private fun invalidatePendingReadsForProp(propId: Int) {
        val it = pendingReadProps.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value == propId) it.remove()
        }
    }

    // =========================================================================
    // Camera controls / P1-14 write coalescer (single-flight + 66ms throttle)
    // =========================================================================

    /** 合并写槽位（每个可写连续/离散参数属性独立）。 */
    private class ParamSlot(val propId: Int, val paramKey: String) {
        var focusCheckId = 0L
        var latestSpec: WriteSpec? = null
        var inFlight: PendingWrite? = null
        var inFlightSpec: WriteSpec? = null
        var lastSentMs: Long = -1_000_000L
        var trailingSeq: Long = 0L
        var ttlSeq: Long = 0L
        var sendAfterAck: Boolean = false
        var settle: SettleState? = null
        var readOnly: Boolean = false
    }

    private class SettleState(
        val target: Double,
        val altTarget: Double?,
        val angleTarget: Boolean,
        val tolerance: Double,
        val untilMs: Long,
    )

    /** 一次参数写的完整甜点（编码闭包 + 校验/回滚元数据）。 */
    private class WriteSpec(
        val propId: Int,
        val paramKey: String,
        val targetValue: Double?,
        val rangeMin: Double?,
        val rangeMax: Double?,
        val isAuto: Boolean,
        val isFinal: Boolean,
        val tolerance: Double,
        val angleTarget: Boolean = false,
        val settleAlt: Double? = null,
        val focusLock: Boolean? = null,
        val encode: (Long) -> ByteArray,
    )

    /** `CAM_SHUTTER` 角度写上下文（用于 status=2 / 300ms 无响应回退 speed）。 */
    private class ShutterAngleCtx(
        val msgId: Long,
        val angle: Double,
        val equivDen: Int,
        val isFinal: Boolean,
        val isFallback: Boolean,
        val spec: WriteSpec,
    )

    private fun slotFor(propId: Int): ParamSlot = writeSlots.getOrPut(propId) {
        ParamSlot(propId, paramKeyFor(propId))
    }

    private fun paramKeyFor(propId: Int): String = when (propId) {
        PropId.CAM_SENSIBILITY -> "iso"
        PropId.CAM_WHITE_BALANCE -> "wb"
        PropId.CAM_TINT -> "tint"
        PropId.CAM_SHUTTER -> "shutter"
        PropId.CAM_EXPOSURE_COMP -> "ev"
        PropId.CAM_FOCUS -> "focus"
        PropId.CAM_STABILIZATION -> "stabilization"
        PropId.CAM_APERTURE -> "aperture"
        PropId.CAM_LIGHT -> "light"
        PropId.CAM_AUTO_EXPOSURE_PREFERENCE -> "ae_pref"
        PropId.CAM_ZOOM -> "zoom"
        PropId.ACTIVE_CAM -> "active_cam"
        PropId.CAM_FRAMERATE -> "framerate"
        PropId.LUT -> "lut"
        PropId.CAM_POINT_OF_INTEREST -> "poi"
        else -> "prop_$propId"
    }

    private fun enqueueFinal(
        propId: Int,
        paramKey: String,
        targetValue: Double?,
        rangeMin: Double?,
        rangeMax: Double?,
        isAuto: Boolean,
        isFinal: Boolean,
        tolerance: Double,
        angleTarget: Boolean = false,
        settleAlt: Double? = null,
        focusLock: Boolean? = null,
        encode: (Long) -> ByteArray,
    ) {
        val slot = slotFor(propId)
        val spec = WriteSpec(
            propId, paramKey, targetValue, rangeMin, rangeMax, isAuto, isAuto || isFinal,
            tolerance, angleTarget, settleAlt, focusLock, encode,
        )
        val now = scheduler.nowMs()
        slot.latestSpec = spec
        slot.settle = null
        if (spec.isFinal) {
            slot.trailingSeq++
            if (slot.inFlight != null) {
                slot.sendAfterAck = true
                return
            }
            slot.sendAfterAck = false
            slot.latestSpec = null
            sendSpec(slot, spec)
        } else {
            if (slot.inFlight != null) return // ACK 后驱动 latest-wins
            maybeSendTrailing(slot, now)
        }
    }

    private fun maybeSendTrailing(slot: ParamSlot, now: Long) {
        val spec = slot.latestSpec ?: return
        if (slot.inFlight != null) return
        val elapsed = now - slot.lastSentMs
        val interval = if (slot.propId == PropId.CAM_FOCUS) 34L else PARAM_WRITE_THROTTLE_MS
        if (elapsed >= interval) {
            slot.latestSpec = null
            sendSpec(slot, spec)
            return
        }
        val delay = interval - elapsed
        val seq = ++slot.trailingSeq
        scheduler.schedule(delay) {
            if (slot.trailingSeq != seq || slot.inFlight != null) return@schedule
            val latest = slot.latestSpec ?: return@schedule
            slot.latestSpec = null
            sendSpec(slot, latest)
        }
    }

    private fun sendSpec(slot: ParamSlot, spec: WriteSpec) {
        val now = scheduler.nowMs()
        if (!dcOpen) {
            val info = failureInfo(spec.propId, spec.paramKey, spec.targetValue, spec.rangeMin, spec.rangeMax, spec.isAuto, WriteErrorCode.DISCONNECTED, -1, "未连接相机")
            emitParameterWriteFailed(spec.propId, -1, "未连接相机", info)
            return
        }
        val msgId = ++nextMsgId
        invalidatePendingReadsForProp(spec.propId)
        val pw = PendingWrite(
            propId = spec.propId, msgId = msgId, paramKey = spec.paramKey,
            targetValue = spec.targetValue, rangeMin = spec.rangeMin, rangeMax = spec.rangeMax,
            sentAtMs = now, isFinal = spec.isFinal,
        )
        pendingWritePropByMsgId[msgId] = pw
        slot.inFlight = pw
        slot.inFlightSpec = spec
        slot.lastSentMs = now
        inFlightSpecs[msgId] = spec

        // 角度写：登记 300ms 无响应回退上下文
        val angleCtx: ShutterAngleCtx?
        if (spec.propId == PropId.CAM_SHUTTER && spec.angleTarget && !spec.isAuto) {
            val angle = spec.targetValue ?: 0.0
            val den = (spec.settleAlt ?: 0.0).toInt()
            angleCtx = ShutterAngleCtx(msgId, angle, den, spec.isFinal, isFallback = false, spec = spec)
            shutterAngleCtxByMsgId[msgId] = angleCtx
            armShutterAngleFallback(slot, angleCtx)
        } else {
            angleCtx = null
        }

        val sent = sendDc(spec.encode(msgId))
        if (!sent) {
            pendingWritePropByMsgId.remove(msgId)
            inFlightSpecs.remove(msgId)
            if (slot.inFlight?.msgId == msgId) {
                slot.inFlight = null
                slot.inFlightSpec = null
            }
            if (angleCtx != null) shutterAngleCtxByMsgId.remove(msgId)
            val info = failureInfo(spec.propId, spec.paramKey, spec.targetValue, spec.rangeMin, spec.rangeMax, spec.isAuto, WriteErrorCode.SEND_FAILED, -1, "写入发送失败")
            emitParameterWriteFailed(spec.propId, -1, "写入发送失败", info)
            return
        }
        armSlotTtl(slot, msgId)
    }

    // Only a correlated read sent after the write can substitute for a missing
    // acknowledgement. Streaming events and untagged responses are not proof.
    private fun verifyFocusRead(readId: Long, prop: PbProperty): Boolean {
        val slot = writeSlots[PropId.CAM_FOCUS] ?: return false
        if (slot.focusCheckId != readId) return false
        slot.focusCheckId = 0
        val sent = slot.inFlight ?: return true
        val spec = slot.inFlightSpec ?: return true
        val target = spec.targetValue ?: return true
        if (prop.hasFocusValue && !prop.focusIsAuto && prop.focusIsLocked == spec.focusLock &&
            kotlin.math.abs(prop.focusValue - target) <= spec.tolerance) {
            pendingWritePropByMsgId.remove(sent.msgId)
            inFlightSpecs.remove(sent.msgId)
            slot.inFlight = null
            slot.inFlightSpec = null
            slot.ttlSeq++
            val now = scheduler.nowMs()
            applyPropertyFromCamera(prop, now)
            onSlotAckSuccess(slot, sent, spec, null, now)
        }
        return true
    }

    private fun armSlotTtl(slot: ParamSlot, msgId: Long) {
        val seq = ++slot.ttlSeq
        slot.focusCheckId = 0
        if (slot.propId == PropId.CAM_FOCUS && slot.inFlightSpec?.isAuto == false) {
            scheduler.schedule(150L) {
                if (slot.ttlSeq == seq && slot.inFlight?.msgId == msgId && dcOpen) {
                    sendReadProperty(slot.propId)
                    slot.focusCheckId = nextMsgId
                }
            }
        }
        scheduler.schedule(PARAM_WRITE_TTL_MS) {
            if (slot.ttlSeq != seq) return@schedule
            val inf = slot.inFlight ?: return@schedule
            if (inf.msgId != msgId) return@schedule
            slot.inFlight = null
            val spec = slot.inFlightSpec
            slot.inFlightSpec = null
            pendingWritePropByMsgId.remove(msgId)
            inFlightSpecs.remove(msgId)
            shutterAngleCtxByMsgId.remove(msgId)
            if (slot.propId == PropId.CAM_FOCUS && slot.latestSpec != null && spec?.isAuto == false) {
                val newest = slot.latestSpec!!
                slot.latestSpec = null
                slot.sendAfterAck = false
                sendSpec(slot, newest)
                return@schedule
            }
            sendReadProperty(slot.propId)
            val target = spec?.targetValue ?: inf.targetValue
            val rMin = spec?.rangeMin ?: inf.rangeMin
            val rMax = spec?.rangeMax ?: inf.rangeMax
            val isAuto = spec?.isAuto ?: false
            val reason = "参数写入超时（2s 未收到相机响应）"
            val info = failureInfo(slot.propId, slot.paramKey, target, rMin, rMax, isAuto, WriteErrorCode.TIMEOUT, -1, reason)
            emitParameterWriteFailed(slot.propId, -1, reason, info)
            val latest = slot.latestSpec
            if (latest != null) {
                if (latest.isFinal) {
                    slot.latestSpec = null
                    slot.sendAfterAck = false
                    sendSpec(slot, latest)
                } else {
                    maybeSendTrailing(slot, scheduler.nowMs())
                }
            }
        }
    }

    private fun onSlotAckSuccess(
        slot: ParamSlot,
        acked: PendingWrite,
        ackedSpec: WriteSpec?,
        angleCtx: ShutterAngleCtx?,
        now: Long,
    ) {
        slot.sendAfterAck = false
        val pendingSpec = slot.latestSpec
        if (pendingSpec != null) {
            if (pendingSpec.isFinal) {
                slot.latestSpec = null
                sendSpec(slot, pendingSpec)
            } else {
                maybeSendTrailing(slot, now)
            }
            return
        }
        // 无更新 pending → 进入结算窗口（300ms 内不匹配回读被忽略；到期以相机为准）
        val spec = ackedSpec
        if (spec != null) {
            val target = spec.targetValue
            if (target != null) {
                slot.settle = SettleState(
                    target = target,
                    altTarget = spec.settleAlt,
                    angleTarget = spec.angleTarget,
                    tolerance = spec.tolerance,
                    untilMs = now + if (slot.propId == PropId.CAM_SHUTTER) SHUTTER_SETTLE_WINDOW_MS else PARAM_SETTLE_WINDOW_MS,
                )
            } else {
                slot.settle = null
            }
        } else {
            val t = acked.targetValue
            if (t != null) {
                slot.settle = SettleState(t, null, false, toleranceFor(slot.propId), now + PARAM_SETTLE_WINDOW_MS)
            }
        }
        // angleCtx 不再需要（已确认成功）
        if (angleCtx != null) shutterAngleCtxByMsgId.remove(acked.msgId)
    }

    private fun armShutterAngleFallback(slot: ParamSlot, ctx: ShutterAngleCtx) {
        val seq = ++shutterAngleSeq
        scheduler.schedule(SHUTTER_ANGLE_FALLBACK_TIMEOUT_MS) {
            if (shutterAngleCtxByMsgId[ctx.msgId] !== ctx) return@schedule
            if (slot.inFlight?.msgId != ctx.msgId) return@schedule
            // 300ms 无响应 → 自动回退等效 speed 写一次
            pendingWritePropByMsgId.remove(ctx.msgId)
            inFlightSpecs.remove(ctx.msgId)
            shutterAngleCtxByMsgId.remove(ctx.msgId)
            slot.inFlight = null
            slot.inFlightSpec = null
            slot.ttlSeq++
            triggerShutterAngleFallback(slot, ctx)
        }
    }

    private fun triggerShutterAngleFallback(slot: ParamSlot, ctx: ShutterAngleCtx) {
        val den = ctx.equivDen
        if (den <= 0) return
        logDiagEvent("[SHUTTER] angle write fallback den=$den")
        val fallbackSpec = WriteSpec(
            propId = PropId.CAM_SHUTTER,
            paramKey = "shutter",
            targetValue = ctx.angle,
            rangeMin = ctx.spec.rangeMin,
            rangeMax = ctx.spec.rangeMax,
            isAuto = false,
            isFinal = ctx.isFinal,
            tolerance = 0.5,
            angleTarget = true,
            settleAlt = den.toDouble(),
            encode = { id -> ProtobufCodec.encodeWriteShutterSpeed(id, isAuto = false, den = den) },
        )
        // 回退写立即发送（前一次角度写已释放槽位）
        val now = scheduler.nowMs()
        val msgId = ++nextMsgId
        invalidatePendingReadsForProp(PropId.CAM_SHUTTER)
        val pw = PendingWrite(
            propId = PropId.CAM_SHUTTER, msgId = msgId, paramKey = "shutter",
            targetValue = ctx.angle, rangeMin = fallbackSpec.rangeMin, rangeMax = fallbackSpec.rangeMax,
            sentAtMs = now, isFinal = ctx.isFinal,
        )
        pendingWritePropByMsgId[msgId] = pw
        slot.inFlight = pw
        slot.inFlightSpec = fallbackSpec
        slot.lastSentMs = now
        inFlightSpecs[msgId] = fallbackSpec
        shutterAngleCtxByMsgId[msgId] = ShutterAngleCtx(msgId, ctx.angle, den, ctx.isFinal, isFallback = true, spec = fallbackSpec)
        val sent = sendDc(fallbackSpec.encode(msgId))
        if (!sent) {
            pendingWritePropByMsgId.remove(msgId)
            inFlightSpecs.remove(msgId)
            shutterAngleCtxByMsgId.remove(msgId)
            slot.inFlight = null
            slot.inFlightSpec = null
            val info = failureInfo(PropId.CAM_SHUTTER, "shutter", ctx.angle, fallbackSpec.rangeMin, fallbackSpec.rangeMax, false, WriteErrorCode.SEND_FAILED, -1, "写入发送失败")
            emitParameterWriteFailed(PropId.CAM_SHUTTER, -1, "写入发送失败", info)
            return
        }
        armSlotTtl(slot, msgId)
    }

    /** 通用不可变失败回调（pre-validation / timeout / send failed）。 */
    private fun failSlot(
        slot: ParamSlot,
        paramKey: String,
        targetValue: Double?,
        rangeMin: Double?,
        rangeMax: Double?,
        isAuto: Boolean,
        code: WriteErrorCode,
        statusCode: Int,
        reason: String,
    ) {
        val info = failureInfo(slot.propId, paramKey, targetValue, rangeMin, rangeMax, isAuto, code, statusCode, reason)
        emitParameterWriteFailed(slot.propId, statusCode, reason, info)
    }

    private fun failureInfo(
        propId: Int,
        paramKey: String,
        targetValue: Double?,
        rangeMin: Double?,
        rangeMax: Double?,
        isAuto: Boolean,
        code: WriteErrorCode,
        statusCode: Int,
        reason: String,
    ): WriteFailureInfo = WriteFailureInfo(
        propertyId = propId,
        paramKey = paramKey,
        targetValue = targetValue,
        rangeMin = rangeMin,
        rangeMax = rangeMax,
        isAuto = isAuto,
        errorCode = code,
        statusCode = statusCode,
        reason = reason,
    )

    private fun emitParameterWriteFailed(propId: Int, statusCode: Int, reason: String, info: WriteFailureInfo) {
        scheduler.runOnMain {
            listener?.onWritePropertyFailed(propId, statusCode, reason)
            listener?.onParameterWriteFailed(info)
        }
    }

    private fun toleranceFor(propId: Int): Double = when (propId) {
        PropId.CAM_SENSIBILITY -> 1.0
        PropId.CAM_WHITE_BALANCE -> 1.0
        PropId.CAM_TINT -> 1.0
        PropId.CAM_SHUTTER -> 1.0
        PropId.CAM_EXPOSURE_COMP -> 0.05
        PropId.CAM_FOCUS -> 0.005
        PropId.CAM_STABILIZATION -> 0.0
        PropId.CAM_APERTURE -> 0.01
        PropId.CAM_LIGHT -> 0.0
        PropId.CAM_AUTO_EXPOSURE_PREFERENCE -> 0.0
        else -> 0.0
    }

    private fun markReadOnly(propId: Int, slot: ParamSlot?) {
        slot?.readOnly = true
        if (!readOnlyProps.contains(propId)) {
            readOnlyProps = readOnlyProps + propId
            notifyPropertyUpdate(propId)
        }
    }

    private fun mapFailureCode(propId: Int, statusCode: Int, hasRange: Boolean): WriteErrorCode = when (statusCode) {
        2 -> if (hasRange) WriteErrorCode.OUT_OF_RANGE else WriteErrorCode.INVALID_VALUE
        3 -> WriteErrorCode.READ_ONLY
        else -> WriteErrorCode.UNKNOWN
    }

    private fun hasRangeFor(propId: Int): Boolean {
        val st = cameraState
        return when (propId) {
            PropId.CAM_SENSIBILITY -> st.isIsoRangeAvailable
            PropId.CAM_WHITE_BALANCE -> st.isWbRangeAvailable
            PropId.CAM_TINT -> st.isTintRangeAvailable
            PropId.CAM_SHUTTER -> true
            PropId.CAM_EXPOSURE_COMP -> st.evMax >= st.evMin
            PropId.CAM_FOCUS -> st.focusRangeFromCamera
            PropId.CAM_APERTURE -> st.availableApertures.isNotEmpty()
            PropId.CAM_AUTO_EXPOSURE_PREFERENCE -> st.availableAutoExposurePreferences.isNotEmpty()
            else -> false
        }
    }

    private fun notifyWriteFailureForProperty(
        propId: Int,
        statusCode: Int,
        pending: PendingWrite? = null,
        angleCtx: ShutterAngleCtx? = null,
    ) {
        val reason = when (statusCode) {
            2 -> "参数值超出范围或当前镜头不支持，已恢复真实值"
            3 -> "当前模式下该参数为只读，无法修改"
            4 -> "参数修改存在告警，已回读相机状态"
            5 -> "该修改需要在相机端确认"
            else -> "相机拒绝修改参数，已恢复真实值"
        }
        val paramKey = pending?.paramKey ?: paramKeyFor(propId)
        val target = angleCtx?.angle ?: pending?.targetValue
        val rMin: Double?
        val rMax: Double?
        if (angleCtx != null) {
            val st = cameraState
            val range = st.feasibleShutterAngleRange()
            rMin = range?.start?.toDouble()
            rMax = range?.endInclusive?.toDouble()
        } else {
            rMin = pending?.rangeMin
            rMax = pending?.rangeMax
        }
        val code = mapFailureCode(propId, statusCode, hasRangeFor(propId))
        val info = failureInfo(propId, paramKey, target, rMin, rMax, false, code, statusCode, reason)
        emitParameterWriteFailed(propId, statusCode, reason, info)
    }

    private fun resetWriteState(clearReadOnly: Boolean) {
        pendingWritePropByMsgId.clear()
        pendingReadProps.clear()
        inFlightSpecs.clear()
        shutterAngleCtxByMsgId.clear()
        extendedPendingIds.clear()
        extendedReadSeq++
        for (slot in writeSlots.values) {
            slot.latestSpec = null
            slot.inFlight = null
            slot.inFlightSpec = null
            slot.trailingSeq++
            slot.ttlSeq++
            slot.sendAfterAck = false
            slot.settle = null
            slot.readOnly = false
        }
        if (clearReadOnly) {
            readOnlyProps = emptySet()
        }
    }

    // =========================================================================
    // Simple (non-coalesced) writes: POI / LUT / Framerate / recording unchanged
    // =========================================================================

    private fun sendSimpleWrite(propId: Int, encoder: (Long) -> ByteArray): Boolean {
        if (!dcOpen) return false
        val msgId = ++nextMsgId
        invalidatePendingReadsForProp(propId)
        val payload = encoder(msgId)
        val now = scheduler.nowMs()
        val pw = PendingWrite(propId, msgId, paramKeyFor(propId), null, null, null, now, isFinal = true)
        pendingWritePropByMsgId[msgId] = pw
        val ok = sendDc(payload)
        if (!ok) {
            pendingWritePropByMsgId.remove(msgId)
            notifyWriteFailureForProperty(propId, -1, pw, null)
        }
        return ok
    }

    private fun sendEncodedWriteForPropId(propId: Int, encoder: (Long) -> ByteArray) {
        scheduler.runOnState {
            sendSimpleWrite(propId) { id -> encoder(id) }
        }
    }

    private fun armRecordingInFlightGuard(isStart: Boolean) {
        recCommandInFlight = true
        recCommandIsStart = isStart
        val seq = ++recCommandSeq
        scheduler.schedule(5_000L) {
            if (recCommandInFlight && recCommandSeq == seq) {
                recCommandInFlight = false
                sendReadProperty(PropId.RECORDING_STATE)
            }
        }
    }

    override fun startRecording(dimScreen: Boolean) {
        scheduler.runOnState {
            if (!dcOpen || recCommandInFlight || cameraState.isRecording) return@runOnState
            armRecordingInFlightGuard(isStart = true)
            val payload = ProtobufCodec.encodeStartRecording(++nextMsgId, dimScreen)
            if (!sendDc(payload)) {
                recCommandInFlight = false
            }
        }
    }

    override fun stopRecording() {
        scheduler.runOnState {
            if (!dcOpen || recCommandInFlight) return@runOnState
            armRecordingInFlightGuard(isStart = false)
            val payload = ProtobufCodec.encodeStopRecording(++nextMsgId)
            if (!sendDc(payload)) {
                recCommandInFlight = false
            }
        }
    }

    override fun pauseRecording() {
        scheduler.runOnState {
            if (!dcOpen || recCommandInFlight) return@runOnState
            armRecordingInFlightGuard(isStart = false)
            val payload = ProtobufCodec.encodePauseRecording(++nextMsgId)
            if (!sendDc(payload)) {
                recCommandInFlight = false
            }
        }
    }

    override fun identifyCamera() {
        scheduler.runOnState {
            if (!dcOpen) return@runOnState
            sendDc(ProtobufCodec.encodeIdentify(++nextMsgId))
        }
    }

    override fun setIso(iso: Int, isAuto: Boolean, final: Boolean) {
        scheduler.runOnState {
            if (isAuto) {
                enqueueFinal(PropId.CAM_SENSIBILITY, "iso", null, null, null, isAuto = true, isFinal = true, tolerance = 1.0) { id ->
                    ProtobufCodec.encodeWriteIso(id, true, 0)
                }
                return@runOnState
            }
            val st = cameraState
            val slot = slotFor(PropId.CAM_SENSIBILITY)
            if (!st.isIsoRangeAvailable) {
                failSlot(slot, "iso", iso.toDouble(), null, null, false, WriteErrorCode.OUT_OF_RANGE, -1, "ISO 范围未就绪（属性 27 未收到）")
                return@runOnState
            }
            if (iso < st.isoMin || iso > st.isoMax) {
                failSlot(slot, "iso", iso.toDouble(), st.isoMin.toDouble(), st.isoMax.toDouble(), false, WriteErrorCode.OUT_OF_RANGE, -1, "ISO 超出范围")
                return@runOnState
            }
            enqueueFinal(
                PropId.CAM_SENSIBILITY, "iso", iso.toDouble(), st.isoMin.toDouble(), st.isoMax.toDouble(),
                isAuto = false, isFinal = final, tolerance = 1.0,
            ) { id -> ProtobufCodec.encodeWriteIso(id, false, iso) }
        }
    }

    override fun setShutterDisplayMode(mode: ShutterDisplayMode) {
        scheduler.runOnState {
            cameraState = cameraState.copy(shutterDisplayMode = mode)
            notifyPropertyUpdate(PropId.CAM_SHUTTER)
        }
    }

    override fun setShutterSpeedDenominator(den: Int, isAuto: Boolean, final: Boolean) {
        scheduler.runOnState {
            val st = cameraState
            val slot = slotFor(PropId.CAM_SHUTTER)
            if (isAuto) {
                enqueueFinal(PropId.CAM_SHUTTER, "shutter", null, null, null, isAuto = true, isFinal = true, tolerance = 1.0) { id ->
                    ProtobufCodec.encodeWriteShutterSpeed(id, true, 0)
                }
                return@runOnState
            }
            if (st.frameRate <= 0.0) {
                failSlot(slot, "shutter", den.toDouble(), null, null, false, WriteErrorCode.INVALID_VALUE, -1, "拍摄帧率未知（<=0），拒绝写入快门")
                return@runOnState
            }
            val range = st.shutterDenRange
            if (den <= 0) {
                failSlot(slot, "shutter", den.toDouble(), range.first.toDouble(), range.last.toDouble(), false, WriteErrorCode.INVALID_VALUE, -1, "快门速度分母无效")
                return@runOnState
            }
            if (den < range.first || den > range.last) {
                failSlot(slot, "shutter", den.toDouble(), range.first.toDouble(), range.last.toDouble(), false, WriteErrorCode.OUT_OF_RANGE, -1, "快门速度超出范围")
                return@runOnState
            }
            enqueueFinal(
                PropId.CAM_SHUTTER, "shutter", den.toDouble(), range.first.toDouble(), range.last.toDouble(),
                isAuto = false, isFinal = final, tolerance = 1.0,
            ) { id -> ProtobufCodec.encodeWriteShutterSpeed(id, false, den) }
        }
    }

    override fun setShutterAngle(angleDegrees: Float, isAuto: Boolean, final: Boolean) {
        scheduler.runOnState {
            val st = cameraState
            val slot = slotFor(PropId.CAM_SHUTTER)
            if (isAuto) {
                // Auto 只写 metering=AUTO
                enqueueFinal(PropId.CAM_SHUTTER, "shutter", null, null, null, isAuto = true, isFinal = true, tolerance = 1.0) { id ->
                    ProtobufCodec.encodeWriteShutterSpeed(id, true, 0)
                }
                return@runOnState
            }
            if (st.frameRate <= 0.0) {
                failSlot(slot, "shutter", angleDegrees.toDouble(), null, null, false, WriteErrorCode.INVALID_VALUE, -1, "拍摄帧率未知（<=0），拒绝写入快门角度")
                return@runOnState
            }
            val feasible = st.feasibleShutterAngleRange()
            val denRange = st.shutterDenRange
            val angleD = angleDegrees.toDouble()
            val rawDen = 360.0 * st.frameRate / angleD.coerceAtLeast(0.001)
            if (angleD < ShutterMath.MIN_ANGLE_DEGREES || angleD > ShutterMath.MAX_ANGLE_DEGREES ||
                rawDen < denRange.first - 0.5 || rawDen > denRange.last + 0.5
            ) {
                failSlot(
                    slot, "shutter", angleDegrees.toDouble(),
                    feasible?.start?.toDouble(), feasible?.endInclusive?.toDouble(),
                    false, WriteErrorCode.OUT_OF_RANGE, -1, "快门角度超出范围",
                )
                return@runOnState
            }
            val equivDen = st.shutterSpeedDenominatorForAngle(angleDegrees)
            // 角度模式优先写 CAM_SHUTTER field3 float shutter_angle；status=2 或 300ms 无响应回退 field2 speed 一次
            enqueueFinal(
                PropId.CAM_SHUTTER, "shutter", angleDegrees.toDouble(),
                feasible?.start?.toDouble(), feasible?.endInclusive?.toDouble(),
                isAuto = false, isFinal = final, tolerance = 0.5,
                angleTarget = true, settleAlt = equivDen.toDouble(),
            ) { id -> ProtobufCodec.encodeWriteShutterAngle(id, false, angleDegrees) }
        }
    }

    override fun setWhiteBalanceKelvin(kelvin: Int, isAuto: Boolean, final: Boolean) {
        scheduler.runOnState {
            if (isAuto) {
                enqueueFinal(PropId.CAM_WHITE_BALANCE, "wb", null, null, null, isAuto = true, isFinal = true, tolerance = 1.0) { id ->
                    ProtobufCodec.encodeWriteWhiteBalance(id, true, 0)
                }
                return@runOnState
            }
            val st = cameraState
            val slot = slotFor(PropId.CAM_WHITE_BALANCE)
            if (!st.isWbRangeAvailable) {
                failSlot(slot, "wb", kelvin.toDouble(), null, null, false, WriteErrorCode.OUT_OF_RANGE, -1, "白平衡范围未就绪（属性 25 未收到）")
                return@runOnState
            }
            if (kelvin < st.wbMin || kelvin > st.wbMax) {
                failSlot(slot, "wb", kelvin.toDouble(), st.wbMin.toDouble(), st.wbMax.toDouble(), false, WriteErrorCode.OUT_OF_RANGE, -1, "白平衡色温超出范围")
                return@runOnState
            }
            enqueueFinal(
                PropId.CAM_WHITE_BALANCE, "wb", kelvin.toDouble(), st.wbMin.toDouble(), st.wbMax.toDouble(),
                isAuto = false, isFinal = final, tolerance = 1.0,
            ) { id -> ProtobufCodec.encodeWriteWhiteBalance(id, false, kelvin) }
        }
    }

    override fun setTint(tint: Int, isAuto: Boolean, final: Boolean) {
        scheduler.runOnState {
            if (isAuto) {
                enqueueFinal(PropId.CAM_TINT, "tint", null, null, null, isAuto = true, isFinal = true, tolerance = 1.0) { id ->
                    ProtobufCodec.encodeWriteTint(id, true, 0)
                }
                return@runOnState
            }
            val st = cameraState
            val slot = slotFor(PropId.CAM_TINT)
            if (!st.isTintRangeAvailable) {
                failSlot(slot, "tint", tint.toDouble(), null, null, false, WriteErrorCode.OUT_OF_RANGE, -1, "色调范围未就绪（属性 26 未收到）")
                return@runOnState
            }
            if (tint < st.tintMin || tint > st.tintMax) {
                failSlot(slot, "tint", tint.toDouble(), st.tintMin.toDouble(), st.tintMax.toDouble(), false, WriteErrorCode.OUT_OF_RANGE, -1, "色调超出范围")
                return@runOnState
            }
            enqueueFinal(
                PropId.CAM_TINT, "tint", tint.toDouble(), st.tintMin.toDouble(), st.tintMax.toDouble(),
                isAuto = false, isFinal = final, tolerance = 1.0,
            ) { id -> ProtobufCodec.encodeWriteTint(id, false, tint) }
        }
    }

    override fun setExposureCompensation(stops: Float, final: Boolean) {
        scheduler.runOnState {
            enqueueFinal(PropId.CAM_EXPOSURE_COMP, "ev", stops.toDouble(), null, null, isAuto = false, isFinal = final, tolerance = 0.05) { id ->
                ProtobufCodec.encodeWriteExposureComp(id, stops)
            }
        }
    }

    override fun setFocusValue(value: Float, isAuto: Boolean, final: Boolean) {
        scheduler.runOnState {
            val st = cameraState
            val locked = st.focusLocked
            if (!isAuto) {
                val slot = slotFor(PropId.CAM_FOCUS)
                if (st.focusRangeFromCamera && (value < st.focusMin || value > st.focusMax)) {
                    failSlot(slot, "focus", value.toDouble(), st.focusMin.toDouble(), st.focusMax.toDouble(), false, WriteErrorCode.OUT_OF_RANGE, -1, "对焦值超出范围")
                    return@runOnState
                }
            }
            val rMin = if (st.focusRangeFromCamera) st.focusMin.toDouble() else null
            val rMax = if (st.focusRangeFromCamera) st.focusMax.toDouble() else null
            enqueueFinal(
                PropId.CAM_FOCUS, "focus", if (isAuto) null else value.toDouble(), rMin, rMax,
                isAuto = isAuto, isFinal = final, tolerance = 0.005, focusLock = locked,
            ) { id -> ProtobufCodec.encodeWriteFocus(id, isAuto, value, locked) }
        }
    }

    override fun setFocusLocked(locked: Boolean) {
        scheduler.runOnState {
            val isAuto = cameraState.focusAuto
            val focusVal = cameraState.focusValue
            enqueueFinal(
                PropId.CAM_FOCUS, "focus", if (isAuto) null else focusVal.toDouble(), null, null,
                isAuto = isAuto, isFinal = true, tolerance = 0.005, focusLock = locked,
            ) { id -> ProtobufCodec.encodeWriteFocus(id, isAuto, focusVal, locked) }
        }
    }

    override fun setAperture(aperture: Float) {
        scheduler.runOnState {
            val st = cameraState
            val slot = slotFor(PropId.CAM_APERTURE)
            val avail = st.availableApertures
            val rMin = avail.minOrNull()?.toDouble()
            val rMax = avail.maxOrNull()?.toDouble()
            if (avail.isNotEmpty() && avail.none { abs(it - aperture) <= 0.01f }) {
                failSlot(slot, "aperture", aperture.toDouble(), rMin, rMax, false, WriteErrorCode.OUT_OF_RANGE, -1, "光圈值不在相机可用列表")
                return@runOnState
            }
            enqueueFinal(PropId.CAM_APERTURE, "aperture", aperture.toDouble(), rMin, rMax, isAuto = false, isFinal = true, tolerance = 0.01) { id ->
                ProtobufCodec.encodeWriteAperture(id, aperture)
            }
        }
    }

    override fun setAutoExposurePreference(pref: Int) {
        scheduler.runOnState {
            val st = cameraState
            val slot = slotFor(PropId.CAM_AUTO_EXPOSURE_PREFERENCE)
            val avail = st.availableAutoExposurePreferences
            val rMin = avail.minOrNull()?.toDouble()
            val rMax = avail.maxOrNull()?.toDouble()
            if (avail.isNotEmpty() && !avail.contains(pref)) {
                failSlot(slot, "ae_pref", pref.toDouble(), rMin, rMax, false, WriteErrorCode.OUT_OF_RANGE, -1, "AE 偏好不在相机可用列表")
                return@runOnState
            }
            enqueueFinal(PropId.CAM_AUTO_EXPOSURE_PREFERENCE, "ae_pref", pref.toDouble(), rMin, rMax, isAuto = false, isFinal = true, tolerance = 0.0) { id ->
                ProtobufCodec.encodeWriteAutoExposurePreference(id, pref)
            }
        }
    }

    /** 视口点按对焦：POI SINGLE_SHOT_AF（契约冻结语义；iPad v0.4.4 源码的 tapFocus 实际发送 AE_AF，见接口-协议.md 差异登记）。 */
    override fun tapFocus(x: Float, y: Float) {
        sendEncodedWriteForPropId(PropId.CAM_POINT_OF_INTEREST) {
            ProtobufCodec.encodeWritePoi(it, PoiType.SINGLE_SHOT_AF, x, y)
        }
    }

    /** 视口长按 0.45s 单次点测：POI SINGLE_SHOT_AE_AF。 */
    override fun singleShotAeAf(x: Float, y: Float) {
        sendEncodedWriteForPropId(PropId.CAM_POINT_OF_INTEREST) {
            ProtobufCodec.encodeWritePoi(it, PoiType.SINGLE_SHOT_AE_AF, x, y)
        }
    }

    override fun lockExposureAndFocus(x: Float, y: Float) {
        scheduler.runOnState {
            cameraState = cameraState.copy(aeAfLocked = true)
        }
        sendEncodedWriteForPropId(PropId.CAM_POINT_OF_INTEREST) {
            ProtobufCodec.encodeWritePoi(it, PoiType.LOCK_AE_AF, x, y)
        }
    }

    override fun unlockFocusAndExposure() {
        scheduler.runOnState {
            cameraState = cameraState.copy(aeAfLocked = false)
        }
        setFocusValue(0.0f, isAuto = true)
    }

    private fun readPostLensSwitchCapabilitiesInternal() {
        for (pid in LENS_SWITCH_REFRESH_PROPS) {
            sendReadProperty(pid)
        }
    }

    // =========================================================================
    // ZoomController transport (ZoomHost)
    // =========================================================================

    override fun currentCameraState(): CameraState = cameraState

    override fun isDataChannelOpen(): Boolean = dcOpen

    override fun zoomSendSelectCamera(cameraId: String, isAuto: Boolean) {
        if (!dcOpen || cameraId.isEmpty()) return
        val msgId = ++nextMsgId
        invalidatePendingReadsForProp(PropId.ACTIVE_CAM)
        // 清理丢失响应的旧 ACTIVE_CAM 在途项，避免 cmid=0 顺序应答时错配到旧消息。
        pendingWritePropByMsgId.entries.removeAll { it.value.propId == PropId.ACTIVE_CAM }
        val payload = ProtobufCodec.encodeWriteActiveCam(msgId, cameraId, isAuto)
        pendingWritePropByMsgId[msgId] = PendingWrite(
            PropId.ACTIVE_CAM, msgId, "active_cam", null, null, null, scheduler.nowMs(), isFinal = true,
        )
        val sent = sendDc(payload)
        logDiagEvent("[ZOOM] ACTIVE_CAM write cam=$cameraId msg=$msgId sent=$sent")
    }

    override fun zoomSendZoomFactor(globalZoom: Float, msgId: Long): Boolean {
        if (!dcOpen) return false
        invalidatePendingReadsForProp(PropId.CAM_ZOOM)
        // 单飞行：清理丢失响应的旧 CAM_ZOOM 在途项，避免 cmid=0 顺序应答时错配。
        pendingWritePropByMsgId.entries.removeAll { it.value.propId == PropId.CAM_ZOOM }
        // 全局倍率 → 相机 CAM_ZOOM 原生尺度（Xiaomi 镜头本地倍率 [1..10]；iPhone 全局 [0.5..15]）。
        val lens = cameraState.activeLens
        val cameraZoom = if (lens != null) {
            lens.globalToCameraZoom(globalZoom).coerceIn(lens.cameraZoomMin, lens.cameraZoomMax)
        } else {
            globalZoom
        }
        val payload = ProtobufCodec.encodeWriteZoom(msgId, cameraZoom)
        pendingWritePropByMsgId[msgId] = PendingWrite(
            PropId.CAM_ZOOM, msgId, "zoom", globalZoom.toDouble(), null, null, scheduler.nowMs(), isFinal = true,
        )
        val sent = sendDc(payload)
        logDiagEvent(
            String.format(
                java.util.Locale.US,
                "[ZOOM] CAM_ZOOM write global=%.3f camera=%.3f msg=%d lens=%s sent=%b",
                globalZoom, cameraZoom, msgId, lens?.cameraId ?: cameraState.activeCameraId ?: "--", sent,
            ),
        )
        return sent
    }

    override fun zoomReadLightweightState(includeFullCapabilities: Boolean) {
        if (!dcOpen) return
        sendReadProperty(PropId.ACTIVE_CAM)
        sendReadProperty(PropId.CAM_ZOOM)
        sendReadProperty(PropId.CAM_APERTURE)
        if (includeFullCapabilities) {
            readPostLensSwitchCapabilitiesInternal()
        }
    }

    override fun zoomOptimisticActiveCameraId(cameraId: String) {
        cameraState = cameraState.copy(activeCameraId = cameraId)
        notifyPropertyUpdate(PropId.ACTIVE_CAM)
    }

    override fun zoomOptimisticZoomFactor(zoomFactor: Float) {
        cameraState = cameraState.copy(zoomFactor = zoomFactor)
        notifyPropertyUpdate(PropId.CAM_ZOOM)
    }

    override fun zoomStateDidChange() {
        val snapshot = zoomController.snapshot()
        zoomStateField = snapshot
        scheduler.runOnMain { listener?.onZoomStateChanged(snapshot) }
    }

    override fun zoomLog(message: String) {
        logDiagEvent(message)
    }

    // =========================================================================
    // Unified zoom & lens forwarding API
    // =========================================================================

    override fun beginZoomInteraction() {
        scheduler.runOnState { zoomController.beginZoomInteraction() }
    }

    override fun updateTargetGlobalZoom(globalZoom: Float) {
        scheduler.runOnState { zoomController.updateTargetGlobalZoom(globalZoom) }
    }

    override fun endZoomInteraction(finalGlobalZoom: Float) {
        scheduler.runOnState { zoomController.endZoomInteraction(finalGlobalZoom) }
    }

    override fun jumpToGlobalZoom(globalZoom: Float) {
        scheduler.runOnState { zoomController.jumpToGlobalZoom(globalZoom) }
    }

    override fun selectPhysicalLens(cameraId: String, lockLens: Boolean) {
        scheduler.runOnState { zoomController.selectPhysicalLens(cameraId, lockLens) }
    }

    override fun enableAutoLensSwitching() {
        scheduler.runOnState { zoomController.enableAutoLensSwitching() }
    }

    override fun switchToFrontCamera(front: Boolean) {
        scheduler.runOnState { zoomController.switchToFrontCamera(front) }
    }

    override fun toggleFrontRearCamera() {
        scheduler.runOnState { zoomController.toggleFrontRearCamera() }
    }

    override fun selectCameraId(cameraId: String) {
        scheduler.runOnState { zoomController.selectPhysicalLens(cameraId, lockLens = false) }
    }

    // =========================================================================
    // Frame rate / stabilization / light / LUT
    // =========================================================================

    override fun setFrameRate(num: Int, den: Int) {
        if (cameraState.isRecording) {
            scheduler.runOnMain {
                listener?.onWritePropertyFailed(PropId.CAM_FRAMERATE, 3, "录制过程中无法修改拍摄帧率")
            }
            return
        }
        sendEncodedWriteForPropId(PropId.CAM_FRAMERATE) {
            ProtobufCodec.encodeWriteFramerate(it, num, den)
        }
    }

    override fun setStabilizationLevel(level: Int) {
        scheduler.runOnState {
            val st = cameraState
            val avail = st.availableStabilizationLevels
            val slot = slotFor(PropId.CAM_STABILIZATION)
            if (avail.isNotEmpty() && !avail.contains(level)) {
                failSlot(slot, "stabilization", level.toDouble(), avail.minOrNull()?.toDouble(), avail.maxOrNull()?.toDouble(), false, WriteErrorCode.OUT_OF_RANGE, -1, "防抖等级不在相机可用列表")
                return@runOnState
            }
            enqueueFinal(
                PropId.CAM_STABILIZATION, "stabilization", level.toDouble(),
                avail.minOrNull()?.toDouble(), avail.maxOrNull()?.toDouble(),
                isAuto = false, isFinal = true, tolerance = 0.0,
            ) { id -> ProtobufCodec.encodeWriteStabilization(id, level) }
        }
    }

    override fun setTorchEnabled(enabled: Boolean, level: Int) {
        scheduler.runOnState {
            val slot = slotFor(PropId.CAM_LIGHT)
            if (level < 0 || level > 100) {
                failSlot(slot, "light", level.toDouble(), 0.0, 100.0, false, WriteErrorCode.OUT_OF_RANGE, -1, "补光灯亮度超出 0..100")
                return@runOnState
            }
            enqueueFinal(
                PropId.CAM_LIGHT, "light", level.toDouble(), 0.0, 100.0,
                isAuto = false, isFinal = true, tolerance = 0.0,
            ) { id -> ProtobufCodec.encodeWriteLight(id, enabled, level) }
        }
    }

    override fun setLutName(name: String?, display: Boolean, record: Boolean) {
        val nameCopy = name ?: ""
        sendEncodedWriteForPropId(PropId.LUT) {
            ProtobufCodec.encodeWriteLut(it, nameCopy, display, record)
        }
    }

    // =========================================================================
    // Diagnostics / release
    // =========================================================================

    override fun consumeDiagSnapshot(): ProtocolDiagSnapshot {
        synchronized(diagLock) {
            val snap = ProtocolDiagSnapshot(
                totalMessages = diagTotalMessages,
                readPropResp = diagReadPropResp,
                propChanged = diagPropChanged,
                sdpRequests = diagSdpRequests,
                framesDroppedEvents = diagFramesDroppedEvents,
                lastFramesDropped = diagLastFramesDropped,
                recordingStateMsgs = diagRecordingStateMsgs,
                recordingFormatMsgs = diagRecordingFormatMsgs,
                otherPropMsgs = diagOtherPropMsgs,
                unmatchedWriteResponses = diagUnmatchedWriteResponses,
                propertyHistogram = diagPropertyHistogram.copyOf(),
            )
            diagTotalMessages = 0L
            diagReadPropResp = 0L
            diagPropChanged = 0L
            diagSdpRequests = 0L
            diagFramesDroppedEvents = 0L
            diagLastFramesDropped = 0L
            diagRecordingStateMsgs = 0L
            diagRecordingFormatMsgs = 0L
            diagOtherPropMsgs = 0L
            diagUnmatchedWriteResponses = 0L
            diagPropertyHistogram.fill(0L)
            return snap
        }
    }

    override fun release() {
        scheduler.runOnState {
            wantConnected = false
            pendingConnect = null
            gracefulTeardownEpoch = 0L
            sessionGen++
            reconnectToken++
            teardownEpoch++
            transportGeneration++
            stopHeartbeatTimer()
            zoomController.resetForDisconnect()
            val wsLocal = ws
            ws = null
            dcOpen = false
            helloCompleted = false
            wsAuthorized = false
            transportReady = false
            transportInUse = false
            recCommandInFlight = false
            isSwitchingPreviewProfile = false
            previewSwitchSeq++
            awaitingStopPreviewResponse = false
            previewSwitchIsRollback = false
            resetWriteState(clearReadOnly = true)
            try {
                wsLocal?.close()
            } catch (_: Throwable) {
            }
            try {
                transportField?.closePeerConnection()
            } catch (_: Throwable) {
            }
            updateSessionState(SessionState.IDLE, null)
            scheduler.shutdown()
        }
    }

    // =========================================================================
    // Delegate notifications（全部投递主线程）
    // =========================================================================

    private fun diagEmitEvent(line: String) {
        diagEventHandler?.invoke(line)
        scheduler.runOnMain { listener?.onProtocolDiagEvent(line) }
    }

    private fun logDiagEvent(line: String) {
        diagEventHandler?.invoke(line)
        scheduler.runOnMain { listener?.onProtocolDiagEvent(line) }
    }

    private fun emitConnectionStep(step: ConnectionStep) {
        scheduler.runOnMain { listener?.onConnectionStep(step) }
    }

    private fun updateSessionState(state: SessionState, detail: String?) {
        sessionState = state
        scheduler.runOnMain { listener?.onSessionStateChanged(state, detail) }
    }

    private fun notifyPropertyUpdate(propId: Int) {
        val snapshot = cameraState
        scheduler.runOnMain { listener?.onCameraStateChanged(snapshot, propId) }
    }

    private fun notifyErrorCode(code: Int, message: String) {
        scheduler.runOnMain { listener?.onError(code, message) }
    }

    private fun notifyRecordingFailure(isStart: Boolean, statusCode: Int) {
        var reason = if (isStart) "开始录制失败" else "停止录制失败"
        if (isStart && statusCode == 3) {
            reason = "相机存储空间已满，无法开始录制"
        }
        scheduler.runOnMain { listener?.onRecordingCommandFailed(isStart, statusCode, reason) }
    }

    private fun notifyBeginSwitchingPreviewProfile(targetProfile: PreviewProfile) {
        scheduler.runOnMain { listener?.onPreviewSwitchBegan(targetProfile) }
    }

    private fun notifyCompleteSwitchingPreviewProfile(
        effectiveProfile: PreviewProfile,
        success: Boolean,
        reason: String?,
    ) {
        scheduler.runOnMain { listener?.onPreviewSwitchCompleted(effectiveProfile, success, reason) }
    }

    companion object {
        /** 错误码（与 iPad `CMRemoteController` + `CMWebSocketClient` 对齐）。 */
        const val ERR_WRONG_PIN = -100
        const val ERR_BUSY = -101
        const val ERR_INVALID_NONCE = -102
        const val ERR_WEBRTC_INIT = -103

        /** 错误/失败原因文案（中文；与 iPad 语义一致）。 */
        const val MSG_BUSY = "已被其他设备控制"
        const val MSG_INVALID_NONCE = "服务器 nonce 无效"
        const val MSG_WEBRTC_INIT = "WebRTC 初始化失败"
        const val MSG_PIN_AUTH_FAILED = "PIN 认证失败"
        const val MSG_WRONG_PIN = "PIN 认证失败：PIN 错误"

        const val INITIAL_BACKOFF_MS = 2_000L
        const val MAX_BACKOFF_MS = 15_000L
        const val HEARTBEAT_INTERVAL_MS = 2_000L
        const val HEARTBEAT_WATCHDOG_MS = 12_000L

        /** 28 个核心属性读取列表（严格对照 `CMRemoteController.m:15-44` 顺序）。 */
        val CORE_PROPERTY_IDS: IntArray = intArrayOf(
            PropId.BATTERY,
            PropId.ACTIVE_STORAGE,
            PropId.ACTIVE_CAM,
            PropId.AVAILABLE_CAMS,
            PropId.CAM_FRAMERATE,
            PropId.CAM_FRAME_RATE_RANGE,
            PropId.CAM_SHUTTER,
            PropId.CAM_SHUTTER_RANGE,
            PropId.CAM_SENSIBILITY,
            PropId.CAM_SENSIBILITY_RANGE,
            PropId.CAM_EXPOSURE_COMP,
            PropId.CAM_EXPOSURE_COMP_RANGE,
            PropId.CAM_WHITE_BALANCE,
            PropId.CAM_WHITE_BALANCE_RANGE,
            PropId.CAM_TINT,
            PropId.CAM_TINT_RANGE,
            PropId.CAM_FOCUS,
            PropId.CAM_FOCUS_RANGE,
            PropId.CAM_ZOOM,
            PropId.CAM_APERTURE,
            PropId.CAM_ORIENTATION,
            PropId.CAM_STABILIZATION,
            PropId.RECORDING_STATE,
            PropId.RECORDING_FORMAT,
            PropId.AUDIO_SOURCE,
            PropId.CAM_LIGHT,
            PropId.AVAILABLE_LUTS,
            PropId.LUT,
        )

        /**
         * P2-4 扩展属性读取清单（契约 §6）：在 28 个核心属性之后一次性读取；
         * 2s 无响应（43/44 等）标记 unsupported 不阻塞核心连接。
         */
        val EXTENDED_PROPERTY_IDS: IntArray = intArrayOf(
            PropId.SLATE,
            PropId.CAM_FOCUS_MARKERS,
            PropId.STATE,
            PropId.CLOUD_STATE,
            PropId.CAM_APERTURE_VALUES,
            PropId.CAM_STABILIZATION_VALUES,
            PropId.AVAILABLE_SETTINGS_PRESETS,
            PropId.SETTINGS_PRESET,
            PropId.CAM_ZOOM_TRANSITION,
            PropId.AVAILABLE_AUTO_EXPOSURE_PREFERENCES,
            PropId.CAM_AUTO_EXPOSURE_PREFERENCE,
            // 注意：43/44 不发送读取（相机端 proto 枚举未定义会崩溃），仅通过 2s 超时标 unsupported。
        )

        /** 切镜后刷新的 12 项能力属性（`CMRemoteController.m:1057-1070`）。 */
        val LENS_SWITCH_REFRESH_PROPS: IntArray = intArrayOf(
            PropId.ACTIVE_CAM,
            PropId.CAM_ZOOM,
            PropId.CAM_APERTURE,
            PropId.CAM_FOCUS,
            PropId.CAM_FOCUS_RANGE,
            PropId.CAM_SENSIBILITY,
            PropId.CAM_SENSIBILITY_RANGE,
            PropId.CAM_SHUTTER,
            PropId.CAM_SHUTTER_RANGE,
            PropId.CAM_EXPOSURE_COMP,
            PropId.CAM_EXPOSURE_COMP_RANGE,
            PropId.CAM_FRAME_RATE_RANGE,
        )
    }
}
