package com.dsh.cinemonitor.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.ceil

/**
 * P1-14 / P1-7 协议层单测：动态范围校验、写合并节流、松手补发、精确响应匹配、
 * TTL 超时、WriteFailureInfo 与回滚（不改会话态）、快门角度写/回退。
 */
private fun EngineHarness.connectAndHello(resp: ByteArray = ServerPb.helloResponse(500)): ByteArray =
    completeDataChannelHello(resp)

class RemoteControllerParameterWriteTest {

    private fun focusRead(id: Long, value: Float): ByteArray {
        val b = ServerPb.Writer()
        b.len(1, ServerPb.propBytes(PropId.CAM_FOCUS, ServerPb.focus(false, value)))
        return ServerPb.controllerMessage(800, id, SubKind.READ_PROPERTY_RESPONSE, b.bytes())
    }

    @Test fun verifiedFocusReadReleasesOnlyNewestPosition() {
        val h = EngineHarness()
        h.connectAndHello()
        val tl = h.transport.transportListener!!
        h.engine.setFocusValue(.5f, false, false)
        val first = outboundMsgId(h.transport.dcSent.last())
        h.engine.setFocusValue(.6f, false, false)
        h.engine.setFocusValue(.75f, false, true)
        h.scheduler.advance(151)
        val check = outboundMsgId(h.transport.dcSent.last())
        assertArrayEquals(ProtobufCodec.encodeReadProperty(check, PropId.CAM_FOCUS), h.transport.dcSent.last())
        tl.onDataChannelData(focusRead(check + 1, .5f))
        assertEquals(check, outboundMsgId(h.transport.dcSent.last()))
        tl.onDataChannelData(focusRead(check, .5f))
        assertArrayEquals(ProtobufCodec.encodeWriteFocus(check + 1, false, .75f, false), h.transport.dcSent.last())
        tl.onDataChannelData(ServerPb.writeResp(801, first, 2, null))
        tl.onDataChannelData(ServerPb.writeResp(802, check + 1, 1, null))
        h.scheduler.advance(2100)
        assertTrue(h.listener.parameterWriteFailures.isEmpty())
    }

    @Test fun unconfirmedFocusStillFails() {
        val h = EngineHarness()
        h.connectAndHello()
        h.engine.setFocusValue(.5f, false, true)
        h.scheduler.advance(151)
        val check = outboundMsgId(h.transport.dcSent.last())
        h.transport.transportListener!!.onDataChannelData(focusRead(check, .47f))
        h.scheduler.advance(1900)
        assertEquals(WriteErrorCode.TIMEOUT, h.listener.parameterWriteFailures.single().errorCode)
    }

    private fun sensRange(min: Int, max: Int): ByteArray {
        val w = ServerPb.Writer(); w.i32(2, min); w.i32(3, max); return w.bytes()
    }

    private fun outboundMsgId(bytes: ByteArray): Long {
        var p = 0
        fun rv(): Long {
            var v = 0L; var shift = 0
            while (true) {
                val b = bytes[p++].toInt() and 0xFF
                v = v or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return v
                shift += 7
            }
        }
        assertEquals(1L, rv() ushr 3) // outer field 1
        val len = rv().toInt()
        val cmEnd = p + len
        var msgId = 0L
        while (p < cmEnd) {
            val t = rv(); val f = (t ushr 3).toInt(); val wt = (t and 7L).toInt()
            when {
                f == 1 && wt == 0 -> msgId = rv()
                wt == 2 -> { val l = rv().toInt(); p += l }
                wt == 0 -> rv()
                wt == 5 -> p += 4
                wt == 1 -> p += 8
                else -> error("bad wire type $wt")
            }
        }
        return msgId
    }

    private fun isWriteProperty(bytes: ByteArray): Boolean {
        var p = 0
        fun rv(): Long {
            var v = 0L; var shift = 0
            while (true) {
                val b = bytes[p++].toInt() and 0xFF
                v = v or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return v
                shift += 7
            }
        }
        assertEquals(1L, rv() ushr 3)
        val len = rv().toInt()
        val end = p + len
        while (p < end) {
            val t = rv(); val f = (t ushr 3).toInt(); val wt = (t and 7L).toInt()
            if (wt == 2) {
                if (f == 6) return true
                val l = rv().toInt(); p += l
            } else if (wt == 0) rv() else if (wt == 5) p += 4 else if (wt == 1) p += 8 else break
        }
        return false
    }

    private fun writeCount(h: EngineHarness): Int = h.transport.dcSent.count { isWriteProperty(it) }

    @Test
    fun isoRangeUnavailableRejectsManualWriteUntilRangeReceived() {
        val h = EngineHarness()
        h.connectAndHello()
        val tl = h.transport.transportListener!!
        assertEquals(40, h.transport.dcSent.size)
        assertFalse(h.engine.cameraState.isIsoRangeAvailable)

        // 未收到范围 27 → 显式拒绝 OUT_OF_RANGE，不发送任何写
        h.engine.setIso(800, false)
        assertEquals(40, h.transport.dcSent.size)
        assertEquals(1, h.listener.parameterWriteFailures.size)
        val info = h.listener.parameterWriteFailures.single()
        assertEquals(PropId.CAM_SENSIBILITY, info.propertyId)
        assertEquals("iso", info.paramKey)
        assertEquals(800.0, info.targetValue!!, 0.0)
        assertNull(info.rangeMin)
        assertNull(info.rangeMax)
        assertFalse(info.isAuto)
        assertEquals(WriteErrorCode.OUT_OF_RANGE, info.errorCode)
        assertEquals(-1, info.statusCode)
        assertEquals(1, h.listener.writeFailures.size)
        assertEquals(PropId.CAM_SENSIBILITY, h.listener.writeFailures.single().first)

        // AUTO 写不需要范围（只写 metering=AUTO）
        h.engine.setIso(0, true)
        assertEquals(41, h.transport.dcSent.size)
        assertArrayEquals(ProtobufCodec.encodeWriteIso(41, true, 0), h.transport.dcSent.last())
        tl.onDataChannelData(ServerPb.writeResp(500, 41, 1, ServerPb.propBytes(PropId.CAM_SENSIBILITY, ServerPb.iso(1, 800))))

        // 收到范围后手动写可用
        tl.onDataChannelData(ServerPb.propChanged(400, PropId.CAM_SENSIBILITY_RANGE, sensRange(50, 3200)))
        assertTrue(h.engine.cameraState.isIsoRangeAvailable)
        h.engine.setIso(800, false)
        assertEquals(42, h.transport.dcSent.size)
        assertArrayEquals(ProtobufCodec.encodeWriteIso(42, false, 800), h.transport.dcSent.last())
    }

    @Test
    fun isoOutOfRangeRejectedBeforeSendAndBoundariesAccepted() {
        val h = EngineHarness()
        h.connectAndHello()
        val tl = h.transport.transportListener!!
        tl.onDataChannelData(ServerPb.propChanged(400, PropId.CAM_SENSIBILITY_RANGE, sensRange(50, 3200)))
        val base = h.transport.dcSent.size

        h.engine.setIso(6400, false)
        h.engine.setIso(49, false)
        assertEquals("超界不发送", base, h.transport.dcSent.size)
        assertEquals(2, h.listener.parameterWriteFailures.size)
        val hi = h.listener.parameterWriteFailures[0]
        assertEquals("iso", hi.paramKey)
        assertEquals(6400.0, hi.targetValue!!, 0.0)
        assertEquals(50.0, hi.rangeMin!!, 0.0)
        assertEquals(3200.0, hi.rangeMax!!, 0.0)
        assertEquals(WriteErrorCode.OUT_OF_RANGE, hi.errorCode)
        assertEquals(-1, hi.statusCode)
        assertEquals(49.0, h.listener.parameterWriteFailures[1].targetValue!!, 0.0)

        // 边界值 50 / 3200 合法发送（final 立即发送；ACK 后继续）
        h.engine.setIso(50, false)
        assertArrayEquals(ProtobufCodec.encodeWriteIso(41, false, 50), h.transport.dcSent.last())
        tl.onDataChannelData(ServerPb.writeResp(500, 41, 1, ServerPb.propBytes(PropId.CAM_SENSIBILITY, ServerPb.iso(2, 50))))
        h.engine.setIso(3200, false)
        assertArrayEquals(ProtobufCodec.encodeWriteIso(42, false, 3200), h.transport.dcSent.last())
        assertEquals(2, h.listener.parameterWriteFailures.size)
    }

    @Test
    fun continuousDragCoalescesWithin66msThrottleAndFinalFlushSendsLastTarget() {
        val h = EngineHarness()
        h.connectAndHello()
        val tl = h.transport.transportListener!!
        tl.onDataChannelData(ServerPb.propChanged(400, PropId.CAM_SENSIBILITY_RANGE, sensRange(50, 3200)))
        var ackIndex = 40
        val emptyEcho = ServerPb.propBytes(PropId.CAM_SENSIBILITY, ByteArray(0))

        // 100 次非最终拖动更新，间隔 5ms（共 500ms）；每次在途写立即 ACK（空 echo 避免回读）
        var lastTarget = 0
        for (i in 1..100) {
            h.scheduler.advance(5)
            val target = 50 + i * 10
            lastTarget = target
            h.engine.setIso(target, false, final = false)
            while (ackIndex < h.transport.dcSent.size) {
                val msgId = outboundMsgId(h.transport.dcSent[ackIndex++])
                tl.onDataChannelData(ServerPb.writeResp(10_000 + msgId, msgId, 1, emptyEcho))
            }
        }
        assertEquals(1050, lastTarget)
        val writes = writeCount(h)
        val maxAllowed = ceil(500.0 / PARAM_WRITE_THROTTLE_MS).toInt() + 2
        assertTrue("发送次数 $writes 应 ≤ $maxAllowed（66ms 节流合并）", writes <= maxAllowed)
        assertTrue("至少应有多次合并发送", writes >= 3)

        // 清空可能残留的在途写，然后松手提交最终值（final=true 立即补发）
        while (ackIndex < h.transport.dcSent.size) {
            val msgId = outboundMsgId(h.transport.dcSent[ackIndex++])
            tl.onDataChannelData(ServerPb.writeResp(10_000 + msgId, msgId, 1, emptyEcho))
        }
        h.engine.setIso(3200, false, final = true)
        val last = h.transport.dcSent.last()
        val lastId = outboundMsgId(last)
        assertArrayEquals("松手补发最终值=最后目标", ProtobufCodec.encodeWriteIso(lastId, false, 3200), last)
        assertTrue(h.listener.parameterWriteFailures.isEmpty())
    }

    @Test
    fun finalWhileInFlightIsQueuedAndSentImmediatelyAfterAck() {
        val h = EngineHarness()
        h.connectAndHello()
        val tl = h.transport.transportListener!!
        tl.onDataChannelData(ServerPb.propChanged(400, PropId.CAM_SENSIBILITY_RANGE, sensRange(50, 3200)))
        val emptyEcho = ServerPb.propBytes(PropId.CAM_SENSIBILITY, ByteArray(0))

        h.engine.setIso(100, false, final = false) // 立即发送 msg 43
        assertArrayEquals(ProtobufCodec.encodeWriteIso(41, false, 100), h.transport.dcSent.last())
        h.engine.setIso(200, false, final = false) // in-flight → 仅更新 pending
        h.engine.setIso(300, false, final = false)
        h.engine.setIso(400, false, final = true) // 标记 sendAfterAck，不立即发送
        assertEquals(41, h.transport.dcSent.size)
        assertFalse(h.listener.parameterWriteFailures.isNotEmpty())

        // ACK 在途写 → 立即发送最终值 400（不等 66ms 节流）
        tl.onDataChannelData(ServerPb.writeResp(500, 41, 1, emptyEcho))
        assertEquals(42, h.transport.dcSent.size)
        assertArrayEquals(ProtobufCodec.encodeWriteIso(42, false, 400), h.transport.dcSent.last())

        // 最终值 ACK → 进入 settle，随后收到的 300ms 内旧值（200）被忽略
        tl.onDataChannelData(ServerPb.writeResp(501, 42, 1, emptyEcho))
        tl.onDataChannelData(ServerPb.propChanged(502, PropId.CAM_SENSIBILITY, ServerPb.iso(2, 200)))
        assertEquals("结算窗口内旧回读不覆盖", 0, h.engine.cameraState.iso)
        // 匹配目标 400 的回读被接受
        tl.onDataChannelData(ServerPb.propChanged(503, PropId.CAM_SENSIBILITY, ServerPb.iso(2, 400)))
        assertEquals(400, h.engine.cameraState.iso)
    }

    @Test
    fun writeFailureWithAndWithoutEchoReadbackFailureInfoAndSessionUnchanged() {
        val h = EngineHarness()
        h.connectAndHello()
        val tl = h.transport.transportListener!!
        tl.onDataChannelData(ServerPb.propChanged(400, PropId.CAM_SENSIBILITY_RANGE, sensRange(50, 3200)))

        // 无 echo property → 回读；status 2 → OUT_OF_RANGE
        h.engine.setIso(800, false) // msg 43
        tl.onDataChannelData(ServerPb.writeResp(500, 41, 2, null))
        assertArrayEquals(ProtobufCodec.encodeReadProperty(42, PropId.CAM_SENSIBILITY), h.transport.dcSent.last())
        val info1 = h.listener.parameterWriteFailures.last()
        assertEquals(PropId.CAM_SENSIBILITY, info1.propertyId)
        assertEquals("iso", info1.paramKey)
        assertEquals(800.0, info1.targetValue!!, 0.0)
        assertEquals(50.0, info1.rangeMin!!, 0.0)
        assertEquals(3200.0, info1.rangeMax!!, 0.0)
        assertEquals(WriteErrorCode.OUT_OF_RANGE, info1.errorCode)
        assertEquals(2, info1.statusCode)
        assertEquals(SessionState.CONNECTED, h.engine.sessionState)

        // 带 echo property → 直接应用相机回报值、不追加回读；status 3 → READ_ONLY 且记录 readOnlyProps
        h.engine.setIso(800, false) // msg 45
        assertArrayEquals(ProtobufCodec.encodeWriteIso(43, false, 800), h.transport.dcSent.last())
        val sent = h.transport.dcSent.size
        tl.onDataChannelData(
            ServerPb.writeResp(501, 43, 3, ServerPb.propBytes(PropId.CAM_SENSIBILITY, ServerPb.iso(2, 100)))
        )
        assertEquals("带 echo 不追加回读", sent, h.transport.dcSent.size)
        assertEquals("回滚/应用相机当前值", 100, h.engine.cameraState.iso)
        val info2 = h.listener.parameterWriteFailures.last()
        assertEquals(50.0, info2.rangeMin!!, 0.0)
        assertEquals(WriteErrorCode.READ_ONLY, info2.errorCode)
        assertEquals(3, info2.statusCode)
        assertEquals("iso", info2.paramKey)
        assertTrue(h.engine.readOnlyProps.contains(PropId.CAM_SENSIBILITY))
        // 写失败/回滚绝不修改会话态
        assertEquals(SessionState.CONNECTED, h.engine.sessionState)
    }

    @Test
    fun ttlTimeout2000msReportsTimeoutAndReadsBack() {
        val h = EngineHarness()
        h.connectAndHello()
        val tl = h.transport.transportListener!!
        tl.onDataChannelData(ServerPb.propChanged(400, PropId.CAM_SENSIBILITY_RANGE, sensRange(50, 3200)))
        h.engine.setIso(800, false) // msg 43，无 ACK
        assertEquals(41, h.transport.dcSent.size)
        h.scheduler.advance(1999)
        assertTrue(h.listener.parameterWriteFailures.isEmpty())
        h.scheduler.advance(1) // t=2000 TTL 超时（t=2000 心跳先发 msgId 44，TTL 回读为 msgId 45）
        assertArrayEquals(ProtobufCodec.encodeReadProperty(43, PropId.CAM_SENSIBILITY), h.transport.dcSent.last())
        val info = h.listener.parameterWriteFailures.single()
        assertEquals(PropId.CAM_SENSIBILITY, info.propertyId)
        assertEquals("iso", info.paramKey)
        assertEquals(800.0, info.targetValue!!, 0.0)
        assertEquals(50.0, info.rangeMin!!, 0.0)
        assertEquals(3200.0, info.rangeMax!!, 0.0)
        assertEquals(WriteErrorCode.TIMEOUT, info.errorCode)
        assertEquals(-1, info.statusCode)
        assertEquals(Triple(PropId.CAM_SENSIBILITY, -1, "参数写入超时（2s 未收到相机响应）"), h.listener.writeFailures.single())
        assertEquals(SessionState.CONNECTED, h.engine.sessionState)
    }

    @Test
    fun sendFailureAndDisconnectedReportSendFailedOrDisconnected() {
        val h = EngineHarness()
        h.connectAndHello()
        val tl = h.transport.transportListener!!
        tl.onDataChannelData(ServerPb.propChanged(400, PropId.CAM_SENSIBILITY_RANGE, sensRange(50, 3200)))

        // 发送返回 false → SEND_FAILED
        h.transport.sendDcResult = false
        h.engine.setIso(800, false)
        assertEquals(WriteErrorCode.SEND_FAILED, h.listener.parameterWriteFailures.last().errorCode)
        assertEquals("iso", h.listener.parameterWriteFailures.last().paramKey)
        assertEquals(800.0, h.listener.parameterWriteFailures.last().targetValue!!, 0.0)
        assertEquals(-1, h.listener.parameterWriteFailures.last().statusCode)

        // 恢复发送后可正常写入
        h.transport.sendDcResult = true
        h.engine.setIso(640, false)
        val lastId = outboundMsgId(h.transport.dcSent.last())
        assertArrayEquals(ProtobufCodec.encodeWriteIso(lastId, false, 640), h.transport.dcSent.last())

        // 未连接 DC（无会话）→ DISCONNECTED
        val h2 = EngineHarness()
        h2.engine.setIso(0, true)
        assertEquals(1, h2.listener.parameterWriteFailures.size)
        val disc = h2.listener.parameterWriteFailures.single()
        assertEquals(WriteErrorCode.DISCONNECTED, disc.errorCode)
        assertTrue(disc.isAuto)
        assertEquals("iso", disc.paramKey)
        assertTrue(h2.transport.dcSent.isEmpty())
    }

    @Test
    fun settleWindow300msIgnoresMismatchedReadbackThenAcceptsCamera() {
        val h = EngineHarness()
        h.connectAndHello()
        val tl = h.transport.transportListener!!
        // 第 1 段：300ms 内匹配目标确认后新回读生效
        tl.onDataChannelData(ServerPb.propChanged(400, PropId.CAM_SENSIBILITY_RANGE, sensRange(50, 3200)))
        h.engine.setIso(800, false) // msg 43
        tl.onDataChannelData(ServerPb.writeResp(500, 41, 1, ServerPb.propBytes(PropId.CAM_SENSIBILITY, ServerPb.iso(2, 800))))
        assertEquals(800, h.engine.cameraState.iso)
        h.scheduler.advance(50)
        // 结算内旧值 200 被忽略
        tl.onDataChannelData(ServerPb.propChanged(501, PropId.CAM_SENSIBILITY, ServerPb.iso(2, 200)))
        assertEquals("300ms 内不匹配回读被忽略", 800, h.engine.cameraState.iso)
        // 匹配目标 800 的回读 → 确认并清除 settle
        tl.onDataChannelData(ServerPb.propChanged(502, PropId.CAM_SENSIBILITY, ServerPb.iso(2, 800)))
        assertEquals(800, h.engine.cameraState.iso)
        h.scheduler.advance(10)
        // settle 已确认 → 新回读 400 正常应用
        tl.onDataChannelData(ServerPb.propChanged(503, PropId.CAM_SENSIBILITY, ServerPb.iso(2, 400)))
        assertEquals(400, h.engine.cameraState.iso)

        // 第 2 段：300ms 后以相机为准
        val h2 = EngineHarness()
        h2.connectAndHello()
        val tl2 = h2.transport.transportListener!!
        tl2.onDataChannelData(ServerPb.propChanged(400, PropId.CAM_SENSIBILITY_RANGE, sensRange(50, 3200)))
        h2.engine.setIso(800, false) // msg 43
        tl2.onDataChannelData(ServerPb.writeResp(500, 41, 1, ServerPb.propBytes(PropId.CAM_SENSIBILITY, ServerPb.iso(2, 800))))
        h2.scheduler.advance(299)
        tl2.onDataChannelData(ServerPb.propChanged(501, PropId.CAM_SENSIBILITY, ServerPb.iso(2, 200)))
        assertEquals(800, h2.engine.cameraState.iso)
        h2.scheduler.advance(2) // t=301 > 300ms
        tl2.onDataChannelData(ServerPb.propChanged(502, PropId.CAM_SENSIBILITY, ServerPb.iso(2, 200)))
        assertEquals("300ms 后以相机为准", 200, h2.engine.cameraState.iso)
    }

    @Test
    fun shutterAngleWritesField3AndFallsBackToSpeedOnStatus2() {
        val h = EngineHarness()
        h.connectAndHello()
        val tl = h.transport.transportListener!!
        h.engine.setShutterAngle(180f, false)
        assertArrayEquals(ProtobufCodec.encodeWriteShutterAngle(41, false, 180f), h.transport.dcSent.last())
        // status 2 → 自动回退 speed 一次（不报失败）
        tl.onDataChannelData(ServerPb.writeResp(500, 41, 2, null))
        assertArrayEquals(ProtobufCodec.encodeWriteShutterSpeed(42, false, 60), h.transport.dcSent.last())
        assertTrue(h.listener.writeFailures.isEmpty())
        assertTrue(h.listener.parameterWriteFailures.isEmpty())
        assertTrue(h.listener.diagEvents.any { it == "[SHUTTER] angle write fallback den=60" })
        // 回退成功 → 正常回执（无 echo → 回读 CAM_SHUTTER）
        tl.onDataChannelData(ServerPb.writeResp(501, 42, 1, null))
        assertArrayEquals(ProtobufCodec.encodeReadProperty(43, PropId.CAM_SHUTTER), h.transport.dcSent.last())
        assertTrue(h.listener.parameterWriteFailures.isEmpty())
    }

    @Test
    fun shutterAngleFallbackFailureReportsOutOfRangeWithAngleTargetAndRange() {
        val h = EngineHarness()
        h.connectAndHello()
        val tl = h.transport.transportListener!!
        h.engine.setShutterAngle(270f, false) // msg 43
        assertArrayEquals(ProtobufCodec.encodeWriteShutterAngle(41, false, 270f), h.transport.dcSent.last())
        tl.onDataChannelData(ServerPb.writeResp(500, 41, 2, null)) // 触发回退 speed den=40
        assertArrayEquals(ProtobufCodec.encodeWriteShutterSpeed(42, false, 40), h.transport.dcSent.last())
        tl.onDataChannelData(ServerPb.writeResp(501, 42, 2, null)) // 回退仍失败
        val info = h.listener.parameterWriteFailures.last()
        assertEquals(PropId.CAM_SHUTTER, info.propertyId)
        assertEquals("shutter", info.paramKey)
        assertEquals(270.0, info.targetValue!!, 0.0)
        assertEquals(11.25, info.rangeMin!!, 1e-4)
        assertEquals(360.0, info.rangeMax!!, 1e-4)
        assertEquals(WriteErrorCode.OUT_OF_RANGE, info.errorCode)
        assertEquals(2, info.statusCode)
        assertArrayEquals(ProtobufCodec.encodeReadProperty(43, PropId.CAM_SHUTTER), h.transport.dcSent.last())
    }

    @Test
    fun shutterAngleFallsBackAfter300msNoResponseAndLateResponseIsUnmatched() {
        val h = EngineHarness()
        h.connectAndHello()
        val tl = h.transport.transportListener!!
        h.engine.setShutterAngle(180f, false) // msg 43
        h.scheduler.advance(299)
        assertEquals(41, h.transport.dcSent.size)
        h.scheduler.advance(1) // 300ms 无响应 → 回退 speed
        val last = h.transport.dcSent.last()
        assertArrayEquals(ProtobufCodec.encodeWriteShutterSpeed(42, false, 60), last)
        assertTrue(h.listener.diagEvents.any { it == "[SHUTTER] angle write fallback den=60" })
        assertTrue(h.listener.parameterWriteFailures.isEmpty())

        // 迟到的角度写响应（msgId 43 已作废）→ 不匹配，不改变在途回退写
        val countBefore = h.transport.dcSent.size
        tl.onDataChannelData(ServerPb.writeResp(500, 41, 0, null))
        assertEquals("迟到响应不触发回读", countBefore, h.transport.dcSent.size)
        assertTrue(h.listener.parameterWriteFailures.isEmpty())
        val snap = h.engine.consumeDiagSnapshot()
        assertEquals(1L, snap.unmatchedWriteResponses)

        // 回退写 ACK 成功 → 正常
        tl.onDataChannelData(ServerPb.writeResp(501, 42, 1, null))
        assertTrue(h.listener.parameterWriteFailures.isEmpty())
    }

    @Test
    fun shutterValidationRangeAndAutoWrites() {
        val h = EngineHarness()
        h.connectAndHello()
        val tl = h.transport.transportListener!!
        var nextId = 41L
        fun ack() {
            tl.onDataChannelData(ServerPb.writeResp(600 + nextId, nextId, 1, ServerPb.propBytes(PropId.CAM_SHUTTER, ByteArray(0))))
            nextId++
        }

        // 角度越界：不发送、OUT_OF_RANGE 带可行角度范围
        h.engine.setShutterAngle(5f, false)
        h.engine.setShutterAngle(400f, false)
        assertEquals(2, h.listener.parameterWriteFailures.size)
        val bad = h.listener.parameterWriteFailures[0]
        assertEquals(WriteErrorCode.OUT_OF_RANGE, bad.errorCode)
        assertEquals(5.0, bad.targetValue!!, 0.0)
        assertEquals(11.25, bad.rangeMin!!, 1e-4)
        assertEquals(360.0, bad.rangeMax!!, 1e-4)
        assertEquals(40, h.transport.dcSent.size)

        // 合法角度边界 11.25 / 360 写 field3
        h.engine.setShutterAngle(11.25f, false)
        assertArrayEquals(ProtobufCodec.encodeWriteShutterAngle(nextId, false, 11.25f), h.transport.dcSent.last())
        ack()
        h.engine.setShutterAngle(360f, false)
        assertArrayEquals(ProtobufCodec.encodeWriteShutterAngle(nextId, false, 360f), h.transport.dcSent.last())
        ack()

        // 速度越界/非法
        val failBase = h.listener.parameterWriteFailures.size
        h.engine.setShutterSpeedDenominator(10, false)
        h.engine.setShutterSpeedDenominator(9000, false)
        h.engine.setShutterSpeedDenominator(0, false)
        assertEquals(failBase + 3, h.listener.parameterWriteFailures.size)
        assertEquals(WriteErrorCode.OUT_OF_RANGE, h.listener.parameterWriteFailures[failBase].errorCode)
        assertEquals(24.0, h.listener.parameterWriteFailures[failBase].rangeMin!!, 0.0)
        assertEquals(8000.0, h.listener.parameterWriteFailures[failBase].rangeMax!!, 0.0)
        assertEquals(WriteErrorCode.INVALID_VALUE, h.listener.parameterWriteFailures[failBase + 2].errorCode)

        // 合法速度边界 24 / 8000
        h.engine.setShutterSpeedDenominator(24, false)
        assertArrayEquals(ProtobufCodec.encodeWriteShutterSpeed(nextId, false, 24), h.transport.dcSent.last())
        ack()
        h.engine.setShutterSpeedDenominator(8000, false)
        assertArrayEquals(ProtobufCodec.encodeWriteShutterSpeed(nextId, false, 8000), h.transport.dcSent.last())
        ack()

        // AUTO：两种入口都只写 metering=AUTO（不受范围限制）
        h.engine.setShutterAngle(180f, true)
        assertArrayEquals(ProtobufCodec.encodeWriteShutterSpeed(nextId, true, 0), h.transport.dcSent.last())
        ack()
        h.engine.setShutterSpeedDenominator(48, true)
        assertArrayEquals(ProtobufCodec.encodeWriteShutterSpeed(nextId, true, 0), h.transport.dcSent.last())
        ack()
    }

    @Test
    fun shutterSettleWindowIs250msAndOnlyMatchingReadbackConfirms() {
        val h = EngineHarness()
        h.connectAndHello()
        val tl = h.transport.transportListener!!
        h.engine.setShutterAngle(90f, false) // msg 43；30fps 下 90° → den=120
        assertArrayEquals(ProtobufCodec.encodeWriteShutterAngle(41, false, 90f), h.transport.dcSent.last())
        // ACK 成功（带 speed den=120 echo）→ 进入 250ms 结算窗口
        tl.onDataChannelData(
            ServerPb.writeResp(500, 41, 1, ServerPb.propBytes(PropId.CAM_SHUTTER, ServerPb.shutter(PbMetering.MANUAL, speedDen = 120)))
        )
        assertEquals(120, h.engine.cameraState.shutterSpeedDen)

        // 249ms 内不匹配回读（1/60）被忽略
        h.scheduler.advance(249)
        tl.onDataChannelData(
            ServerPb.propChanged(501, PropId.CAM_SHUTTER, ServerPb.shutter(PbMetering.MANUAL, speedDen = 60))
        )
        assertEquals("250ms 结算内不匹配快门回读被忽略", 120, h.engine.cameraState.shutterSpeedDen)

        // 超过 250ms 后以相机为准
        h.scheduler.advance(2)
        tl.onDataChannelData(
            ServerPb.propChanged(502, PropId.CAM_SHUTTER, ServerPb.shutter(PbMetering.MANUAL, speedDen = 60))
        )
        assertEquals(60, h.engine.cameraState.shutterSpeedDen)

        // 匹配目标（角度 ±0.5°）的回读提前确认并清除结算
        val h2 = EngineHarness()
        h2.connectAndHello()
        val tl2 = h2.transport.transportListener!!
        h2.engine.setShutterAngle(90f, false) // msg 43
        tl2.onDataChannelData(
            ServerPb.writeResp(500, 41, 1, ServerPb.propBytes(PropId.CAM_SHUTTER, ServerPb.shutter(PbMetering.MANUAL, angle = 90f)))
        )
        h2.scheduler.advance(50)
        // 匹配角度 90.3（误差 0.3 ≤ 0.5）→ 接受并确认
        tl2.onDataChannelData(
            ServerPb.propChanged(501, PropId.CAM_SHUTTER, ServerPb.shutter(2, angle = 90.3f))
        )
        assertEquals(90.3f, h2.engine.cameraState.shutterAngle, 1e-4f)
        // 已确认 → 新回读（1/60）立即生效
        h2.scheduler.advance(10)
        tl2.onDataChannelData(
            ServerPb.propChanged(502, PropId.CAM_SHUTTER, ServerPb.shutter(2, speedDen = 60))
        )
        assertEquals(60, h2.engine.cameraState.shutterSpeedDen)
    }

    @Test
    fun readPropertyResponseMatchedByControllerMessageIdAndStaleDiscarded() {
        val h = EngineHarness()
        h.connectAndHello()
        val tl = h.transport.transportListener!!

        fun readRespWithCmid(msgId: Long, cmid: Long, propId: Int, value: ByteArray): ByteArray {
            val b = ServerPb.Writer()
            b.len(1, ServerPb.propBytes(propId, value))
            return ServerPb.controllerMessage(msgId, cmid, SubKind.READ_PROPERTY_RESPONSE, b.bytes())
        }

        // 初始读取 msgId 2 = BATTERY：匹配 cmid 2 → 接受
        tl.onDataChannelData(readRespWithCmid(900, 2, PropId.BATTERY, ServerPb.battery(0.75f)))
        assertEquals(75, h.engine.cameraState.batteryPercentInt)
        // 不匹配 cmid 999 → 丢弃
        tl.onDataChannelData(readRespWithCmid(901, 997, PropId.BATTERY, ServerPb.battery(0.10f)))
        assertEquals(75, h.engine.cameraState.batteryPercentInt)
        // cmid 已消耗（过期）→ 再次响应同一 cmid 丢弃
        tl.onDataChannelData(readRespWithCmid(902, 2, PropId.BATTERY, ServerPb.battery(0.20f)))
        assertEquals(75, h.engine.cameraState.batteryPercentInt)
        // cmid 存在但属性不匹配请求（msgId 3 请求的是 ACTIVE_STORAGE）→ 丢弃
        tl.onDataChannelData(readRespWithCmid(903, 3, PropId.BATTERY, ServerPb.battery(0.30f)))
        assertEquals(75, h.engine.cameraState.batteryPercentInt)

        // 已被更新写覆盖的过期读取：失败回读的 msgId 44 在后续写 ISO 后作废
        tl.onDataChannelData(ServerPb.propChanged(400, PropId.CAM_SENSIBILITY_RANGE, sensRange(50, 3200)))
        h.engine.setIso(800, false) // 引擎 msgId 43
        tl.onDataChannelData(ServerPb.writeResp(904, 41, 2, null)) // 失败回读 → 引擎 msgId 44
        assertArrayEquals(ProtobufCodec.encodeReadProperty(42, PropId.CAM_SENSIBILITY), h.transport.dcSent.last())
        h.engine.setIso(400, false) // 引擎 msgId 45；覆盖 CAM_SENSIBILITY 的待匹配读取
        assertArrayEquals(ProtobufCodec.encodeWriteIso(43, false, 400), h.transport.dcSent.last())
        tl.onDataChannelData(
            ServerPb.writeResp(905, 43, 1, ServerPb.propBytes(PropId.CAM_SENSIBILITY, ServerPb.iso(2, 400)))
        )
        assertEquals(400, h.engine.cameraState.iso)
        // 旧读取 msgId 44 的迟到响应（cmid=44，值 100）→ 过期丢弃，不覆盖 400
        tl.onDataChannelData(readRespWithCmid(906, 42, PropId.CAM_SENSIBILITY, ServerPb.iso(2, 100)))
        assertEquals(400, h.engine.cameraState.iso)

        // controller_message_id=0（实测相机行为）仍按属性值接受
        tl.onDataChannelData(ServerPb.readPropResp(907, PropId.BATTERY, ServerPb.battery(0.55f)))
        assertEquals(55, h.engine.cameraState.batteryPercentInt)
    }

    @Test
    fun wbAndTintRangesRequiredBeforeManualWrite() {
        val h = EngineHarness()
        h.connectAndHello()
        val tl = h.transport.transportListener!!
        // 未收到 25/26 → 拒绝 OUT_OF_RANGE，不发送
        h.engine.setWhiteBalanceKelvin(5600, false)
        h.engine.setTint(10, false)
        assertEquals(40, h.transport.dcSent.size)
        assertEquals(2, h.listener.parameterWriteFailures.size)
        val wbFail = h.listener.parameterWriteFailures[0]
        assertEquals(PropId.CAM_WHITE_BALANCE, wbFail.propertyId)
        assertEquals("wb", wbFail.paramKey)
        assertEquals(5600.0, wbFail.targetValue!!, 0.0)
        assertNull(wbFail.rangeMin)
        assertEquals(WriteErrorCode.OUT_OF_RANGE, wbFail.errorCode)
        val tintFail = h.listener.parameterWriteFailures[1]
        assertEquals("tint", tintFail.paramKey)
        assertEquals(10.0, tintFail.targetValue!!, 0.0)
        assertNull(tintFail.rangeMin)

        // 注入范围：WB 2500–10000、Tint -50..50
        run {
            val w = ServerPb.Writer(); w.i32(2, 2500); w.i32(3, 10000)
            tl.onDataChannelData(ServerPb.propChanged(600, PropId.CAM_WHITE_BALANCE_RANGE, w.bytes()))
            val t = ServerPb.Writer(); t.i32(2, -50); t.i32(3, 50)
            tl.onDataChannelData(ServerPb.propChanged(601, PropId.CAM_TINT_RANGE, t.bytes()))
        }
        assertTrue(h.engine.cameraState.isWbRangeAvailable)
        assertTrue(h.engine.cameraState.isTintRangeAvailable)

        // 越界拒绝且带范围
        h.engine.setWhiteBalanceKelvin(2400, false)
        assertEquals(40, h.transport.dcSent.size)
        val wbRangeFail = h.listener.parameterWriteFailures.last()
        assertEquals(2500.0, wbRangeFail.rangeMin!!, 0.0)
        assertEquals(10000.0, wbRangeFail.rangeMax!!, 0.0)
        assertEquals(WriteErrorCode.OUT_OF_RANGE, wbRangeFail.errorCode)

        // 合法写：WB 与负 Tint（int32 10 字节 varint）
        h.engine.setWhiteBalanceKelvin(5600, false)
        assertArrayEquals(ProtobufCodec.encodeWriteWhiteBalance(41, false, 5600), h.transport.dcSent.last())
        tl.onDataChannelData(ServerPb.writeResp(602, 41, 1, ServerPb.propBytes(PropId.CAM_WHITE_BALANCE, ByteArray(0))))
        h.engine.setTint(-12, false)
        assertArrayEquals(ProtobufCodec.encodeWriteTint(42, false, -12), h.transport.dcSent.last())

        // 合并：非最终连续写只在节流窗口后发送最新目标
        h.scheduler.advance(0)
        tl.onDataChannelData(ServerPb.writeResp(603, 42, 1, ServerPb.propBytes(PropId.CAM_TINT, ByteArray(0))))
        h.engine.setTint(1, false, final = false) // 立即发送（距上次已过 0? lastSent 同刻 → 调度 trailing）
        val writesBefore = writeCount(h)
        h.engine.setTint(2, false, final = false)
        h.engine.setTint(3, false, final = false)
        h.scheduler.advance(66)
        assertEquals(writesBefore + 1, writeCount(h))
        val last = h.transport.dcSent.last()
        val lastId = outboundMsgId(last)
        assertArrayEquals("合并后的最终目标=最后非最终值", ProtobufCodec.encodeWriteTint(lastId, false, 3), last)
    }
}
