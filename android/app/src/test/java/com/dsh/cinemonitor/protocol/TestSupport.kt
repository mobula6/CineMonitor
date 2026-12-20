package com.dsh.cinemonitor.protocol

import java.io.ByteArrayOutputStream
import java.util.PriorityQueue

/** 虚拟时钟调度器：runOnState/runOnMain 同步内联执行，schedule 按虚拟毫秒顺序执行。 */
class ManualScheduler : ProtocolScheduler {
    var now: Long = 0L
        private set
    private var seq: Long = 0L
    private var shutDown: Boolean = false

    private class Task(val due: Long, val seq: Long, val block: () -> Unit)

    private val queue = PriorityQueue<Task>(compareBy<Task>({ it.due }, { it.seq }))

    override fun runOnState(block: () -> Unit) {
        if (shutDown) return
        block()
    }

    override fun runOnMain(block: () -> Unit) {
        block()
    }

    override fun schedule(delayMs: Long, block: () -> Unit) {
        if (shutDown) return
        queue.add(Task(now + (if (delayMs < 0) 0 else delayMs), seq++, block))
    }

    override fun nowMs(): Long = now

    override fun shutdown() {
        shutDown = true
        queue.clear()
    }

    fun advance(ms: Long) {
        val target = now + ms
        while (true) {
            val t = queue.peek() ?: break
            if (t.due > target) break
            queue.poll()
            now = t.due
            t.block()
        }
        now = target
    }

    fun advanceTo(target: Long) {
        if (target > now) advance(target - now)
    }

    val pendingCount: Int get() = queue.size
}

class FakeSignalSocket(private val listener: SignalSocketListener) : SignalSocket {
    override var isOpen: Boolean = false
        private set
    var closed: Boolean = false
        private set
    var connectHost: String? = null
    var connectPort: Int = 0
    var connectPath: String? = null
    var connectTimeoutSec: Double = 0.0
    val sentTexts = ArrayList<String>()
    val sentBinaries = ArrayList<ByteArray>()

    override fun connect(host: String, port: Int, path: String, timeoutSec: Double) {
        connectHost = host
        connectPort = port
        connectPath = path
        connectTimeoutSec = timeoutSec
    }

    override fun sendText(text: String): Boolean {
        if (!isOpen) return false
        sentTexts.add(text)
        return true
    }

    override fun sendBinary(data: ByteArray): Boolean {
        if (!isOpen) return false
        sentBinaries.add(data.copyOf())
        return true
    }

    override fun close() {
        closed = true
        isOpen = false
    }

    // --- 模拟相机端事件 ---
    fun serverOpen() {
        isOpen = true
        listener.onOpen(this)
    }

    fun serverSendText(text: String) {
        listener.onText(this, text)
    }

    fun serverClose(code: Int = 1000, reason: String? = null) {
        isOpen = false
        listener.onClose(this, code, reason)
    }

    fun serverError(code: Int, message: String) {
        listener.onError(this, code, message)
    }
}

class FakeTransport : WebRtcTransport {
    override var transportListener: WebRtcTransport.Listener? = null
    val dcSent = ArrayList<ByteArray>()
    val calls = ArrayList<String>()
    val sdpOffers = ArrayList<Pair<String, Long>>()
    val iceCandidates = ArrayList<String>()
    var prepareResult: Boolean = true
    var prepareCalls: Int = 0
    var sendDcResult: Boolean = true
    var closedDcCount: Int = 0
    var closedPcCount: Int = 0

    override fun preparePeerConnection(): Boolean {
        prepareCalls++
        calls.add("prepare")
        return prepareResult
    }

    override fun handleRemoteSdpOffer(sdpOffer: String, subordinateMsgId: Long) {
        calls.add("offer:$subordinateMsgId")
        sdpOffers.add(sdpOffer to subordinateMsgId)
    }

    override fun addRemoteIceCandidate(candidateSdp: String, sdpMid: String?, sdpMLineIndex: Int) {
        iceCandidates.add(candidateSdp)
    }

    override fun sendDataChannelData(data: ByteArray): Boolean {
        calls.add("dc")
        dcSent.add(data.copyOf())
        return sendDcResult
    }

    override fun closeDataChannel() {
        calls.add("closeDc")
        closedDcCount++
    }

    override fun closePeerConnection() {
        calls.add("closePc")
        closedPcCount++
    }

    override fun prepareForPreviewRenegotiation() {
        calls.add("prepareReneg")
    }
}

class RecordingListener : ProtocolEngine.Listener {
    val states = ArrayList<Pair<SessionState, String?>>()
    val cameraUpdates = ArrayList<Pair<CameraState, Int>>()
    val errors = ArrayList<Pair<Int, String>>()
    val writeFailures = ArrayList<Triple<Int, Int, String>>()
    val recordingFailures = ArrayList<Triple<Boolean, Int, String>>()
    val switchBegan = ArrayList<PreviewProfile>()
    val switchCompleted = ArrayList<Triple<PreviewProfile, Boolean, String?>>()
    val zoomStates = ArrayList<ZoomState>()
    val diagEvents = ArrayList<String>()
    val connectionSteps = ArrayList<ConnectionStep>()
    val parameterWriteFailures = ArrayList<WriteFailureInfo>()

    override fun onSessionStateChanged(state: SessionState, detail: String?) {
        states.add(state to detail)
    }

    override fun onCameraStateChanged(state: CameraState, propertyId: Int) {
        cameraUpdates.add(state to propertyId)
    }

    override fun onError(errorCode: Int, message: String) {
        errors.add(errorCode to message)
    }

    override fun onWritePropertyFailed(propertyId: Int, statusCode: Int, reason: String) {
        writeFailures.add(Triple(propertyId, statusCode, reason))
    }

    override fun onConnectionStep(step: ConnectionStep) {
        connectionSteps.add(step)
    }

    override fun onParameterWriteFailed(info: WriteFailureInfo) {
        parameterWriteFailures.add(info)
    }

    override fun onRecordingCommandFailed(isStart: Boolean, statusCode: Int, reason: String) {
        recordingFailures.add(Triple(isStart, statusCode, reason))
    }

    override fun onPreviewSwitchBegan(targetProfile: PreviewProfile) {
        switchBegan.add(targetProfile)
    }

    override fun onPreviewSwitchCompleted(effectiveProfile: PreviewProfile, success: Boolean, reason: String?) {
        switchCompleted.add(Triple(effectiveProfile, success, reason))
    }

    override fun onZoomStateChanged(zoomState: ZoomState) {
        zoomStates.add(zoomState)
    }

    override fun onProtocolDiagEvent(message: String) {
        diagEvents.add(message)
    }

    val lastState: SessionState? get() = states.lastOrNull()?.first
    val stateSeq: List<SessionState> get() = states.map { it.first }
}

/** 测试用「相机端」Protobuf 编码器（构造下发到控制端的 SubordinateMessages）。 */
object ServerPb {
    class Writer {
        private val out = ByteArrayOutputStream(64)
        fun varint(v: Long) {
            var x = v
            while ((x and 0x7FL.inv()) != 0L) {
                out.write(((x and 0x7F).toInt()) or 0x80)
                x = x ushr 7
            }
            out.write(x.toInt() and 0xFF)
        }

        fun tag(f: Int, wt: Int) = varint(((f shl 3) or (wt and 7)).toLong())
        fun u(f: Int, v: Long) {
            tag(f, 0); varint(v)
        }

        fun i32(f: Int, v: Int) = u(f, v.toLong())

        fun f32(f: Int, v: Float) {
            val bits = java.lang.Float.floatToRawIntBits(v)
            tag(f, 5)
            out.write(bits and 0xFF); out.write((bits ushr 8) and 0xFF)
            out.write((bits ushr 16) and 0xFF); out.write((bits ushr 24) and 0xFF)
        }

        fun len(f: Int, bytes: ByteArray) {
            tag(f, 2); varint(bytes.size.toLong()); out.write(bytes)
        }

        fun str(f: Int, s: String) {
            if (s.isNotEmpty()) len(f, s.toByteArray(Charsets.UTF_8))
        }

        fun rat(f: Int, num: Int, den: Int) {
            val w = Writer()
            if (num != 0) w.u(1, num.toLong())
            if (den != 0) w.u(2, den.toLong())
            len(f, w.bytes())
        }

        fun bytes(): ByteArray = out.toByteArray()
    }

    fun controllerMessage(msgId: Long, controllerMsgId: Long?, kind: Int, body: ByteArray): ByteArray {
        val cm = Writer()
        if (msgId != 0L) cm.u(1, msgId)
        if (controllerMsgId != null) cm.u(2, controllerMsgId)
        cm.len(kind, body)
        val out = Writer()
        out.len(1, cm.bytes())
        return out.bytes()
    }

    fun propBytes(propId: Int, value: ByteArray): ByteArray {
        val w = Writer()
        w.u(1, propId.toLong())
        w.len(propId, value)
        return w.bytes()
    }

    fun readPropResp(msgId: Long, propId: Int, value: ByteArray): ByteArray {
        val b = Writer()
        b.len(1, propBytes(propId, value))
        return controllerMessage(msgId, null, SubKind.READ_PROPERTY_RESPONSE, b.bytes())
    }

    fun propChanged(msgId: Long, propId: Int, value: ByteArray): ByteArray {
        val b = Writer()
        b.len(1, propBytes(propId, value))
        return controllerMessage(msgId, null, SubKind.PROPERTY_CHANGED_EVENT, b.bytes())
    }

    fun writeResp(msgId: Long, cmid: Long, status: Int, prop: ByteArray? = null): ByteArray {
        val b = Writer()
        b.u(1, status.toLong())
        if (prop != null) b.len(4, prop)
        return controllerMessage(msgId, cmid, SubKind.WRITE_PROPERTY_RESPONSE, b.bytes())
    }

    fun statusResp(msgId: Long, kind: Int, status: Int): ByteArray {
        val b = Writer()
        b.u(1, status.toLong())
        return controllerMessage(msgId, null, kind, b.bytes())
    }

    fun sdpRequest(msgId: Long, sdp: String): ByteArray {
        val b = Writer()
        b.len(1, sdp.toByteArray(Charsets.UTF_8))
        return controllerMessage(msgId, null, SubKind.WEBRTC_SDP_REQUEST, b.bytes())
    }

    fun framesDropped(msgId: Long, count: Long): ByteArray {
        val b = Writer()
        b.u(1, count)
        return controllerMessage(msgId, null, SubKind.FRAMES_DROPPED_EVENT, b.bytes())
    }

    fun helloResponse(
        msgId: Long,
        appVersion: String = "3.5.1",
        deviceModel: String = "iPhone 13",
        codecs: List<Int> = listOf(1, 2),
        packed: Boolean = true,
    ): ByteArray {
        val app = Writer()
        app.str(1, "Blackmagic Camera")
        app.str(2, appVersion)
        app.str(5, deviceModel)
        val b = Writer()
        b.len(1, app.bytes())
        if (packed) {
            val packedW = Writer()
            codecs.forEach { packedW.varint(it.toLong()) }
            b.len(2, packedW.bytes())
        } else {
            codecs.forEach { b.u(2, it.toLong()) }
        }
        return controllerMessage(msgId, null, SubKind.HELLO_RESPONSE, b.bytes())
    }

    // ---- 属性 value 构造 ----

    fun battery(percentage: Float): ByteArray {
        val w = Writer(); w.f32(1, percentage); return w.bytes()
    }

    fun activeCam(id: String, isAuto: Boolean = false): ByteArray {
        val w = Writer(); w.str(1, id); w.u(2, if (isAuto) 1 else 0); return w.bytes()
    }

    fun zoom(factor: Float): ByteArray {
        val w = Writer(); w.f32(1, factor); return w.bytes()
    }

    fun framerate(num: Int, den: Int): ByteArray {
        val w = Writer(); w.rat(1, num, den); return w.bytes()
    }

    fun shutter(metering: Int, speedDen: Int? = null, angle: Float? = null): ByteArray {
        val w = Writer()
        w.u(1, metering.toLong())
        if (speedDen != null) w.rat(2, 1, speedDen)
        if (angle != null) w.f32(3, angle)
        return w.bytes()
    }

    fun iso(metering: Int, iso: Int): ByteArray {
        val w = Writer(); w.u(1, metering.toLong()); w.u(2, iso.toLong()); return w.bytes()
    }

    fun focus(auto: Boolean, value: Float? = null, locked: Boolean = false, hasValue: Boolean = value != null): ByteArray {
        val w = Writer()
        w.u(1, if (auto) 1 else 0)
        if (hasValue && value != null) w.f32(2, value)
        w.u(4, if (locked) 1 else 0)
        return w.bytes()
    }

    fun recordingState(
        recording: Boolean,
        writing: Boolean = false,
        paused: Boolean = false,
        hasSystemTimecode: Boolean = false,
        systemSeconds: Long = 0,
        systemFrames: Long = 0,
        hasRecordedDuration: Boolean = false,
        durationSeconds: Long = 0,
        durationFrames: Long = 0,
    ): ByteArray {
        val w = Writer()
        w.u(1, if (recording) 1 else 0)
        w.u(2, if (writing) 1 else 0)
        if (hasSystemTimecode) {
            val t = Writer(); t.u(1, systemSeconds); t.u(2, systemFrames); w.len(4, t.bytes())
        }
        if (hasRecordedDuration) {
            val t = Writer(); t.u(1, durationSeconds); t.u(2, durationFrames); w.len(5, t.bytes())
        }
        w.u(7, if (paused) 1 else 0)
        return w.bytes()
    }

    fun lut(selected: String, display: Boolean, record: Boolean): ByteArray {
        val w = Writer()
        if (selected.isNotEmpty()) w.str(1, selected)
        w.u(2, if (display) 1 else 0)
        w.u(3, if (record) 1 else 0)
        return w.bytes()
    }

    data class CamSpec(
        val id: String,
        val lensType: Int,
        val focalLengthMm: Int,
        val opticalZoom: Float,
        val zoomMin: Float,
        val zoomMax: Float,
        val maxAperture: Float = 1.8f,
        val disabled: Boolean = false,
        val unavailable: Boolean = false,
    )

    fun availableCams(cams: List<CamSpec>, autoSupported: Boolean = true): ByteArray {
        val w = Writer()
        for (c in cams) {
            val lens = Writer()
            lens.u(1, c.lensType.toLong())
            lens.u(2, c.focalLengthMm.toLong())
            lens.f32(3, c.opticalZoom)
            lens.f32(4, c.maxAperture)
            lens.f32(5, c.zoomMin)
            lens.f32(6, c.zoomMax)
            lens.u(10, if (c.unavailable) 1 else 0)
            val cam = Writer()
            cam.str(1, c.id)
            cam.len(2, lens.bytes())
            cam.u(13, if (c.disabled) 1 else 0)
            w.len(1, cam.bytes())
        }
        w.u(2, if (autoSupported) 1 else 0)
        return w.bytes()
    }
}

/** 引擎测试夹具：虚拟时钟 + 假 WebSocket + 假 WebRTC 传输 + 记录监听器。 */
class EngineHarness(
    val pin: String = "1234567890",
    diagEnabled: Boolean = true,
    lastCameraMemory: LastCameraMemory? = null,
) {
    val scheduler = ManualScheduler()
    val listener = RecordingListener()
    val sockets = ArrayList<FakeSignalSocket>()
    val transport = FakeTransport()
    val engine: RemoteControllerEngine = RemoteControllerEngine(
        listener = listener,
        scheduler = scheduler,
        socketFactory = { l -> FakeSignalSocket(l).also { sockets.add(it) } },
        diagEnabled = diagEnabled,
        lastCameraMemory = lastCameraMemory,
    ).also { it.transport = transport }

    val ws: FakeSignalSocket get() = sockets.last()

    companion object {
        const val SERVER_NONCE_HEX =
            "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f" +
                "202122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f"
    }

    fun connect(host: String = "192.168.1.50", port: Int = 2222) {
        engine.connect(ConnectionRequest(host = host, port = port, pin = pin))
    }

    fun completeAuth(
        status: String = "ready",
        nonceHex: String = SERVER_NONCE_HEX,
        deviceName: String = "Camera A",
    ): Pair<Map<String, Any?>, Map<String, Any?>> {
        connect()
        ws.serverOpen()
        val hello = MiniJson.parseObjectOrNull(ws.sentTexts.last())!!
        ws.serverSendText(
            """{"type":"hello_response","data":{"status":"$status","nonce":"$nonceHex",""" +
                """"info":{"device_name":"$deviceName","model_name":"iPhone 13","slate_name":"A"}}}"""
        )
        val conn = MiniJson.parseObjectOrNull(ws.sentTexts.last())!!
        ws.serverSendText("""{"type":"conn_response","data":{"status":"authorized"}}""")
        return hello to conn
    }

    fun completeDataChannelHello(helloResponse: ByteArray = ServerPb.helloResponse(500)): ByteArray {
        completeAuth()
        transport.transportListener!!.onDataChannelOpen()
        transport.transportListener!!.onDataChannelData(helloResponse)
        return helloResponse
    }

    fun enterPreviewing(msgId: Long = 777): String {
        val sdp = "v=0\r\no=- 1 2 IN IP4 192.168.1.50\r\ns=-\r\nt=0 0\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\n"
        transport.transportListener!!.onDataChannelData(ServerPb.sdpRequest(msgId, sdp))
        return sdp
    }
}
