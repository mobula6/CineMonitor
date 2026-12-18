package com.dsh.cinemonitor.protocol

import java.util.Locale
import kotlin.math.min

/**
 * Blackmagic Camera Remote Protocol v5.0 会话控制器（1:1 移植 iPad `CMRemoteController.m`）。
 *
 * 负责：明文 WebSocket 信令（hello/conn 认证）、WebRTC 交接（SDP Answer / ICE 双向路由）、
 * DataChannel Protobuf 控制面、2s 心跳与 12s 看门狗、写属性回读与失败回滚、预览档位热切换
 * （StopPreviewResponse 或 450ms 兜底 → 120ms → StartPreview → 4.5s 恢复看门狗/自动回滚）、
 * 录制 5s 在途保护、优雅断连（DisconnectEvent→150ms→关 DC→100ms→关 PC；DC 未开时 bye_message→0.3s）、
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

    @Volatile
    override var previewProfile: PreviewProfile = PreviewProfile.AUTO_CAP30

    @Volatile
    override var diagEventHandler: ((String) -> Unit)? = null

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

    private val pendingWritePropIds = ArrayList<Int>()
    private val pendingWritePropByMsgId = LinkedHashMap<Long, Int>()

    private var heartbeatToken = 0L
    private var lastRxMonotonicMs = 0L
    private var connectedAtMonotonicMs = 0L
    private var reconnectBackoffMs = INITIAL_BACKOFF_MS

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
            targetHost = request.host
            targetPort = if (request.port > 0) request.port else ProtocolEngine.DEFAULT_PORT
            targetPin = request.pin
            wantConnected = true
            reconnectBackoffMs = INITIAL_BACKOFF_MS
            sessionGen++
            startAttemptForGeneration(sessionGen)
        }
    }

    private fun startAttemptForGeneration(gen: Long) {
        if (gen != sessionGen || !wantConnected) return
        stopHeartbeatTimer()
        ws?.close()
        ws = null
        wsAuthorized = false
        dcOpen = false
        helloCompleted = false
        recCommandInFlight = false
        pendingWritePropIds.clear()
        pendingWritePropByMsgId.clear()

        updateSessionState(SessionState.CONNECTING, "${targetHost ?: ""}:$targetPort")

        val socket = socketFactory(wsListener)
        ws = socket
        transportField?.let { it.transportListener = this }
        socket.connect(targetHost ?: "", targetPort, "/", 10.0)
    }

    override fun disconnect(clean: Boolean) {
        scheduler.runOnState {
            wantConnected = false
            sessionGen++
            teardownSessionClean(clean = clean, shouldReconnect = false)
        }
    }

    private fun teardownSessionClean(
        clean: Boolean,
        shouldReconnect: Boolean,
        finalStateOverride: SessionState? = null,
        finalDetailOverride: String? = null,
    ) {
        stopHeartbeatTimer()
        val wasOpenDc = dcOpen
        val wasAuthWs = wsAuthorized && (ws?.isOpen == true)
        val wsLocal = ws
        val transportLocal = transportField

        dcOpen = false
        helloCompleted = false
        wsAuthorized = false
        recCommandInFlight = false
        isSwitchingPreviewProfile = false
        previewSwitchSeq++
        ws = null
        zoomController.resetForDisconnect()

        // 上一会话健康 >30s 时重置退避
        if (connectedAtMonotonicMs > 0L && (scheduler.nowMs() - connectedAtMonotonicMs) > 30_000L) {
            reconnectBackoffMs = INITIAL_BACKOFF_MS
        }
        connectedAtMonotonicMs = 0L

        if (!wasOpenDc && wasAuthWs) {
            // DC 建立前中止：发 bye_message 让相机端重置监听状态
            sendWsJson(RemoteAuth.byeMessageJson(), wsLocal)
            scheduler.schedule(300L) {
                wsLocal?.close()
                transportLocal?.closePeerConnection()
            }
        } else if (wasOpenDc && transportLocal != null) {
            // DC 建立后的礼貌退场：DisconnectEvent → 150ms → 关 DC → 100ms → 关 PC
            val teardownGen = sessionGen
            if (clean) {
                val payload = ProtobufCodec.encodeDisconnectEvent(++nextMsgId)
                transportLocal.sendDataChannelData(payload)
            }
            wsLocal?.close()
            scheduler.schedule(150L) {
                if (sessionGen != teardownGen) return@schedule
                transportLocal.closeDataChannel()
                scheduler.schedule(100L) {
                    if (sessionGen != teardownGen) return@schedule
                    transportLocal.closePeerConnection()
                }
            }
        } else {
            wsLocal?.close()
            transportLocal?.closePeerConnection()
        }

        if (shouldReconnect && wantConnected && autoReconnect) {
            val delay = reconnectBackoffMs
            reconnectBackoffMs = min(reconnectBackoffMs * 2L, MAX_BACKOFF_MS)
            val gen = sessionGen
            updateSessionState(
                SessionState.RECONNECTING,
                String.format(Locale.US, "Reconnecting in %.0fs", delay / 1000.0),
            )
            scheduler.schedule(delay) {
                startAttemptForGeneration(gen)
            }
        } else if (finalStateOverride != null) {
            updateSessionState(finalStateOverride, finalDetailOverride)
        } else {
            updateSessionState(SessionState.DISCONNECTED, null)
        }
    }

    // =========================================================================
    // WebSocket signaling
    // =========================================================================

    private fun handleWsOpen(socket: SignalSocket) {
        updateSessionState(SessionState.AUTHENTICATING, "Handshake")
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
                    slateName = remoteInfo["slate_name"] as? String,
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
                sendWsJson(RemoteAuth.connRequestJson(pwHash), socket)
            }

            "conn_response" -> {
                when (payload["status"] as? String) {
                    "authorized" -> {
                        wsAuthorized = true
                        updateSessionState(SessionState.NEGOTIATING, cameraState.deviceName)
                        val t = transportField
                        if (t != null) {
                            t.transportListener = this
                            if (!t.preparePeerConnection()) {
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
        scheduler.runOnState {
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
        scheduler.runOnState {
            val s = ws
            if (s != null && s.isOpen && candidateSdp.isNotEmpty()) {
                sendWsJson(RemoteAuth.iceCandidateJson(candidateSdp), s)
            }
        }
    }

    override fun onDataChannelOpen() {
        scheduler.runOnState {
            dcOpen = true
            lastRxMonotonicMs = scheduler.nowMs()
            val payload = ProtobufCodec.encodeHelloRequest(++nextMsgId, controllerName)
            sendDc(payload)
        }
    }

    override fun onDataChannelData(data: ByteArray) {
        if (data.isEmpty()) return
        val copied = data.copyOf()
        scheduler.runOnState {
            lastRxMonotonicMs = scheduler.nowMs()
            for (message in ProtobufCodec.decodeSubordinateMessages(copied)) {
                handleSubordinateMessage(message)
            }
        }
    }

    override fun onDataChannelClosed() {
        scheduler.runOnState {
            if (dcOpen) {
                teardownSessionClean(clean = false, shouldReconnect = wantConnected)
            }
        }
    }

    override fun onTransportStateChanged(state: String) {
        scheduler.runOnState {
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
                val prop = m.property
                if (prop != null) {
                    cameraState = CameraStateReducer.apply(cameraState, prop, scheduler.nowMs())
                    zoomController.handleCameraPropertyUpdated(prop.id)
                    notifyPropertyUpdate(prop.id)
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

    private fun handleWritePropertyResponse(m: PbSubordinateMessage) {
        var pid = PropId.UNSPECIFIED
        if (m.controllerMessageId > 0L) {
            val mapped = pendingWritePropByMsgId.remove(m.controllerMessageId)
            if (mapped != null) {
                pid = mapped
                val idx = pendingWritePropIds.indexOf(mapped)
                if (idx >= 0) pendingWritePropIds.removeAt(idx)
            }
        }
        if (pid == PropId.UNSPECIFIED && pendingWritePropIds.isNotEmpty()) {
            pid = pendingWritePropIds.removeAt(0)
        }
        if (pendingWritePropByMsgId.size > 64) {
            pendingWritePropByMsgId.clear()
            pendingWritePropIds.clear()
        }
        val ok = m.statusCode == 0 || m.statusCode == 1

        var zoomSilentlyRetried = false
        if (pid == PropId.ACTIVE_CAM) {
            zoomController.handleActiveCamWriteCompletedSuccess(ok)
        } else if (pid == PropId.CAM_ZOOM) {
            zoomSilentlyRetried = zoomController.handleZoomWriteCompletedSuccess(ok)
        }

        if (!ok) {
            if (zoomSilentlyRetried) {
                // 切镜后的瞬态变焦错误正在静默重试：不弹 UI 错误
                return
            }
            // 相机拒绝写入：回读/应用相机回报的真实值并上报原因
            val prop = m.property
            if (prop != null) {
                cameraState = CameraStateReducer.apply(cameraState, prop, scheduler.nowMs())
                zoomController.handleCameraPropertyUpdated(prop.id)
                notifyPropertyUpdate(prop.id)
            } else if (pid != PropId.UNSPECIFIED) {
                sendReadProperty(pid)
            }
            notifyWriteFailureForProperty(pid, m.statusCode)
        } else {
            val prop = m.property
            if (prop != null) {
                cameraState = CameraStateReducer.apply(cameraState, prop, scheduler.nowMs())
                zoomController.handleCameraPropertyUpdated(prop.id)
                notifyPropertyUpdate(prop.id)
            } else if (pid != PropId.UNSPECIFIED) {
                // 拖动变焦标尺期间跳过每次 CAM_ZOOM 的回读；松手 280ms 后由 ZoomController 统一校准
                if (!(zoomController.isInteracting && pid == PropId.CAM_ZOOM)) {
                    sendReadProperty(pid)
                }
            }
        }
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
    }

    private fun sendReadProperty(propId: Int) {
        if (!dcOpen) return
        sendDc(ProtobufCodec.encodeReadProperty(++nextMsgId, propId))
    }

    // =========================================================================
    // Camera controls
    // =========================================================================

    private fun recordPendingWriteMsgId(msgId: Long, propId: Int) {
        pendingWritePropIds.add(propId)
        pendingWritePropByMsgId[msgId] = propId
    }

    private fun sendEncodedWriteForPropId(propId: Int, encoder: (Long) -> ByteArray) {
        scheduler.runOnState {
            if (!dcOpen) return@runOnState
            val msgId = ++nextMsgId
            val payload = encoder(msgId)
            recordPendingWriteMsgId(msgId, propId)
            sendDc(payload)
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

    override fun setIso(iso: Int, isAuto: Boolean) {
        sendEncodedWriteForPropId(PropId.CAM_SENSIBILITY) {
            ProtobufCodec.encodeWriteIso(it, isAuto, iso)
        }
    }

    override fun setShutterDisplayMode(mode: ShutterDisplayMode) {
        scheduler.runOnState {
            cameraState = cameraState.copy(shutterDisplayMode = mode)
            notifyPropertyUpdate(PropId.CAM_SHUTTER)
        }
    }

    override fun setShutterSpeedDenominator(den: Int, isAuto: Boolean) {
        sendEncodedWriteForPropId(PropId.CAM_SHUTTER) {
            ProtobufCodec.encodeWriteShutterSpeed(it, isAuto, den)
        }
    }

    override fun setShutterAngle(angleDegrees: Float, isAuto: Boolean) {
        // 用实际拍摄帧率换算成精确等效快门速度（相机端在所有模式下都稳妥接受 shutter_speed 1/den）
        if (isAuto) {
            setShutterSpeedDenominator(0, isAuto = true)
            return
        }
        val equivDen = cameraState.shutterSpeedDenominatorForAngle(angleDegrees)
        sendEncodedWriteForPropId(PropId.CAM_SHUTTER) {
            ProtobufCodec.encodeWriteShutterSpeed(it, isAuto = false, den = equivDen)
        }
    }

    override fun setWhiteBalanceKelvin(kelvin: Int, isAuto: Boolean) {
        sendEncodedWriteForPropId(PropId.CAM_WHITE_BALANCE) {
            ProtobufCodec.encodeWriteWhiteBalance(it, isAuto, kelvin)
        }
    }

    override fun setTint(tint: Int, isAuto: Boolean) {
        sendEncodedWriteForPropId(PropId.CAM_TINT) {
            ProtobufCodec.encodeWriteTint(it, isAuto, tint)
        }
    }

    override fun setExposureCompensation(stops: Float) {
        sendEncodedWriteForPropId(PropId.CAM_EXPOSURE_COMP) {
            ProtobufCodec.encodeWriteExposureComp(it, stops)
        }
    }

    override fun setFocusValue(value: Float, isAuto: Boolean) {
        val locked = cameraState.focusLocked
        sendEncodedWriteForPropId(PropId.CAM_FOCUS) {
            ProtobufCodec.encodeWriteFocus(it, isAuto, value, locked)
        }
    }

    override fun setFocusLocked(locked: Boolean) {
        val isAuto = cameraState.focusAuto
        val focusVal = cameraState.focusValue
        sendEncodedWriteForPropId(PropId.CAM_FOCUS) {
            ProtobufCodec.encodeWriteFocus(it, isAuto, focusVal, locked)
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
        val payload = ProtobufCodec.encodeWriteActiveCam(msgId, cameraId, isAuto)
        recordPendingWriteMsgId(msgId, PropId.ACTIVE_CAM)
        sendDc(payload)
    }

    override fun zoomSendZoomFactor(globalZoom: Float) {
        if (!dcOpen) return
        val msgId = ++nextMsgId
        val payload = ProtobufCodec.encodeWriteZoom(msgId, globalZoom)
        recordPendingWriteMsgId(msgId, PropId.CAM_ZOOM)
        sendDc(payload)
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
        sendEncodedWriteForPropId(PropId.CAM_STABILIZATION) {
            ProtobufCodec.encodeWriteStabilization(it, level)
        }
    }

    override fun setTorchEnabled(enabled: Boolean, level: Int) {
        sendEncodedWriteForPropId(PropId.CAM_LIGHT) {
            ProtobufCodec.encodeWriteLight(it, enabled, level)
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
            diagPropertyHistogram.fill(0L)
            return snap
        }
    }

    override fun release() {
        scheduler.runOnState {
            wantConnected = false
            sessionGen++
            stopHeartbeatTimer()
            zoomController.resetForDisconnect()
            val wsLocal = ws
            ws = null
            dcOpen = false
            helloCompleted = false
            wsAuthorized = false
            recCommandInFlight = false
            isSwitchingPreviewProfile = false
            previewSwitchSeq++
            pendingWritePropIds.clear()
            pendingWritePropByMsgId.clear()
            try {
                wsLocal?.close()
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

    private fun notifyWriteFailureForProperty(propId: Int, statusCode: Int) {
        val reason = when (statusCode) {
            2 -> "参数值超出范围或当前镜头不支持，已恢复真实值"
            3 -> "当前模式下该参数为只读，无法修改"
            4 -> "参数修改存在告警，已回读相机状态"
            5 -> "该修改需要在相机端确认"
            else -> "相机拒绝修改参数，已恢复真实值"
        }
        scheduler.runOnMain { listener?.onWritePropertyFailed(propId, statusCode, reason) }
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
