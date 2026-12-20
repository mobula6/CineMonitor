package com.dsh.cinemonitor.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2-4 扩展相机属性 + P1-1 连接步骤单测：
 * - 连接步骤回调顺序 WS→HELLO→PIN→SDP→ICE→DTLS→DATA_CHANNEL→PROTO_HELLO→PREVIEW；
 * - 扩展读取清单 2s 超时标记 43/44 unsupported（不阻塞核心连接）；
 * - 31/32/35/36/37/38/39/17/20/21/19/24 解码→状态；
 * - 可写项 33/16/40/39 的编码、校验失败、回执回读/回滚与 status 3 → readOnlyProps。
 */
private fun EngineHarness.connectAndHello(resp: ByteArray = ServerPb.helloResponse(500)): ByteArray =
    completeDataChannelHello(resp)

class RemoteControllerExtendedTest {

    private fun jsonMsg(type: String, data: Map<String, Any?>): String =
        MiniJson.serialize(linkedMapOf("type" to type, "data" to data))

    private fun f32Bytes(v: Float): ByteArray {
        val bits = java.lang.Float.floatToRawIntBits(v)
        return byteArrayOf(
            (bits and 0xFF).toByte(), ((bits ushr 8) and 0xFF).toByte(),
            ((bits ushr 16) and 0xFF).toByte(), ((bits ushr 24) and 0xFF).toByte(),
        )
    }

    @Test
    fun connectionStepEventsFollowContractOrderAndExtendedTimeoutMarksUnsupported() {
        val h = EngineHarness()
        h.connect()
        assertEquals(listOf(ConnectionStep.WS), h.listener.connectionSteps)
        h.ws.serverOpen()
        h.ws.serverSendText(
            jsonMsg(
                "hello_response",
                linkedMapOf(
                    "status" to "ready",
                    "nonce" to EngineHarness.SERVER_NONCE_HEX,
                    "info" to linkedMapOf("device_name" to "Camera A"),
                ),
            )
        )
        h.ws.serverSendText(jsonMsg("conn_response", linkedMapOf("status" to "authorized")))
        h.transport.transportListener!!.onTransportStateChanged("ICE_CONNECTED")
        h.transport.transportListener!!.onTransportStateChanged("DTLS_CONNECTED")
        h.transport.transportListener!!.onDataChannelOpen()
        h.transport.transportListener!!.onDataChannelData(ServerPb.helloResponse(500))
        assertEquals(
            listOf(
                ConnectionStep.WS, ConnectionStep.HELLO, ConnectionStep.PIN, ConnectionStep.SDP,
                ConnectionStep.ICE, ConnectionStep.DTLS, ConnectionStep.DATA_CHANNEL, ConnectionStep.PROTO_HELLO,
            ),
            h.listener.connectionSteps,
        )
        h.engine.startPreview(0, 2)
        assertEquals(ConnectionStep.PREVIEW, h.listener.connectionSteps.last())
        assertEquals(SessionState.CONNECTED, h.engine.sessionState)

        // 扩展读取超时（2s）：43/44 无响应 → unsupported 标记；核心连接保持 CONNECTED
        assertFalse(h.engine.cameraState.continuousRecordingUnsupported)
        assertFalse(h.engine.cameraState.flickerFreeShutterUnsupported)
        h.scheduler.advance(1999)
        assertFalse(h.engine.cameraState.continuousRecordingUnsupported)
        h.scheduler.advance(1)
        assertTrue(h.engine.cameraState.continuousRecordingUnsupported)
        assertTrue(h.engine.cameraState.flickerFreeShutterUnsupported)
        assertEquals(SessionState.CONNECTED, h.engine.sessionState)
        assertTrue(h.listener.cameraUpdates.any { it.second == PropId.CONTINUOUS_RECORDING })
        assertTrue(h.listener.cameraUpdates.any { it.second == PropId.FLICKER_FREE_SHUTTER })

        // 超时后若相机实际返回 43 → 状态清除 unsupported
        h.transport.transportListener!!.onDataChannelData(
            ServerPb.propChanged(700, PropId.CONTINUOUS_RECORDING, ByteArray(0))
        )
        assertFalse(h.engine.cameraState.continuousRecordingUnsupported)
        assertTrue(h.engine.cameraState.flickerFreeShutterUnsupported)
    }

    @Test
    fun extendedPropertiesDecodeAndApplyThroughEngine() {
        val h = EngineHarness()
        h.connectAndHello()
        val tl = h.transport.transportListener!!

        // 31 CAM_APERTURE_VALUES: lens + packed float32 [1.79]
        run {
            val w = ServerPb.Writer()
            w.str(1, "Lens25mm")
            w.len(2, f32Bytes(1.79f))
            tl.onDataChannelData(ServerPb.propChanged(600, PropId.CAM_APERTURE_VALUES, w.bytes()))
        }
        assertEquals("Lens25mm", h.engine.cameraState.apertureLensName)
        assertEquals(listOf(1.79f), h.engine.cameraState.availableApertures)

        // 32 CAM_STABILIZATION_VALUES: lens + packed varint [1,2]
        run {
            val w = ServerPb.Writer()
            w.str(1, "Lens25mm")
            w.len(2, byteArrayOf(1, 2))
            tl.onDataChannelData(ServerPb.propChanged(601, PropId.CAM_STABILIZATION_VALUES, w.bytes()))
        }
        assertEquals(listOf(1, 2), h.engine.cameraState.availableStabilizationLevels)
        assertEquals("Lens25mm", h.engine.cameraState.stabilizationLensName)

        // 38 AVAILABLE_AUTO_EXPOSURE_PREFERENCES packed [3]
        run {
            val w = ServerPb.Writer(); w.len(1, byteArrayOf(3))
            tl.onDataChannelData(ServerPb.propChanged(602, PropId.AVAILABLE_AUTO_EXPOSURE_PREFERENCES, w.bytes()))
        }
        assertEquals(listOf(3), h.engine.cameraState.availableAutoExposurePreferences)

        // 39 CAM_AUTO_EXPOSURE_PREFERENCE = 3
        run {
            val w = ServerPb.Writer(); w.u(1, 3)
            tl.onDataChannelData(ServerPb.propChanged(603, PropId.CAM_AUTO_EXPOSURE_PREFERENCE, w.bytes()))
        }
        assertEquals(3, h.engine.cameraState.autoExposurePreference)

        // 37 CAM_ZOOM_TRANSITION = 1.0
        run {
            val w = ServerPb.Writer(); w.f32(1, 1.0f)
            tl.onDataChannelData(ServerPb.propChanged(604, PropId.CAM_ZOOM_TRANSITION, w.bytes()))
        }
        assertEquals(1.0f, h.engine.cameraState.zoomTransition)

        // 35/36 实测空值 → 空列表 / null，不崩溃
        tl.onDataChannelData(ServerPb.propChanged(605, PropId.AVAILABLE_SETTINGS_PRESETS, ByteArray(0)))
        tl.onDataChannelData(ServerPb.propChanged(606, PropId.SETTINGS_PRESET, ByteArray(0)))
        assertTrue(h.engine.cameraState.availableSettingsPresets.isEmpty())
        assertNull(h.engine.cameraState.settingsPreset)
        // 非空时正常展示
        run {
            val w = ServerPb.Writer(); w.str(1, "Cinema")
            tl.onDataChannelData(ServerPb.propChanged(607, PropId.AVAILABLE_SETTINGS_PRESETS, w.bytes()))
            val w2 = ServerPb.Writer(); w2.str(1, "Cinema")
            tl.onDataChannelData(ServerPb.propChanged(608, PropId.SETTINGS_PRESET, w2.bytes()))
        }
        assertEquals(listOf("Cinema"), h.engine.cameraState.availableSettingsPresets)
        assertEquals("Cinema", h.engine.cameraState.settingsPreset)

        // 17 / 20 / 21 / 19 / 24
        run {
            val w = ServerPb.Writer(); w.f32(1, 0.5f); w.u(5, 2)
            tl.onDataChannelData(ServerPb.propChanged(609, PropId.CAM_FOCUS_MARKERS, w.bytes()))
            val w2 = ServerPb.Writer(); w2.u(1, 2)
            tl.onDataChannelData(ServerPb.propChanged(610, PropId.STATE, w2.bytes()))
            tl.onDataChannelData(ServerPb.propChanged(611, PropId.CLOUD_STATE, ByteArray(0)))
            val w3 = ServerPb.Writer(); w3.u(1, 3840); w3.u(2, 2160); w3.u(3, 1)
            tl.onDataChannelData(ServerPb.propChanged(612, PropId.RECORDING_FORMAT, w3.bytes()))
            val w4 = ServerPb.Writer(); w4.str(1, "Default"); w4.u(2, 2)
            tl.onDataChannelData(ServerPb.propChanged(613, PropId.AUDIO_SOURCE, w4.bytes()))
        }
        val st = h.engine.cameraState
        assertEquals(0.5f, st.focusMarkerPos)
        assertEquals(2, st.focusMarkerState)
        assertEquals(2, st.cameraStateCode)
        assertTrue(st.cloudStateRawPresent)
        assertEquals(3840, st.videoWidth)
        assertEquals(2160, st.videoHeight)
        assertEquals(1, st.colorSpace)
        assertFalse(st.isOpenGate)
        assertEquals("Default", st.audioSourceName)
        assertEquals(2, st.audioChannels)
    }

    @Test
    fun apertureWriteValidationRollbackAndReadOnly() {
        val h = EngineHarness()
        h.connectAndHello()
        val tl = h.transport.transportListener!!
        // 31 列表 [1.79]
        run {
            val w = ServerPb.Writer(); w.str(1, "Lens25mm"); w.len(2, f32Bytes(1.79f))
            tl.onDataChannelData(ServerPb.propChanged(600, PropId.CAM_APERTURE_VALUES, w.bytes()))
        }
        // 合法写 1.79 → encodeWriteAperture(41, 1.79)
        h.engine.setAperture(1.79f)
        assertArrayEquals(ProtobufCodec.encodeWriteAperture(41, 1.79f), h.transport.dcSent.last())
        // 成功带 echo → 应用回读值
        run {
            val w = ServerPb.Writer(); w.f32(1, 1.79f)
            tl.onDataChannelData(ServerPb.writeResp(700, 41, 1, ServerPb.propBytes(PropId.CAM_APERTURE, w.bytes())))
        }
        assertEquals(1.79f, h.engine.cameraState.aperture)

        // 不在可用列表 → OUT_OF_RANGE 不发送
        val sentBefore = h.transport.dcSent.size
        h.engine.setAperture(2.8f)
        assertEquals(sentBefore, h.transport.dcSent.size)
        val bad = h.listener.parameterWriteFailures.last()
        assertEquals(PropId.CAM_APERTURE, bad.propertyId)
        assertEquals("aperture", bad.paramKey)
        assertEquals(2.8, bad.targetValue!!, 1e-6)
        assertEquals(1.79, bad.rangeMin!!, 1e-6)
        assertEquals(1.79, bad.rangeMax!!, 1e-6)
        assertEquals(WriteErrorCode.OUT_OF_RANGE, bad.errorCode)
        assertEquals(-1, bad.statusCode)

        // 写失败 status 3 → READ_ONLY + 回读 + readOnlyProps
        h.engine.setAperture(1.79f) // msg 44
        assertArrayEquals(ProtobufCodec.encodeWriteAperture(42, 1.79f), h.transport.dcSent.last())
        tl.onDataChannelData(ServerPb.writeResp(701, 42, 3, null))
        assertArrayEquals(ProtobufCodec.encodeReadProperty(43, PropId.CAM_APERTURE), h.transport.dcSent.last())
        assertEquals(WriteErrorCode.READ_ONLY, h.listener.parameterWriteFailures.last().errorCode)
        assertTrue(h.engine.readOnlyProps.contains(PropId.CAM_APERTURE))

        // 写失败 status 2 带 echo → 回滚到相机当前光圈 1.2
        h.engine.setAperture(1.79f) // msg 46
        run {
            val w = ServerPb.Writer(); w.f32(1, 1.2f)
            tl.onDataChannelData(ServerPb.writeResp(702, 44, 2, ServerPb.propBytes(PropId.CAM_APERTURE, w.bytes())))
        }
        assertEquals(1.2f, h.engine.cameraState.aperture)
        assertEquals(WriteErrorCode.OUT_OF_RANGE, h.listener.parameterWriteFailures.last().errorCode)
        assertEquals(2, h.listener.parameterWriteFailures.last().statusCode)
    }

    @Test
    fun stabilizationWriteValidationAndReadOnly() {
        val h = EngineHarness()
        h.connectAndHello()
        val tl = h.transport.transportListener!!
        run {
            val w = ServerPb.Writer(); w.str(1, "Lens25mm"); w.len(2, byteArrayOf(1, 2))
            tl.onDataChannelData(ServerPb.propChanged(600, PropId.CAM_STABILIZATION_VALUES, w.bytes()))
        }
        h.engine.setStabilizationLevel(1)
        assertArrayEquals(ProtobufCodec.encodeWriteStabilization(41, 1), h.transport.dcSent.last())
        run {
            val w = ServerPb.Writer(); w.u(1, 1)
            tl.onDataChannelData(ServerPb.writeResp(700, 41, 1, ServerPb.propBytes(PropId.CAM_STABILIZATION, w.bytes())))
        }
        assertEquals(1, h.engine.cameraState.stabilizationLevel)

        val sentBefore = h.transport.dcSent.size
        h.engine.setStabilizationLevel(5)
        assertEquals(sentBefore, h.transport.dcSent.size)
        val bad = h.listener.parameterWriteFailures.last()
        assertEquals("stabilization", bad.paramKey)
        assertEquals(5.0, bad.targetValue!!, 0.0)
        assertEquals(1.0, bad.rangeMin!!, 0.0)
        assertEquals(2.0, bad.rangeMax!!, 0.0)
        assertEquals(WriteErrorCode.OUT_OF_RANGE, bad.errorCode)

        h.engine.setStabilizationLevel(2) // msg 44
        assertArrayEquals(ProtobufCodec.encodeWriteStabilization(42, 2), h.transport.dcSent.last())
        tl.onDataChannelData(ServerPb.writeResp(701, 42, 3, null))
        assertArrayEquals(ProtobufCodec.encodeReadProperty(43, PropId.CAM_STABILIZATION), h.transport.dcSent.last())
        assertEquals(WriteErrorCode.READ_ONLY, h.listener.parameterWriteFailures.last().errorCode)
        assertTrue(h.engine.readOnlyProps.contains(PropId.CAM_STABILIZATION))
    }

    @Test
    fun lightAndAutoExposurePreferenceWritesValidationAndStatus3ReadOnly() {
        // 补光灯
        val h = EngineHarness()
        h.connectAndHello()
        val tl = h.transport.transportListener!!
        h.engine.setTorchEnabled(true, 50)
        assertArrayEquals(ProtobufCodec.encodeWriteLight(41, true, 50), h.transport.dcSent.last())
        run {
            val w = ServerPb.Writer(); w.u(1, 1); w.u(3, 50)
            tl.onDataChannelData(ServerPb.writeResp(700, 41, 1, ServerPb.propBytes(PropId.CAM_LIGHT, w.bytes())))
        }
        assertTrue(h.engine.cameraState.lightEnabled)
        assertEquals(50, h.engine.cameraState.lightValue)

        val sentBefore = h.transport.dcSent.size
        h.engine.setTorchEnabled(true, 150)
        h.engine.setTorchEnabled(false, -1)
        assertEquals(sentBefore, h.transport.dcSent.size)
        assertEquals(2, h.listener.parameterWriteFailures.count { it.errorCode == WriteErrorCode.OUT_OF_RANGE && it.paramKey == "light" })

        // 无 range 属性 status 2 → INVALID_VALUE；带 echo 回滚
        h.engine.setTorchEnabled(false, 25) // msg 44
        assertArrayEquals(ProtobufCodec.encodeWriteLight(42, false, 25), h.transport.dcSent.last())
        run {
            val w = ServerPb.Writer(); w.u(3, 50)
            tl.onDataChannelData(ServerPb.writeResp(701, 42, 2, ServerPb.propBytes(PropId.CAM_LIGHT, w.bytes())))
        }
        assertEquals(50, h.engine.cameraState.lightValue)
        assertEquals(WriteErrorCode.INVALID_VALUE, h.listener.parameterWriteFailures.last().errorCode)
        assertEquals("light", h.listener.parameterWriteFailures.last().paramKey)

        // AE 偏好：38=[3]，写当前值 3；首次写返回 status 3 → 动态只读
        val h2 = EngineHarness()
        h2.connectAndHello()
        val tl2 = h2.transport.transportListener!!
        run {
            val w = ServerPb.Writer(); w.len(1, byteArrayOf(3))
            tl2.onDataChannelData(ServerPb.propChanged(600, PropId.AVAILABLE_AUTO_EXPOSURE_PREFERENCES, w.bytes()))
        }
        h2.engine.setAutoExposurePreference(2) // 不在列表 → OUT_OF_RANGE 不发送
        assertEquals(40, h2.transport.dcSent.size)
        assertEquals(WriteErrorCode.OUT_OF_RANGE, h2.listener.parameterWriteFailures.last().errorCode)
        assertEquals("ae_pref", h2.listener.parameterWriteFailures.last().paramKey)
        h2.engine.setAutoExposurePreference(3)
        assertArrayEquals(ProtobufCodec.encodeWriteAutoExposurePreference(41, 3), h2.transport.dcSent.last())
        tl2.onDataChannelData(ServerPb.writeResp(700, 41, 3, null))
        assertArrayEquals(ProtobufCodec.encodeReadProperty(42, PropId.CAM_AUTO_EXPOSURE_PREFERENCE), h2.transport.dcSent.last())
        val info = h2.listener.parameterWriteFailures.last()
        assertEquals(WriteErrorCode.READ_ONLY, info.errorCode)
        assertEquals(3, info.statusCode)
        assertEquals("ae_pref", info.paramKey)
        assertEquals(3.0, info.targetValue!!, 0.0)
        assertTrue(h2.engine.readOnlyProps.contains(PropId.CAM_AUTO_EXPOSURE_PREFERENCE))
    }

    @Test
    fun focusRangeReportedValidatesManualFocusWrite() {
        val h = EngineHarness()
        h.connectAndHello()
        val tl = h.transport.transportListener!!
        // 未上报 34 前：0..1 默认值不用于拒绝（相机实测 focus_value=3.846）
        h.engine.setFocusValue(3.5f, false)
        assertArrayEquals(ProtobufCodec.encodeWriteFocus(41, false, 3.5f, false), h.transport.dcSent.last())
        tl.onDataChannelData(ServerPb.writeResp(700, 41, 1, ServerPb.propBytes(PropId.CAM_FOCUS, ByteArray(0))))
        h.scheduler.advance(300)
        // 上报 34: focus_max=10.0 (probe `1d00002041`)
        run {
            val w = ServerPb.Writer(); w.f32(3, 10.0f)
            tl.onDataChannelData(ServerPb.propChanged(701, PropId.CAM_FOCUS_RANGE, w.bytes()))
        }
        assertTrue(h.engine.cameraState.focusRangeFromCamera)
        val sentBefore = h.transport.dcSent.size
        h.engine.setFocusValue(12.0f, false)
        assertEquals(sentBefore, h.transport.dcSent.size)
        val bad = h.listener.parameterWriteFailures.last()
        assertEquals("focus", bad.paramKey)
        assertEquals(12.0, bad.targetValue!!, 1e-6)
        assertEquals(0.0, bad.rangeMin!!, 1e-6)
        assertEquals(10.0, bad.rangeMax!!, 1e-6)
        assertEquals(WriteErrorCode.OUT_OF_RANGE, bad.errorCode)
        h.engine.setFocusValue(4.0f, false)
        assertArrayEquals(ProtobufCodec.encodeWriteFocus(42, false, 4.0f, false), h.transport.dcSent.last())
    }
}
