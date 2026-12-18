package com.dsh.cinemonitor.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteControllerEngineTest {

    private fun jsonMsg(type: String, data: Map<String, Any?>): String =
        MiniJson.serialize(linkedMapOf("type" to type, "data" to data))

    private fun EngineHarness.authenticate(deviceName: String = "Camera A") {
        ws.serverOpen()
        ws.serverSendText(
            jsonMsg(
                "hello_response",
                linkedMapOf(
                    "status" to "ready",
                    "nonce" to EngineHarness.SERVER_NONCE_HEX,
                    "info" to linkedMapOf("device_name" to deviceName, "model_name" to "iPhone 13", "slate_name" to "A"),
                ),
            )
        )
        ws.serverSendText(jsonMsg("conn_response", linkedMapOf("status" to "authorized")))
    }

    private fun EngineHarness.dcHello(resp: ByteArray = ServerPb.helloResponse(500)) {
        transport.transportListener!!.onDataChannelOpen()
        transport.transportListener!!.onDataChannelData(resp)
    }

    private fun EngineHarness.connectAndHello(resp: ByteArray = ServerPb.helloResponse(500)) {
        connect()
        authenticate()
        dcHello(resp)
    }

    private fun dcMsg(bytes: ByteArray): PbSubordinateMessage =
        ProtobufCodec.decodeSubordinateMessages(bytes).single()

    private fun tintValue(metering: Int, tint: Int): ByteArray {
        val w = ServerPb.Writer()
        w.u(1, metering.toLong())
        w.u(2, tint.toLong())
        return w.bytes()
    }

    private fun recordingFormat(width: Int, height: Int, colorSpace: Int = 0, openGate: Boolean = false): ByteArray {
        val w = ServerPb.Writer()
        w.u(1, width.toLong())
        w.u(2, height.toLong())
        w.u(3, colorSpace.toLong())
        w.u(4, if (openGate) 1 else 0)
        return w.bytes()
    }

    private data class Outbound(val msgId: Long, val subId: Long?, val field: Int, val body: ByteArray)

    private class ByteReader(val d: ByteArray, var p: Int = 0) {
        fun varint(): Long {
            var v = 0L
            var shift = 0
            while (true) {
                val b = d[p++].toInt() and 0xFF
                v = v or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return v
                shift += 7
            }
        }
    }

    /** 解析本端发出的 ControllerMessages（提取 msgId/subId/oneof field/body）。 */
    private fun parseOutbound(bytes: ByteArray): Outbound {
        val r = ByteReader(bytes)
        val t1 = r.varint()
        assertEquals("outer field 1", 1L, t1 ushr 3)
        val len = r.varint().toInt()
        val cm = bytes.copyOfRange(r.p, r.p + len)
        val cr = ByteReader(cm)
        var msgId = 0L
        var subId: Long? = null
        var field = -1
        var body = ByteArray(0)
        while (cr.p < cm.size) {
            val t = cr.varint()
            val f = (t ushr 3).toInt()
            val wt = (t and 7L).toInt()
            when {
                f == 1 && wt == 0 -> msgId = cr.varint()
                f == 2 && wt == 0 -> subId = cr.varint()
                wt == 2 -> {
                    val l = cr.varint().toInt()
                    field = f
                    body = cm.copyOfRange(cr.p, cr.p + l)
                    cr.p += l
                }
                wt == 0 -> cr.varint()
                wt == 5 -> cr.p += 4
                wt == 1 -> cr.p += 8
                else -> error("bad wire type $wt")
            }
        }
        return Outbound(msgId, subId, field, body)
    }

    private fun assertLastReadProperty(h: EngineHarness, propId: Int) {
        val last = h.transport.dcSent.last()
        val o = parseOutbound(last)
        assertEquals("read_property oneof field", 5, o.field)
        assertArrayEquals(ProtobufCodec.encodeReadProperty(o.msgId, propId), last)
    }

    private fun assertLastStopPreview(h: EngineHarness) {
        val last = h.transport.dcSent.last()
        val o = parseOutbound(last)
        assertEquals("stop_preview oneof field", 8, o.field)
        assertArrayEquals(ProtobufCodec.encodeStopPreview(o.msgId), last)
    }

    private fun assertLastStartPreview(h: EngineHarness, codec: Int, fpsNum: Int, audioChannels: Int) {
        val last = h.transport.dcSent.last()
        val o = parseOutbound(last)
        assertEquals("start_preview oneof field", 7, o.field)
        assertArrayEquals(ProtobufCodec.encodeStartPreview(o.msgId, codec, fpsNum, 1, audioChannels), last)
    }

    private fun assertLastStartRecording(h: EngineHarness, dimScreen: Boolean) {
        val last = h.transport.dcSent.last()
        val o = parseOutbound(last)
        assertEquals("start_recording oneof field", 9, o.field)
        assertArrayEquals(ProtobufCodec.encodeStartRecording(o.msgId, dimScreen), last)
    }

    private fun assertLastStopRecording(h: EngineHarness) {
        val last = h.transport.dcSent.last()
        val o = parseOutbound(last)
        assertEquals("stop_recording oneof field", 10, o.field)
        assertArrayEquals(ProtobufCodec.encodeStopRecording(o.msgId), last)
    }

    private fun assertLastPauseRecording(h: EngineHarness) {
        val last = h.transport.dcSent.last()
        val o = parseOutbound(last)
        assertEquals("pause_recording oneof field", 19, o.field)
        assertArrayEquals(ProtobufCodec.encodePauseRecording(o.msgId), last)
    }

    private fun assertLastHeartbeat(h: EngineHarness) {
        val last = h.transport.dcSent.last()
        val o = parseOutbound(last)
        assertEquals("heartbeat_request oneof field", 11, o.field)
        assertArrayEquals(ProtobufCodec.encodeHeartbeatRequest(o.msgId), last)
    }

    private fun assertLastDisconnectEvent(h: EngineHarness) {
        val last = h.transport.dcSent.last()
        val o = parseOutbound(last)
        assertEquals("disconnect_event oneof field", 4, o.field)
        assertArrayEquals(ProtobufCodec.encodeDisconnectEvent(o.msgId), last)
    }

    // =========================================================================
    // 认证 + 交接 + DataChannel Hello
    // =========================================================================

    @Test
    fun happyPathAuthHandoffAndDataChannelHello() {
        val memory = InMemoryLastCameraMemory()
        val h = EngineHarness(lastCameraMemory = memory)
        h.connect()

        assertEquals(SessionState.CONNECTING, h.engine.sessionState)
        assertEquals(listOf(SessionState.CONNECTING to "192.168.1.50:2222"), h.listener.states)
        val sock = h.ws
        assertEquals("192.168.1.50", sock.connectHost)
        assertEquals(2222, sock.connectPort)
        assertEquals("/", sock.connectPath)
        assertEquals(10.0, sock.connectTimeoutSec, 0.0)

        sock.serverOpen()
        assertEquals(SessionState.AUTHENTICATING, h.engine.sessionState)
        assertEquals("Handshake", h.listener.states.last().second)
        val hello = MiniJson.parseObjectOrNull(sock.sentTexts.last())!!
        assertEquals("hello_request", hello["type"])
        val data = hello["data"] as Map<*, *>
        val info = data["info"] as Map<*, *>
        assertEquals("CineMonitor-iPad", info["device_name"])
        assertEquals("CineMonitor-iPad", info["slate_name"])
        assertEquals("iPad Pro", info["model_name"])
        assertEquals(5, (info["proto_major"] as Number).toInt())
        assertEquals(0, (info["proto_minor"] as Number).toInt())
        assertTrue((info["uuid"] as String).matches(Regex("[0-9A-F]{8}-[0-9A-F]{4}-[0-9A-F]{4}-[0-9A-F]{4}-[0-9A-F]{12}")))
        assertTrue((data["nonce"] as String).matches(Regex("[0-9a-f]{64}")))

        sock.serverSendText(
            jsonMsg(
                "hello_response",
                linkedMapOf(
                    "status" to "ready",
                    "nonce" to EngineHarness.SERVER_NONCE_HEX,
                    "info" to linkedMapOf("device_name" to "Camera A", "model_name" to "iPhone 13", "slate_name" to "A"),
                ),
            )
        )
        val conn = MiniJson.parseObjectOrNull(sock.sentTexts.last())!!
        assertEquals("conn_request", conn["type"])
        assertEquals(
            "970efe7a554a11df43029332429043deea60e6fe2845e16449b130a5f6a48519",
            (conn["data"] as Map<*, *>)["password"],
        )
        assertEquals("Camera A", h.engine.cameraState.deviceName)
        assertEquals("iPhone 13", h.engine.cameraState.modelName)
        assertEquals("A", h.engine.cameraState.slateName)

        sock.serverSendText(jsonMsg("conn_response", linkedMapOf("status" to "authorized")))
        assertEquals(SessionState.NEGOTIATING, h.engine.sessionState)
        assertEquals("Camera A", h.listener.states.last().second)
        assertEquals(1, h.transport.prepareCalls)

        // 空 Offer → 最小空 Answer（不进入 WebRTC）
        sock.serverSendText(jsonMsg("sdp_offer", linkedMapOf("value" to "v=0\r\n")))
        val emptyAnswer = MiniJson.parseObjectOrNull(sock.sentTexts.last())!!
        assertEquals("sdp_answer", emptyAnswer["type"])
        assertEquals(RemoteAuth.EMPTY_SDP_ANSWER, (emptyAnswer["data"] as Map<*, *>)["value"])
        assertTrue(h.transport.sdpOffers.isEmpty())

        // 正式 Offer → 交给 transport（subordinateMsgId = 0）
        val offer = "v=0\r\no=- 1 1 IN IP4 192.168.1.50\r\ns=-\r\nt=0 0\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\n"
        sock.serverSendText(jsonMsg("sdp_offer", linkedMapOf("value" to offer)))
        assertEquals(1, h.transport.sdpOffers.size)
        assertEquals(offer, h.transport.sdpOffers[0].first)
        assertEquals(0L, h.transport.sdpOffers[0].second)

        // ICE 双向
        sock.serverSendText(
            jsonMsg("ice_candidate", linkedMapOf("value" to "candidate:1 1 udp 2113937151 192.168.1.50 5000 typ host"))
        )
        sock.serverSendText(jsonMsg("ice_candidate", linkedMapOf("value" to "not-a-candidate")))
        assertEquals(
            listOf("candidate:1 1 udp 2113937151 192.168.1.50 5000 typ host"),
            h.transport.iceCandidates,
        )
        h.transport.transportListener!!.onLocalIceCandidate("candidate:2 1 udp 1 192.168.1.9 5001 typ host", null, 0)
        val iceMsg = MiniJson.parseObjectOrNull(sock.sentTexts.last())!!
        assertEquals("ice_candidate", iceMsg["type"])
        assertEquals("candidate:2 1 udp 1 192.168.1.9 5001 typ host", (iceMsg["data"] as Map<*, *>)["value"])
        h.transport.transportListener!!.onLocalIceCandidate("", null, 0) // 空候选忽略
        assertEquals(4, sock.sentTexts.size) // hello_request / conn_request / 空 Offer 的 sdp_answer / ice_candidate

        // SDP Answer（WS，subId=0）
        h.transport.transportListener!!.onSdpAnswer("v=0\r\nanswer\r\n", 0L)
        val ans = MiniJson.parseObjectOrNull(sock.sentTexts.last())!!
        assertEquals("sdp_answer", ans["type"])
        assertEquals("v=0\r\nanswer\r\n", (ans["data"] as Map<*, *>)["value"])

        // DC 打开 → Protobuf HelloRequest（msgId=1, device_model=controllerName）
        h.transport.transportListener!!.onDataChannelOpen()
        assertEquals(1, h.transport.dcSent.size)
        assertArrayEquals(ProtobufCodec.encodeHelloRequest(1, ProtocolEngine.CONTROLLER_NAME), h.transport.dcSent[0])

        // HelloResponse → CONNECTED + 28 项核心属性读取
        val helloResp = ServerPb.helloResponse(500, appVersion = "3.5.2", deviceModel = "iPhone 13", codecs = listOf(1, 2))
        h.transport.transportListener!!.onDataChannelData(helloResp)
        assertEquals(SessionState.CONNECTED, h.engine.sessionState)
        assertEquals("Camera A", h.listener.states.last().second)
        assertEquals("3.5.2", h.engine.cameraState.appVersion)
        assertEquals("iPhone 13", h.engine.cameraState.modelName)
        assertEquals(listOf(RemoteVideoCodec.H264, RemoteVideoCodec.H265_MAIN), h.engine.cameraState.supportedVideoCodecs)

        val expectedCore = intArrayOf(3, 4, 5, 22, 6, 28, 7, 29, 8, 27, 9, 30, 10, 25, 11, 26, 12, 34, 13, 33, 15, 16, 18, 19, 24, 40, 41, 42)
        assertArrayEquals(expectedCore, RemoteControllerEngine.CORE_PROPERTY_IDS)
        assertEquals(28, RemoteControllerEngine.CORE_PROPERTY_IDS.size)
        assertEquals(ProtocolEngine.CORE_PROPERTY_COUNT, RemoteControllerEngine.CORE_PROPERTY_IDS.size)
        assertEquals(29, h.transport.dcSent.size)
        for (i in expectedCore.indices) {
            assertArrayEquals(
                "core read #$i",
                ProtobufCodec.encodeReadProperty(2L + i, expectedCore[i]),
                h.transport.dcSent[1 + i],
            )
        }

        // 记住上次相机（非敏感元数据，无 PIN）
        val rec = memory.load()!!
        assertEquals("manual-192.168.1.50:2222", rec.cameraKey)
        assertEquals("192.168.1.50", rec.host)
        assertEquals(2222, rec.port)
        assertEquals("Camera A", rec.deviceName)

        // DC SDP Answer 路由（subId != 0 → webrtc_sdp_response，controller_message_id 透传）
        h.transport.transportListener!!.onSdpAnswer("dc-answer", 888L)
        assertArrayEquals(
            ProtobufCodec.encodeWebrtcSdpResponse(30, 888, "dc-answer".toByteArray(Charsets.UTF_8)),
            h.transport.dcSent.last(),
        )

        // 入站 WEBRTC_SDP_REQUEST → PREVIEWING（subId = 请求 message_id）
        val sdp = "v=0\r\no=- 1 2 IN IP4 192.168.1.50\r\ns=-\r\nt=0 0\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\n"
        h.transport.transportListener!!.onDataChannelData(ServerPb.sdpRequest(777, sdp))
        assertEquals(SessionState.PREVIEWING, h.engine.sessionState)
        assertEquals("Camera A", h.listener.states.last().second)
        assertEquals(sdp to 777L, h.transport.sdpOffers.last())
    }

    @Test
    fun wsErrorBeforeAuthTriggersReconnectWithExponentialBackoff() {
        val h = EngineHarness()
        h.connect()
        val first = h.ws
        first.serverError(-1, "TCP 连接失败")
        assertEquals(listOf(-1 to "TCP 连接失败"), h.listener.errors)
        assertEquals(SessionState.RECONNECTING, h.engine.sessionState)
        assertEquals("Reconnecting in 2s", h.listener.states.last().second)
        assertTrue(first.closed)
        assertEquals(1, h.sockets.size)
        h.scheduler.advance(1999)
        assertEquals(1, h.sockets.size)
        h.scheduler.advance(1)
        assertEquals(2, h.sockets.size)
        assertEquals(SessionState.CONNECTING, h.engine.sessionState)
        assertEquals("192.168.1.50", h.sockets[1].connectHost)

        // 未开 DC 时服务器关闭 WS → 继续退避 4s
        h.ws.serverClose(1000, null)
        assertEquals(SessionState.RECONNECTING, h.engine.sessionState)
        assertEquals("Reconnecting in 4s", h.listener.states.last().second)
        h.scheduler.advance(3999)
        assertEquals(2, h.sockets.size)
        h.scheduler.advance(1)
        assertEquals(3, h.sockets.size)
    }

    @Test
    fun helloResponseBusyBackoffSequenceCapsAt15s() {
        val h = EngineHarness()
        h.connect()
        h.ws.serverOpen()
        h.ws.serverSendText(jsonMsg("hello_response", linkedMapOf("status" to "busy")))
        assertEquals(listOf(-101 to "已被其他设备控制"), h.listener.errors)
        assertEquals(SessionState.RECONNECTING, h.engine.sessionState)
        assertEquals("Reconnecting in 2s", h.listener.states.last().second)

        val expectedDelays = listOf(2_000L, 4_000L, 8_000L, 15_000L, 15_000L)
        for ((idx, delay) in expectedDelays.withIndex()) {
            val socketsBefore = h.sockets.size
            h.scheduler.advance(delay - 1)
            assertEquals(socketsBefore, h.sockets.size)
            h.scheduler.advance(1)
            assertEquals(socketsBefore + 1, h.sockets.size)
            assertEquals(SessionState.CONNECTING, h.engine.sessionState)
            if (idx < expectedDelays.size - 1) {
                h.ws.serverOpen()
                h.ws.serverSendText(jsonMsg("hello_response", linkedMapOf("status" to "busy")))
                assertEquals(SessionState.RECONNECTING, h.engine.sessionState)
                assertEquals("Reconnecting in ${minOf(delay * 2, 15_000L) / 1000}s", h.listener.states.last().second)
            }
        }
        assertEquals(5, h.listener.errors.count { it.first == -101 })
        // 再次 busy：已封顶 15s
        h.ws.serverOpen()
        h.ws.serverSendText(jsonMsg("hello_response", linkedMapOf("status" to "busy")))
        assertEquals("Reconnecting in 15s", h.listener.states.last().second)
    }

    @Test
    fun healthyConnectionOver30sResetsBackoff() {
        val h = EngineHarness()
        h.connect()
        h.authenticate()
        h.dcHello()
        assertEquals(SessionState.CONNECTED, h.engine.sessionState)

        // 第 1 次断开：2s 后退避到 4s
        h.transport.transportListener!!.onDataChannelClosed()
        assertEquals(SessionState.RECONNECTING, h.engine.sessionState)
        assertEquals("Reconnecting in 2s", h.listener.states.last().second)
        h.scheduler.advance(2_000)
        assertEquals(2, h.sockets.size)
        assertEquals(SessionState.CONNECTING, h.engine.sessionState)
        // 第 2 次尝试失败：4s 后退避到 8s
        h.ws.serverError(-1, "TCP 连接失败")
        assertEquals("Reconnecting in 4s", h.listener.states.last().second)
        h.scheduler.advance(4_000)
        assertEquals(3, h.sockets.size)
        // 第 3 次成功并保持健康 31s
        h.authenticate()
        h.dcHello()
        assertEquals(SessionState.CONNECTED, h.engine.sessionState)
        for (i in 0 until 10) {
            h.scheduler.advance(3_000)
            h.transport.transportListener!!.onDataChannelData(
                ServerPb.controllerMessage(900, null, SubKind.HEARTBEAT_REQUEST, ByteArray(0))
            )
        }
        h.scheduler.advance(1_000) // 已连接 31s
        assertEquals(SessionState.CONNECTED, h.engine.sessionState)
        // 健康 >30s 后再断开：退避重置为 2s
        h.transport.transportListener!!.onDataChannelClosed()
        assertEquals(SessionState.RECONNECTING, h.engine.sessionState)
        assertEquals("Reconnecting in 2s", h.listener.states.last().second)
    }

    @Test
    fun wrongPinEntersErrorAndNeverAutoReconnects() {
        val h = EngineHarness()
        h.connect()
        h.ws.serverOpen()
        h.ws.serverSendText(
            jsonMsg(
                "hello_response",
                linkedMapOf("status" to "ready", "nonce" to EngineHarness.SERVER_NONCE_HEX, "info" to linkedMapOf("device_name" to "Camera A")),
            )
        )
        assertEquals("conn_request", MiniJson.parseObjectOrNull(h.ws.sentTexts.last())!!["type"])
        h.ws.serverSendText(jsonMsg("conn_response", linkedMapOf("status" to "auth_error")))

        assertEquals(SessionState.ERROR, h.engine.sessionState)
        assertEquals(SessionState.ERROR, h.listener.states.last().first)
        assertEquals("PIN 认证失败", h.listener.states.last().second)
        assertEquals(listOf(-100 to "PIN 认证失败：PIN 错误"), h.listener.errors)
        assertTrue(h.ws.closed)
        assertEquals(1, h.sockets.size)
        h.scheduler.advance(120_000)
        assertEquals(1, h.sockets.size)
        assertEquals(SessionState.ERROR, h.engine.sessionState)
    }

    @Test
    fun invalidServerNonceReportsMinus102WithoutReconnect() {
        val h = EngineHarness()
        h.connect()
        h.ws.serverOpen()
        val sentBefore = h.ws.sentTexts.size
        h.ws.serverSendText(jsonMsg("hello_response", linkedMapOf("status" to "ready", "nonce" to "zz", "info" to linkedMapOf<String, Any?>())))
        assertEquals(-102, h.listener.errors[0].first)
        assertEquals("服务器 nonce 无效", h.listener.errors[0].second)
        assertEquals(sentBefore, h.ws.sentTexts.size) // 未发送 conn_request
        assertEquals(SessionState.DISCONNECTED, h.engine.sessionState)
        h.scheduler.advance(60_000)
        assertEquals(1, h.sockets.size)
    }

    @Test
    fun connResponseBusyReportsMinus101AndRetries() {
        val h = EngineHarness()
        h.connect()
        h.ws.serverOpen()
        h.ws.serverSendText(
            jsonMsg(
                "hello_response",
                linkedMapOf("status" to "ready", "nonce" to EngineHarness.SERVER_NONCE_HEX, "info" to linkedMapOf<String, Any?>()),
            )
        )
        h.ws.serverSendText(jsonMsg("conn_response", linkedMapOf("status" to "busy")))
        assertEquals(-101, h.listener.errors[0].first)
        assertEquals("已被其他设备控制", h.listener.errors[0].second)
        assertEquals(SessionState.RECONNECTING, h.engine.sessionState)
        assertEquals("Reconnecting in 2s", h.listener.states.last().second)
        h.scheduler.advance(2_000)
        assertEquals(2, h.sockets.size)
    }

    @Test
    fun preparePeerConnectionFailureReportsMinus103AndSendsByeMessage() {
        val h = EngineHarness()
        h.transport.prepareResult = false
        h.connect()
        h.authenticate()
        assertEquals(-103, h.listener.errors.last().first)
        assertEquals("WebRTC 初始化失败", h.listener.errors.last().second)
        val bye = MiniJson.parseObjectOrNull(h.ws.sentTexts.last())!!
        assertEquals("bye_message", bye["type"])
        assertEquals("app_suspended", (bye["data"] as Map<*, *>)["reason"])
        assertEquals(SessionState.RECONNECTING, h.engine.sessionState)
        // 0.3s 后关闭 WS 与 PC
        assertFalse(h.ws.closed)
        assertEquals(0, h.transport.closedPcCount)
        h.scheduler.advance(299)
        assertFalse(h.ws.closed)
        h.scheduler.advance(1)
        assertTrue(h.ws.closed)
        assertEquals(1, h.transport.closedPcCount)
        assertEquals("Reconnecting in 2s", h.listener.states.last().second)
    }

    // =========================================================================
    // 心跳 / 看门狗 / 优雅断连
    // =========================================================================

    @Test
    fun heartbeatEvery2sAndWatchdog12s() {
        val h = EngineHarness()
        h.connectAndHello()
        assertEquals(29, h.transport.dcSent.size)

        h.scheduler.advance(1999)
        assertEquals(29, h.transport.dcSent.size)
        h.scheduler.advance(1) // t=2000 心跳请求 #1
        assertEquals(30, h.transport.dcSent.size)
        assertArrayEquals(ProtobufCodec.encodeHeartbeatRequest(30), h.transport.dcSent.last())
        assertEquals(11, parseOutbound(h.transport.dcSent.last()).field)

        // 相机发 HeartbeatRequest → 立即回 HeartbeatResponse（携带 sub_msg_id = 请求 message_id）并刷新 lastRx
        h.transport.transportListener!!.onDataChannelData(
            ServerPb.controllerMessage(42, null, SubKind.HEARTBEAT_REQUEST, ByteArray(0))
        )
        assertEquals(31, h.transport.dcSent.size)
        assertArrayEquals(ProtobufCodec.encodeHeartbeatResponse(31, 42), h.transport.dcSent.last())

        // 之后 12s 无其它收包：t=14000 仍在 CONNECTED（证明 lastRx 被 HeartbeatRequest 刷新）
        h.scheduler.advance(12_000)
        assertEquals(SessionState.CONNECTED, h.engine.sessionState)
        assertLastHeartbeat(h)

        // t=16000 看门狗触发（now - lastRx = 14000 > 12000）：DisconnectEvent → 150ms 关 DC → 100ms 关 PC
        h.scheduler.advance(2_000)
        assertEquals(SessionState.RECONNECTING, h.engine.sessionState)
        assertEquals("Reconnecting in 2s", h.listener.states.last().second)
        assertTrue(h.ws.closed)
        assertLastDisconnectEvent(h)
        assertEquals(0, h.transport.closedDcCount)
        h.scheduler.advance(149)
        assertEquals(0, h.transport.closedDcCount)
        h.scheduler.advance(1)
        assertEquals(1, h.transport.closedDcCount)
        assertEquals(0, h.transport.closedPcCount)
        h.scheduler.advance(99)
        assertEquals(0, h.transport.closedPcCount)
        h.scheduler.advance(1)
        assertEquals(1, h.transport.closedPcCount)
        // 2s 后重连新 socket
        assertEquals(1, h.sockets.size)
        h.scheduler.advance(1_749)
        assertEquals(1, h.sockets.size)
        h.scheduler.advance(1)
        assertEquals(2, h.sockets.size)
    }

    @Test
    fun cleanDisconnectSendsDisconnectEventThenStagedClose() {
        val h = EngineHarness()
        h.connectAndHello()
        h.engine.disconnect(clean = true)

        assertEquals(30, h.transport.dcSent.size)
        assertArrayEquals(ProtobufCodec.encodeDisconnectEvent(30), h.transport.dcSent.last())
        assertTrue(h.ws.closed)
        assertEquals(SessionState.DISCONNECTED, h.engine.sessionState)
        assertNull(h.listener.states.last().second)
        assertEquals(0, h.transport.closedDcCount)
        h.scheduler.advance(149)
        assertEquals(0, h.transport.closedDcCount)
        h.scheduler.advance(1)
        assertEquals(1, h.transport.closedDcCount)
        assertEquals(0, h.transport.closedPcCount)
        h.scheduler.advance(99)
        assertEquals(0, h.transport.closedPcCount)
        h.scheduler.advance(1)
        assertEquals(1, h.transport.closedPcCount)
        // 不会自动重连
        h.scheduler.advance(60_000)
        assertEquals(1, h.sockets.size)
        assertEquals(SessionState.DISCONNECTED, h.engine.sessionState)
    }

    @Test
    fun abruptDisconnectUsesReconnectPolicyAndSkipsDisconnectEvent() {
        val h = EngineHarness()
        h.connectAndHello()
        h.transport.transportListener!!.onDataChannelClosed()
        assertEquals(29, h.transport.dcSent.size) // 非 clean：不发 DisconnectEvent
        assertTrue(h.ws.closed)
        assertEquals(SessionState.RECONNECTING, h.engine.sessionState)
        assertEquals("Reconnecting in 2s", h.listener.states.last().second)
        h.scheduler.advance(150)
        assertEquals(1, h.transport.closedDcCount)
        h.scheduler.advance(100)
        assertEquals(1, h.transport.closedPcCount)
        h.scheduler.advance(1_750)
        assertEquals(2, h.sockets.size)

        // autoReconnect=false → 直接 DISCONNECTED
        val h2 = EngineHarness()
        h2.engine.autoReconnect = false
        h2.connectAndHello()
        h2.transport.transportListener!!.onDataChannelClosed()
        assertEquals(SessionState.DISCONNECTED, h2.engine.sessionState)
        h2.scheduler.advance(60_000)
        assertEquals(1, h2.sockets.size)

        // disconnect(clean=false) 同样不发 DisconnectEvent
        val h3 = EngineHarness()
        h3.connectAndHello()
        h3.engine.disconnect(clean = false)
        assertEquals(29, h3.transport.dcSent.size)
        assertEquals(SessionState.DISCONNECTED, h3.engine.sessionState)
    }

    @Test
    fun disconnectBeforeDataChannelSendsByeMessageThenClosesAfter300ms() {
        val h = EngineHarness()
        h.connect()
        h.authenticate() // WS 已认证，DC 未建立
        h.engine.disconnect(clean = true)
        val bye = MiniJson.parseObjectOrNull(h.ws.sentTexts.last())!!
        assertEquals("bye_message", bye["type"])
        assertEquals("app_suspended", (bye["data"] as Map<*, *>)["reason"])
        assertEquals(SessionState.DISCONNECTED, h.engine.sessionState)
        assertFalse(h.ws.closed)
        assertEquals(0, h.transport.closedPcCount)
        h.scheduler.advance(299)
        assertFalse(h.ws.closed)
        h.scheduler.advance(1)
        assertTrue(h.ws.closed)
        assertEquals(1, h.transport.closedPcCount)
        assertEquals(0, h.transport.closedDcCount)
    }

    @Test
    fun transportStateAndDcClosedCallbacks() {
        val h = EngineHarness()
        h.connectAndHello()
        h.transport.transportListener!!.onTransportStateChanged("DISCONNECTED")
        assertEquals(SessionState.CONNECTED, h.engine.sessionState) // 对齐 iPad：disconnected 不触发拆除
        h.transport.transportListener!!.onTransportStateChanged("FAILED")
        assertEquals(SessionState.RECONNECTING, h.engine.sessionState)

        // 认证后、DC 前收到 failed → bye_message 路径
        val h2 = EngineHarness()
        h2.connect()
        h2.authenticate()
        h2.transport.transportListener!!.onTransportStateChanged("closed")
        assertEquals(SessionState.RECONNECTING, h2.engine.sessionState)
        assertEquals("bye_message", MiniJson.parseObjectOrNull(h2.ws.sentTexts.last())!!["type"])
        // DC 已关后再次回调忽略
        val statesBefore = h2.listener.states.size
        h2.transport.transportListener!!.onDataChannelClosed()
        assertEquals(statesBefore, h2.listener.states.size)
    }

    // =========================================================================
    // 预览
    // =========================================================================

    @Test
    fun startPreviewResolvesProfileAndCodecPreference() {
        val h = EngineHarness()
        h.connectAndHello(ServerPb.helloResponse(500, codecs = listOf(2))) // 仅 HEVC
        val base = h.transport.dcSent.size // 29

        h.engine.startPreview(0, 2)
        assertArrayEquals(ProtobufCodec.encodeStartPreview(30, PbCodec.H265_MAIN, 30, 1, 2), h.transport.dcSent.last())

        // 相机 60fps 时 AUTO_CAP30 仍封顶 30
        h.transport.transportListener!!.onDataChannelData(ServerPb.propChanged(501, PropId.CAM_FRAMERATE, ServerPb.framerate(60000, 1000)))
        h.engine.startPreview(0, 2)
        assertArrayEquals(ProtobufCodec.encodeStartPreview(31, PbCodec.H265_MAIN, 30, 1, 2), h.transport.dcSent.last())

        h.engine.previewProfile = PreviewProfile.FPS24
        h.engine.startPreview(0, 2)
        assertArrayEquals(ProtobufCodec.encodeStartPreview(32, PbCodec.H265_MAIN, 24, 1, 2), h.transport.dcSent.last())

        h.engine.previewProfile = PreviewProfile.FPS30
        h.engine.startPreview(0, 2)
        assertArrayEquals(ProtobufCodec.encodeStartPreview(33, PbCodec.H265_MAIN, 30, 1, 2), h.transport.dcSent.last())

        h.engine.previewProfile = PreviewProfile.FPS60
        h.engine.startPreview(0, 2)
        assertArrayEquals(ProtobufCodec.encodeStartPreview(34, PbCodec.H265_MAIN, 60, 1, 2), h.transport.dcSent.last())

        // 显式 fps 覆盖档位；audioChannels=0 回退 2
        h.engine.startPreview(48, 0)
        assertArrayEquals(ProtobufCodec.encodeStartPreview(35, PbCodec.H265_MAIN, 48, 1, 2), h.transport.dcSent.last())

        h.engine.startPreview(0, 1)
        assertArrayEquals(ProtobufCodec.encodeStartPreview(36, PbCodec.H265_MAIN, 60, 1, 1), h.transport.dcSent.last())
        assertEquals(7, h.transport.dcSent.size - base)

        // 相机宣告 H.264 → 优先 H.264
        val h2 = EngineHarness()
        h2.connectAndHello(ServerPb.helloResponse(500, codecs = listOf(2, 1), packed = false))
        h2.engine.startPreview(0, 2)
        assertArrayEquals(ProtobufCodec.encodeStartPreview(30, PbCodec.H264, 30, 1, 2), h2.transport.dcSent.last())
    }

    @Test
    fun applyPreviewProfileHappyPathWithStopResponseAndRecovery() {
        val h = EngineHarness()
        h.connectAndHello() // codecs [1,2] → 优先 H264
        h.enterPreviewing(777)
        assertEquals(SessionState.PREVIEWING, h.engine.sessionState)
        val baseCount = h.transport.dcSent.size

        h.engine.applyPreviewProfile(PreviewProfile.FPS60)
        assertTrue(h.engine.isSwitchingPreviewProfile)
        assertEquals(PreviewProfile.FPS60, h.engine.previewProfile)
        assertEquals(listOf(PreviewProfile.FPS60), h.listener.switchBegan)
        assertTrue(h.transport.calls.contains("prepareReneg"))
        assertEquals(baseCount + 1, h.transport.dcSent.size)
        assertArrayEquals(ProtobufCodec.encodeStopPreview(30), h.transport.dcSent.last())

        // 相同 pending 档位重复调用忽略
        h.engine.applyPreviewProfile(PreviewProfile.FPS60)
        assertEquals(baseCount + 1, h.transport.dcSent.size)

        h.scheduler.advance(100)
        // StopPreviewResponse → 120ms 后 StartPreview
        h.transport.transportListener!!.onDataChannelData(ServerPb.statusResp(501, SubKind.STOP_PREVIEW_RESPONSE, 0))
        h.scheduler.advance(119)
        assertEquals(baseCount + 1, h.transport.dcSent.size)
        h.scheduler.advance(1)
        assertEquals(baseCount + 2, h.transport.dcSent.size)
        assertArrayEquals(ProtobufCodec.encodeStartPreview(31, PbCodec.H264, 60, 1, 2), h.transport.dcSent.last())

        // 重复的 StopPreviewResponse 不得再次触发 StartPreview
        h.transport.transportListener!!.onDataChannelData(ServerPb.statusResp(502, SubKind.STOP_PREVIEW_RESPONSE, 0))
        h.scheduler.advance(1_000)
        assertEquals(baseCount + 2, h.transport.dcSent.size)

        // 只有首帧恢复才判定成功
        h.engine.notifyPreviewStreamRecovered()
        assertFalse(h.engine.isSwitchingPreviewProfile)
        assertEquals(listOf(Triple(PreviewProfile.FPS60, true, null)), h.listener.switchCompleted)

        // 旧看门狗/兜底定时器均已失效
        h.scheduler.advance(10_000)
        assertEquals(1, h.listener.switchCompleted.size)
        assertEquals(1, h.listener.switchBegan.size)
    }

    @Test
    fun applyPreviewProfileFallsBackAfter450msWhenStopResponseMissing() {
        val h = EngineHarness()
        h.connectAndHello()
        h.enterPreviewing(777)
        val baseCount = h.transport.dcSent.size

        h.engine.applyPreviewProfile(PreviewProfile.FPS24)
        assertArrayEquals(ProtobufCodec.encodeStopPreview(30), h.transport.dcSent.last())

        h.scheduler.advance(449)
        assertEquals(baseCount + 1, h.transport.dcSent.size)
        h.scheduler.advance(1)
        assertEquals(baseCount + 2, h.transport.dcSent.size)
        assertArrayEquals(ProtobufCodec.encodeStartPreview(31, PbCodec.H264, 24, 1, 2), h.transport.dcSent.last())

        // 迟到的 StopPreviewResponse 被忽略
        h.transport.transportListener!!.onDataChannelData(ServerPb.statusResp(503, SubKind.STOP_PREVIEW_RESPONSE, 0))
        h.scheduler.advance(500)
        assertEquals(baseCount + 2, h.transport.dcSent.size)

        h.engine.notifyPreviewStreamRecovered()
        assertEquals(listOf(Triple(PreviewProfile.FPS24, true, null)), h.listener.switchCompleted)
    }

    @Test
    fun previewSwitchFailureRollsBackAndRollbackRecoveryDoesNotReportSuccess() {
        val h = EngineHarness()
        h.connectAndHello()
        h.enterPreviewing(777)
        val baseCount = h.transport.dcSent.size

        h.engine.applyPreviewProfile(PreviewProfile.FPS60)
        assertArrayEquals(ProtobufCodec.encodeStopPreview(30), h.transport.dcSent.last())
        val prepareCallsBefore = h.transport.calls.count { it == "prepareReneg" }

        // 相机拒绝 StartPreview（status 2）→ 自动回滚到 AUTO_CAP30
        h.transport.transportListener!!.onDataChannelData(ServerPb.statusResp(504, SubKind.START_PREVIEW_RESPONSE, 2))
        assertEquals(PreviewProfile.AUTO_CAP30, h.engine.previewProfile)
        assertTrue(h.engine.isSwitchingPreviewProfile)
        assertEquals(
            listOf(Triple(PreviewProfile.AUTO_CAP30, false, "相机拒绝该监看帧率，已恢复上一档位")),
            h.listener.switchCompleted,
        )
        assertEquals(prepareCallsBefore + 1, h.transport.calls.count { it == "prepareReneg" })
        assertArrayEquals(ProtobufCodec.encodeStopPreview(31), h.transport.dcSent.last())

        // 回滚流程：StopPreviewResponse → 120ms → StartPreview(AUTO→30fps)
        h.transport.transportListener!!.onDataChannelData(ServerPb.statusResp(505, SubKind.STOP_PREVIEW_RESPONSE, 0))
        h.scheduler.advance(120)
        assertArrayEquals(ProtobufCodec.encodeStartPreview(32, PbCodec.H264, 30, 1, 2), h.transport.dcSent.last())

        // 回滚态恢复：只清标志，不额外回调 success
        h.engine.notifyPreviewStreamRecovered()
        assertFalse(h.engine.isSwitchingPreviewProfile)
        assertEquals(1, h.listener.switchCompleted.size)
        h.scheduler.advance(6_000)
        assertEquals(1, h.listener.switchCompleted.size)
    }

    @Test
    fun previewSwitch45sWatchdogRollsBackThenReportsSecondTimeout() {
        val h = EngineHarness()
        h.connectAndHello()
        h.enterPreviewing(777)

        h.engine.applyPreviewProfile(PreviewProfile.FPS30)
        assertLastStopPreview(h)
        h.transport.transportListener!!.onDataChannelData(ServerPb.statusResp(506, SubKind.STOP_PREVIEW_RESPONSE, 0))
        h.scheduler.advance(120)
        assertLastStartPreview(h, PbCodec.H264, 30, 2)

        // 无首帧恢复：4.5s 到期自动回滚
        h.scheduler.advance(4_500 - 120)
        assertEquals(PreviewProfile.AUTO_CAP30, h.engine.previewProfile)
        assertTrue(h.engine.isSwitchingPreviewProfile)
        assertEquals(
            listOf(Triple(PreviewProfile.AUTO_CAP30, false, "切换监看帧率超时，已自动回退至上一档位")),
            h.listener.switchCompleted,
        )
        assertLastStopPreview(h)
        val prepareCount = h.transport.calls.count { it == "prepareReneg" }

        // 回滚重协商
        h.transport.transportListener!!.onDataChannelData(ServerPb.statusResp(507, SubKind.STOP_PREVIEW_RESPONSE, 0))
        h.scheduler.advance(120)
        assertLastStartPreview(h, PbCodec.H264, 30, 2)
        assertEquals(2, prepareCount) // 首次切换 + 回滚各准备一次重协商
        assertEquals(prepareCount, h.transport.calls.count { it == "prepareReneg" })

        // 回滚后仍超时：不清其它状态，回调失败
        h.scheduler.advance(4_500)
        assertFalse(h.engine.isSwitchingPreviewProfile)
        assertEquals(2, h.listener.switchCompleted.size)
        assertEquals(
            Triple(PreviewProfile.AUTO_CAP30, false, "监看流恢复超时，请检查网络连接"),
            h.listener.switchCompleted[1],
        )
        h.scheduler.advance(10_000)
        assertEquals(2, h.listener.switchCompleted.size)
    }

    // =========================================================================
    // 写属性回读 / 失败回滚
    // =========================================================================

    @Test
    fun writePropertySuccessFailureAndReadbackSemantics() {
        val h = EngineHarness()
        h.connectAndHello()
        val tl = h.transport.transportListener!!
        assertEquals(29, h.transport.dcSent.size)

        // 写成功（带属性回值）→ 应用状态、不追加回读
        h.engine.setIso(800, false)
        assertEquals(30, h.transport.dcSent.size)
        assertArrayEquals(ProtobufCodec.encodeWriteIso(30, false, 800), h.transport.dcSent.last())
        tl.onDataChannelData(
            ServerPb.writeResp(600, 30, 0, ServerPb.propBytes(PropId.CAM_SENSIBILITY, ServerPb.iso(2, 800)))
        )
        assertEquals(800, h.engine.cameraState.iso)
        assertEquals(PropId.CAM_SENSIBILITY, h.listener.cameraUpdates.last().second)
        assertEquals(30, h.transport.dcSent.size)
        assertTrue(h.listener.writeFailures.isEmpty())

        // status 1 视为成功；无属性 → 回读同一属性
        h.engine.setIso(400, false)
        assertArrayEquals(ProtobufCodec.encodeWriteIso(31, false, 400), h.transport.dcSent.last())
        tl.onDataChannelData(ServerPb.writeResp(601, 31, 1, null))
        assertEquals(32, h.transport.dcSent.size)
        assertArrayEquals(ProtobufCodec.encodeReadProperty(32, PropId.CAM_SENSIBILITY), h.transport.dcSent.last())

        // 失败 status 3 无属性 → 回读 + 中文原因
        h.engine.setTint(10, false)
        assertArrayEquals(ProtobufCodec.encodeWriteTint(33, false, 10), h.transport.dcSent.last())
        tl.onDataChannelData(ServerPb.writeResp(602, 33, 3, null))
        assertArrayEquals(ProtobufCodec.encodeReadProperty(34, PropId.CAM_TINT), h.transport.dcSent.last())
        assertEquals(
            Triple(PropId.CAM_TINT, 3, "当前模式下该参数为只读，无法修改"),
            h.listener.writeFailures.last(),
        )

        // 失败 status 4 带属性 → 直接应用相机回报值并回调，不追加回读
        h.engine.setTint(10, false)
        assertArrayEquals(ProtobufCodec.encodeWriteTint(35, false, 10), h.transport.dcSent.last())
        val countBefore = h.transport.dcSent.size
        tl.onDataChannelData(
            ServerPb.writeResp(603, 35, 4, ServerPb.propBytes(PropId.CAM_TINT, tintValue(2, 0)))
        )
        assertEquals(0, h.engine.cameraState.tint)
        assertEquals(countBefore, h.transport.dcSent.size)
        assertEquals(
            Triple(PropId.CAM_TINT, 4, "参数修改存在告警，已回读相机状态"),
            h.listener.writeFailures.last(),
        )

        // controller_message_id 不匹配 → 按 pending FIFO 顺序取最先写入的属性
        h.engine.setIso(200, false) // msg 36 → CAM_SENSIBILITY
        h.engine.setTint(5, false) // msg 37 → CAM_TINT
        tl.onDataChannelData(ServerPb.writeResp(604, 999, 2, null))
        assertArrayEquals(ProtobufCodec.encodeReadProperty(38, PropId.CAM_SENSIBILITY), h.transport.dcSent.last())
        assertEquals(
            Triple(PropId.CAM_SENSIBILITY, 2, "参数值超出范围或当前镜头不支持，已恢复真实值"),
            h.listener.writeFailures.last(),
        )
        // controller_message_id=0 → 跳过 msgId 映射，继续 FIFO → CAM_TINT
        tl.onDataChannelData(ServerPb.writeResp(605, 0, 5, null))
        assertArrayEquals(ProtobufCodec.encodeReadProperty(39, PropId.CAM_TINT), h.transport.dcSent.last())
        assertEquals(Triple(PropId.CAM_TINT, 5, "该修改需要在相机端确认"), h.listener.writeFailures.last())

        // 默认原因（其它状态码）
        h.engine.setTorchEnabled(true, 50) // msg 40
        assertArrayEquals(ProtobufCodec.encodeWriteLight(40, true, 50), h.transport.dcSent.last())
        tl.onDataChannelData(ServerPb.writeResp(606, 40, 9, null))
        assertArrayEquals(ProtobufCodec.encodeReadProperty(41, PropId.CAM_LIGHT), h.transport.dcSent.last())
        assertEquals(
            Triple(PropId.CAM_LIGHT, 9, "相机拒绝修改参数，已恢复真实值"),
            h.listener.writeFailures.last(),
        )
    }

    @Test
    fun recordingCommandsInFlightGuardAndFailureReasons() {
        val h = EngineHarness()
        h.connectAndHello()
        val tl = h.transport.transportListener!!
        assertEquals(29, h.transport.dcSent.size)

        h.engine.startRecording(true)
        assertEquals(30, h.transport.dcSent.size)
        assertLastStartRecording(h, true)
        // 5s 在途保护：期间 stop/pause/start 全部忽略
        h.engine.stopRecording()
        h.engine.pauseRecording()
        h.engine.startRecording(false)
        assertEquals(30, h.transport.dcSent.size)

        h.scheduler.advance(4_999) // 期间心跳 2 次（t=2000/4000）
        assertEquals(32, h.transport.dcSent.size)
        assertLastHeartbeat(h)
        h.scheduler.advance(1) // t=5000 在途保护到期 → 回读 RECORDING_STATE
        assertLastReadProperty(h, PropId.RECORDING_STATE)

        // 停止录制响应 status 0：不报错，但始终回读 RECORDING_STATE
        h.engine.stopRecording()
        assertLastStopRecording(h)
        tl.onDataChannelData(ServerPb.statusResp(700, SubKind.STOP_RECORDING_RESPONSE, 0))
        assertTrue(h.listener.recordingFailures.isEmpty())
        assertLastReadProperty(h, PropId.RECORDING_STATE)

        // 开始录制失败 status 3（存储已满）
        h.engine.startRecording(false)
        assertLastStartRecording(h, false)
        tl.onDataChannelData(ServerPb.statusResp(701, SubKind.START_RECORDING_RESPONSE, 3))
        assertEquals(Triple(true, 3, "相机存储空间已满，无法开始录制"), h.listener.recordingFailures.last())
        assertLastReadProperty(h, PropId.RECORDING_STATE)

        // 开始录制失败 status 2（通用）
        h.engine.startRecording(true)
        assertLastStartRecording(h, true)
        tl.onDataChannelData(ServerPb.statusResp(702, SubKind.START_RECORDING_RESPONSE, 2))
        assertEquals(Triple(true, 2, "开始录制失败"), h.listener.recordingFailures.last())
        assertLastReadProperty(h, PropId.RECORDING_STATE)

        // 暂停响应 status 1 视为成功；status 2 报「停止录制失败」
        h.engine.pauseRecording()
        assertLastPauseRecording(h)
        tl.onDataChannelData(ServerPb.statusResp(703, SubKind.PAUSE_RECORDING_RESPONSE, 1))
        assertEquals(2, h.listener.recordingFailures.size)
        assertLastReadProperty(h, PropId.RECORDING_STATE)
        h.engine.pauseRecording()
        assertLastPauseRecording(h)
        tl.onDataChannelData(ServerPb.statusResp(704, SubKind.PAUSE_RECORDING_RESPONSE, 2))
        assertEquals(Triple(false, 2, "停止录制失败"), h.listener.recordingFailures.last())
        assertLastReadProperty(h, PropId.RECORDING_STATE)

        // 相机回报录制中 → startRecording 忽略
        tl.onDataChannelData(ServerPb.propChanged(705, PropId.RECORDING_STATE, ServerPb.recordingState(true)))
        assertTrue(h.engine.cameraState.isRecording)
        val countBefore = h.transport.dcSent.size
        h.engine.startRecording(true)
        assertEquals(countBefore, h.transport.dcSent.size)
    }

    @Test
    fun frameRateLockedDuringRecordingReportsStatus3WithoutSending() {
        val h = EngineHarness()
        h.connectAndHello()
        val tl = h.transport.transportListener!!

        h.engine.setFrameRate(25, 1)
        assertArrayEquals(ProtobufCodec.encodeWriteFramerate(30, 25, 1), h.transport.dcSent.last())

        tl.onDataChannelData(ServerPb.propChanged(600, PropId.RECORDING_STATE, ServerPb.recordingState(true)))
        val countBefore = h.transport.dcSent.size
        h.engine.setFrameRate(30000, 1001)
        assertEquals(countBefore, h.transport.dcSent.size)
        assertEquals(
            Triple(PropId.CAM_FRAMERATE, 3, "录制过程中无法修改拍摄帧率"),
            h.listener.writeFailures.last(),
        )

        tl.onDataChannelData(ServerPb.propChanged(601, PropId.RECORDING_STATE, ServerPb.recordingState(false)))
        h.engine.setFrameRate(30000, 1001)
        assertArrayEquals(ProtobufCodec.encodeWriteFramerate(31, 30000, 1001), h.transport.dcSent.last())
    }

    // =========================================================================
    // 控制编码全覆盖
    // =========================================================================

    @Test
    fun controlCommandsEncodeExactlyLikeIPad() {
        val h = EngineHarness()
        h.connectAndHello()
        val tl = h.transport.transportListener!!
        var expectId = 30L

        fun check(expected: ByteArray) {
            assertArrayEquals("msgId=$expectId", expected, h.transport.dcSent.last())
            expectId++
        }

        // POI：点按对焦 = SINGLE_SHOT_AF；长按单次点测 = SINGLE_SHOT_AE_AF；锁定 = LOCK_AE_AF
        h.engine.tapFocus(0.25f, 0.5f)
        check(ProtobufCodec.encodeWritePoi(expectId, PoiType.SINGLE_SHOT_AF, 0.25f, 0.5f))
        h.engine.singleShotAeAf(0.3f, 0.6f)
        check(ProtobufCodec.encodeWritePoi(expectId, PoiType.SINGLE_SHOT_AE_AF, 0.3f, 0.6f))
        h.engine.lockExposureAndFocus(0.5f, 0.5f)
        check(ProtobufCodec.encodeWritePoi(expectId, PoiType.LOCK_AE_AF, 0.5f, 0.5f))
        assertTrue(h.engine.cameraState.aeAfLocked)
        h.engine.unlockFocusAndExposure()
        check(ProtobufCodec.encodeWriteFocus(expectId, isAuto = true, focusValue = 0.0f, isLocked = false))
        assertFalse(h.engine.cameraState.aeAfLocked)

        // 快门显示模式仅本地切换并通知
        val updateCountBefore = h.listener.cameraUpdates.size
        h.engine.setShutterDisplayMode(ShutterDisplayMode.ANGLE)
        assertTrue(h.engine.cameraState.shutterIsAngle)
        assertEquals(updateCountBefore + 1, h.listener.cameraUpdates.size)
        assertEquals(PropId.CAM_SHUTTER, h.listener.cameraUpdates.last().second)

        // 角度 → 等效快门分母（使用实际拍摄 FPS 30）
        h.engine.setShutterAngle(180f, false)
        check(ProtobufCodec.encodeWriteShutterSpeed(expectId, isAuto = false, den = 60))
        h.engine.setShutterAngle(180f, true)
        check(ProtobufCodec.encodeWriteShutterSpeed(expectId, isAuto = true, den = 0))
        h.engine.setShutterSpeedDenominator(48, false)
        check(ProtobufCodec.encodeWriteShutterSpeed(expectId, isAuto = false, den = 48))
        h.engine.setIso(800, false)
        check(ProtobufCodec.encodeWriteIso(expectId, false, 800))
        h.engine.setIso(0, true)
        check(ProtobufCodec.encodeWriteIso(expectId, true, 0))
        h.engine.setExposureCompensation(1.5f)
        check(ProtobufCodec.encodeWriteExposureComp(expectId, 1.5f))
        h.engine.setWhiteBalanceKelvin(5600, false)
        check(ProtobufCodec.encodeWriteWhiteBalance(expectId, false, 5600))
        h.engine.setTint(-12, false)
        check(ProtobufCodec.encodeWriteTint(expectId, false, -12))

        // Focus：写值保留当前锁状态；写锁保留当前 auto/value
        h.engine.setFocusValue(0.5f, false)
        check(ProtobufCodec.encodeWriteFocus(expectId, false, 0.5f, false))
        tl.onDataChannelData(ServerPb.propChanged(610, PropId.CAM_FOCUS, ServerPb.focus(auto = false, value = 0.4f, locked = true)))
        h.engine.setFocusLocked(false)
        check(ProtobufCodec.encodeWriteFocus(expectId, false, 0.4f, false))

        h.engine.setStabilizationLevel(2)
        check(ProtobufCodec.encodeWriteStabilization(expectId, 2))
        h.engine.setTorchEnabled(true, 75)
        check(ProtobufCodec.encodeWriteLight(expectId, true, 75))
        h.engine.setLutName("Film.cube", true, false)
        check(ProtobufCodec.encodeWriteLut(expectId, "Film.cube", true, false))
        h.engine.setLutName(null, false, false)
        check(ProtobufCodec.encodeWriteLut(expectId, "", false, false))
        h.engine.setFrameRate(30000, 1001)
        check(ProtobufCodec.encodeWriteFramerate(expectId, 30000, 1001))
        h.engine.identifyCamera()
        check(ProtobufCodec.encodeIdentify(expectId))

        assertEquals(expectId - 30, h.transport.dcSent.size - 29L)
    }

    @Test
    fun zoomWritesFlowThroughEngineAndSuppressPostSwitchErrorToast() {
        val h = EngineHarness()
        h.connectAndHello()
        val tl = h.transport.transportListener!!

        // 相机回报镜头列表与当前状态
        val cams = ServerPb.availableCams(
            listOf(
                ServerPb.CamSpec("Lens13mm", 1, 13, 0.5f, 0.5f, 1.0f),
                ServerPb.CamSpec("Lens24mm", 2, 26, 1.0f, 1.0f, 15.0f),
            )
        )
        tl.onDataChannelData(ServerPb.propChanged(700, PropId.AVAILABLE_CAMS, cams))
        tl.onDataChannelData(ServerPb.propChanged(701, PropId.ACTIVE_CAM, ServerPb.activeCam("Lens13mm")))
        tl.onDataChannelData(ServerPb.propChanged(702, PropId.CAM_ZOOM, ServerPb.zoom(0.5f)))
        assertEquals(2, h.engine.cameraState.availableLenses.size)
        assertEquals(0.5f, h.engine.cameraState.zoomFactor)
        val zoomBefore = h.listener.zoomStates.size

        // 1.0x 跨镜头：只发 ACTIVE_CAM（不夹带 CAM_ZOOM）
        h.engine.jumpToGlobalZoom(1.0f)
        assertArrayEquals(ProtobufCodec.encodeWriteActiveCam(30, "Lens24mm", false), h.transport.dcSent.last())
        assertFalse(h.engine.zoomState.isLensLocked)
        assertTrue(h.listener.zoomStates.size > zoomBefore)

        // 写成功且响应不带属性 → 回读 ACTIVE_CAM；等 160ms settle 后目标=光变基点 → 跳过 CAM_ZOOM
        tl.onDataChannelData(ServerPb.writeResp(710, 30, 0, null))
        assertLastReadProperty(h, PropId.ACTIVE_CAM)
        val afterAck = h.transport.dcSent.size
        h.scheduler.advance(160)
        assertEquals("目标等于 24mm 光变基点，不应发 CAM_ZOOM", afterAck, h.transport.dcSent.size)
        assertEquals("Lens24mm", h.engine.cameraState.activeCameraId)

        // 交互拖到 1.25x（同镜头）→ CAM_ZOOM ×1；写失败在切镜 0.65s 窗口内 → 静默重试且不报错
        h.engine.beginZoomInteraction()
        h.engine.updateTargetGlobalZoom(1.25f)
        assertArrayEquals(ProtobufCodec.encodeWriteZoom(32, 1.25f), h.transport.dcSent.last())
        tl.onDataChannelData(ServerPb.writeResp(711, 32, 2, null))
        assertTrue("首次瞬态失败应静默重试", h.listener.writeFailures.isEmpty())
        val countAfterSilentFail = h.transport.dcSent.size
        h.scheduler.advance(119)
        assertEquals(countAfterSilentFail, h.transport.dcSent.size)
        h.scheduler.advance(1)
        assertArrayEquals(ProtobufCodec.encodeWriteZoom(33, 1.25f), h.transport.dcSent.last())

        // 第二次失败不再静默：回读 CAM_ZOOM 并报错
        tl.onDataChannelData(ServerPb.writeResp(712, 33, 2, null))
        assertArrayEquals(ProtobufCodec.encodeReadProperty(34, PropId.CAM_ZOOM), h.transport.dcSent.last())
        assertEquals(
            Triple(PropId.CAM_ZOOM, 2, "参数值超出范围或当前镜头不支持，已恢复真实值"),
            h.listener.writeFailures.last(),
        )

        // 松手：立即提交最终目标 + 280ms 后轻量回读（ACTIVE_CAM / CAM_ZOOM / CAM_APERTURE）
        h.engine.endZoomInteraction(1.5f)
        assertArrayEquals(ProtobufCodec.encodeWriteZoom(35, 1.5f), h.transport.dcSent.last())
        val beforeCalibrate = h.transport.dcSent.size
        h.scheduler.advance(279)
        assertEquals(beforeCalibrate, h.transport.dcSent.size)
        h.scheduler.advance(1)
        assertEquals(beforeCalibrate + 3, h.transport.dcSent.size)
        assertArrayEquals(ProtobufCodec.encodeReadProperty(36, PropId.ACTIVE_CAM), h.transport.dcSent[beforeCalibrate])
        assertArrayEquals(ProtobufCodec.encodeReadProperty(37, PropId.CAM_ZOOM), h.transport.dcSent[beforeCalibrate + 1])
        assertArrayEquals(ProtobufCodec.encodeReadProperty(38, PropId.CAM_APERTURE), h.transport.dcSent[beforeCalibrate + 2])

        // 锁镜后连续变焦钳制到当前镜头范围（24mm 的 1.0x..15x）
        val countBeforeLock = h.transport.dcSent.size
        h.engine.selectPhysicalLens("Lens24mm", lockLens = true)
        assertTrue(h.engine.zoomState.isLensLocked)
        assertEquals("已在目标镜头且处于基点，不应产生任何写入", countBeforeLock, h.transport.dcSent.size)
        h.engine.beginZoomInteraction()
        h.engine.updateTargetGlobalZoom(0.5f)
        assertEquals(1.0f, h.engine.zoomState.userTargetGlobalZoom)
        assertArrayEquals(ProtobufCodec.encodeWriteZoom(39, 1.0f), h.transport.dcSent.last())
        assertEquals(countBeforeLock + 1, h.transport.dcSent.size)
        assertEquals("锁镜期间不得发出 ACTIVE_CAM 切镜", "Lens24mm", h.engine.cameraState.activeCameraId)
    }

    // =========================================================================
    // 诊断计数
    // =========================================================================

    @Test
    fun diagSnapshotCountersAndEvents() {
        val h = EngineHarness(diagEnabled = true)
        h.connectAndHello()
        val tl = h.transport.transportListener!!

        var snap = h.engine.consumeDiagSnapshot()
        assertEquals(1L, snap.totalMessages) // HelloResponse
        assertEquals(0L, snap.readPropResp)

        tl.onDataChannelData(ServerPb.readPropResp(600, PropId.BATTERY, ServerPb.battery(0.5f)))
        snap = h.engine.consumeDiagSnapshot()
        assertEquals(1L, snap.totalMessages)
        assertEquals(1L, snap.readPropResp)
        assertEquals(1L, snap.otherPropMsgs)
        assertEquals(1L, snap.propertyHistogram[PropId.BATTERY])

        tl.onDataChannelData(ServerPb.propChanged(601, PropId.RECORDING_STATE, ServerPb.recordingState(true)))
        tl.onDataChannelData(ServerPb.propChanged(602, PropId.RECORDING_FORMAT, recordingFormat(1920, 1080)))
        tl.onDataChannelData(ServerPb.framesDropped(603, 123))
        snap = h.engine.consumeDiagSnapshot()
        assertEquals(3L, snap.totalMessages)
        assertEquals(2L, snap.propChanged)
        assertEquals(1L, snap.recordingStateMsgs)
        assertEquals(1L, snap.recordingFormatMsgs)
        assertEquals(1L, snap.framesDroppedEvents)
        assertEquals(123L, snap.lastFramesDropped)
        assertTrue(h.listener.diagEvents.contains("[DIAG_EVT] frames_dropped_event count=123"))
        assertEquals(1L, snap.propertyHistogram[PropId.RECORDING_STATE])
        assertEquals(1L, snap.propertyHistogram[PropId.RECORDING_FORMAT])

        val sdp = "v=0\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\n"
        tl.onDataChannelData(ServerPb.sdpRequest(604, sdp))
        snap = h.engine.consumeDiagSnapshot()
        assertEquals(1L, snap.sdpRequests)
        assertTrue(h.listener.diagEvents.contains("[DIAG_EVT] dc_sdp_request msgid=604 len=${sdp.toByteArray().size}"))
        assertEquals(SessionState.PREVIEWING, h.engine.sessionState)

        // WS sdp_offer 诊断事件
        h.ws.serverSendText(jsonMsg("sdp_offer", linkedMapOf("value" to "v=0\r\n")))
        assertTrue(h.listener.diagEvents.any { it == "[DIAG_EVT] ws_sdp_offer len=5" })

        // 消费后清零
        snap = h.engine.consumeDiagSnapshot()
        assertEquals(0L, snap.totalMessages)
        assertTrue(snap.propertyHistogram.all { it == 0L })
        // 直方图数组长度为 64 且每次返回副本
        assertEquals(64, snap.propertyHistogram.size)

        // diag 关闭时不统计
        val hOff = EngineHarness(diagEnabled = false)
        hOff.connectAndHello()
        hOff.transport.transportListener!!.onDataChannelData(ServerPb.framesDropped(700, 5))
        val offSnap = hOff.engine.consumeDiagSnapshot()
        assertEquals(0L, offSnap.totalMessages)
        assertEquals(0L, offSnap.framesDroppedEvents)
    }

    // =========================================================================
    // 释放
    // =========================================================================

    @Test
    fun releaseClosesSocketAndStopsTimers() {
        val h = EngineHarness()
        h.connectAndHello()
        h.engine.release()
        assertTrue(h.ws.closed)
        assertEquals(SessionState.IDLE, h.engine.sessionState)
        val countAfterRelease = h.transport.dcSent.size
        h.scheduler.advance(60_000)
        assertEquals(1, h.sockets.size)
        assertEquals(countAfterRelease, h.transport.dcSent.size)
    }

    @Test
    fun invalidJsonAndUnknownMessagesAreIgnored() {
        val h = EngineHarness()
        h.connect()
        h.ws.serverOpen()
        val sentBefore = h.ws.sentTexts.size
        h.ws.serverSendText("not json")
        h.ws.serverSendText("[]")
        h.ws.serverSendText(jsonMsg("unknown_type", linkedMapOf("x" to 1)))
        assertEquals(sentBefore, h.ws.sentTexts.size)
        assertEquals(SessionState.AUTHENTICATING, h.engine.sessionState)
    }
}
