package com.dsh.cinemonitor.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Protobuf 编解码对照测试：测试向量由 iPad 源 `CMProtobufCodec.c` 在宿主机编译运行生成
 * （`app/src/test/resources/protocol_vectors.txt`：55 条 ENC 编码向量 + 48 条 DEC 解码向量）。
 *
 * - ENC：Kotlin 编码器输出必须与 C 编码器逐字节一致；
 * - DEC：Kotlin 解码器对同一输入的完整结构转储必须与 C 解码结果逐字段一致。
 */
class ProtobufCodecVectorTest {

    private data class EncVector(val name: String, val hex: String)
    private data class DecVector(val name: String, val input: ByteArray, val canonical: String, val ok: Boolean)

    private fun loadVectors(): Pair<List<EncVector>, List<DecVector>> {
        val stream = Thread.currentThread().contextClassLoader?.getResourceAsStream("protocol_vectors.txt")
        assertNotNull("protocol_vectors.txt missing", stream)
        val enc = ArrayList<EncVector>()
        val dec = ArrayList<DecVector>()
        val decRegex = Regex("^DEC (\\S+) ([0-9a-f]+) (.*) ok=(\\d)$")
        stream!!.bufferedReader(Charsets.UTF_8).forEachLine { line ->
            if (line.startsWith("ENC ")) {
                val parts = line.split(" ")
                assertEquals(3, parts.size)
                enc.add(EncVector(parts[1], parts[2]))
            } else if (line.startsWith("DEC ")) {
                val m = decRegex.matchEntire(line)
                assertNotNull("bad DEC vector line: $line", m)
                dec.add(
                    DecVector(
                        name = m!!.groupValues[1],
                        input = ProtobufCodec.fromHex(m.groupValues[2]),
                        canonical = m.groupValues[3].removePrefix("@@"),
                        ok = m.groupValues[4] == "1",
                    )
                )
            }
        }
        return enc to dec
    }

    private fun kotlinEncoder(name: String): ByteArray = when (name) {
        "hello_request_ipad" -> ProtobufCodec.encodeHelloRequest(1, "CineMonitor-iPad")
        "hello_request_default" -> ProtobufCodec.encodeHelloRequest(7, "")
        "hello_request_largeid" -> ProtobufCodec.encodeHelloRequest(300, "CineMonitor-Android")
        "heartbeat_request" -> ProtobufCodec.encodeHeartbeatRequest(2)
        "heartbeat_response" -> ProtobufCodec.encodeHeartbeatResponse(3, 42)
        "heartbeat_response_zero" -> ProtobufCodec.encodeHeartbeatResponse(5, 0)
        "disconnect_event" -> ProtobufCodec.encodeDisconnectEvent(4)
        "read_property_battery" -> ProtobufCodec.encodeReadProperty(6, PropId.BATTERY)
        "read_property_lut" -> ProtobufCodec.encodeReadProperty(8, PropId.LUT)
        "read_property_id0" -> ProtobufCodec.encodeReadProperty(0, 5)
        "read_property_largeid" -> ProtobufCodec.encodeReadProperty(300, 5)
        "start_preview_h265_30" -> ProtobufCodec.encodeStartPreview(9, PbCodec.H265_MAIN, 30, 1, 2)
        "start_preview_defaults" -> ProtobufCodec.encodeStartPreview(10, PbCodec.H264, 0, 0, 0)
        "start_preview_60" -> ProtobufCodec.encodeStartPreview(11, PbCodec.H264, 60, 1, 2)
        "stop_preview" -> ProtobufCodec.encodeStopPreview(12)
        "webrtc_sdp_response" -> ProtobufCodec.encodeWebrtcSdpResponse(
            13, 777, "v=0\r\no=- 5 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\n".toByteArray(Charsets.UTF_8)
        )
        "webrtc_sdp_response_empty" -> ProtobufCodec.encodeWebrtcSdpResponse(14, 0, ByteArray(0))
        "start_recording_true" -> ProtobufCodec.encodeStartRecording(15, true)
        "start_recording_false" -> ProtobufCodec.encodeStartRecording(16, false)
        "stop_recording" -> ProtobufCodec.encodeStopRecording(17)
        "pause_recording" -> ProtobufCodec.encodePauseRecording(18)
        "identify" -> ProtobufCodec.encodeIdentify(19)
        "write_iso_auto" -> ProtobufCodec.encodeWriteIso(20, true, 0)
        "write_iso_manual" -> ProtobufCodec.encodeWriteIso(21, false, 800)
        "write_shutter_speed_manual" -> ProtobufCodec.encodeWriteShutterSpeed(22, false, 48)
        "write_shutter_speed_auto" -> ProtobufCodec.encodeWriteShutterSpeed(23, true, 48)
        "write_shutter_speed_zero" -> ProtobufCodec.encodeWriteShutterSpeed(24, false, 0)
        "write_shutter_angle" -> ProtobufCodec.encodeWriteShutterAngle(25, false, 180.0f)
        "write_shutter_angle_auto" -> ProtobufCodec.encodeWriteShutterAngle(26, true, 90.0f)
        "write_wb_manual" -> ProtobufCodec.encodeWriteWhiteBalance(27, false, 5600)
        "write_wb_auto" -> ProtobufCodec.encodeWriteWhiteBalance(28, true, 5600)
        "write_tint_neg" -> ProtobufCodec.encodeWriteTint(29, false, -12)
        "write_tint_zero" -> ProtobufCodec.encodeWriteTint(30, false, 0)
        "write_tint_auto" -> ProtobufCodec.encodeWriteTint(31, true, 5)
        "write_ev_pos" -> ProtobufCodec.encodeWriteExposureComp(32, 1.5f)
        "write_ev_neg" -> ProtobufCodec.encodeWriteExposureComp(33, -0.5f)
        "write_focus_auto" -> ProtobufCodec.encodeWriteFocus(34, true, 0.5f, false)
        "write_focus_manual_locked" -> ProtobufCodec.encodeWriteFocus(35, false, 0.25f, true)
        "write_focus_manual" -> ProtobufCodec.encodeWriteFocus(36, false, 0.0f, false)
        "write_zoom_125" -> ProtobufCodec.encodeWriteZoom(37, 1.25f)
        "write_zoom_05" -> ProtobufCodec.encodeWriteZoom(38, 0.5f)
        "write_active_cam_24" -> ProtobufCodec.encodeWriteActiveCam(39, "Lens24mm", false)
        "write_active_cam_auto" -> ProtobufCodec.encodeWriteActiveCam(40, "LensAuto", true)
        "write_active_cam_empty" -> ProtobufCodec.encodeWriteActiveCam(41, "", false)
        "write_framerate_ntsc" -> ProtobufCodec.encodeWriteFramerate(42, 30000, 1001)
        "write_framerate_25_den0" -> ProtobufCodec.encodeWriteFramerate(43, 25, 0)
        "write_poi_af" -> ProtobufCodec.encodeWritePoi(44, PoiType.SINGLE_SHOT_AF, 0.5f, 0.25f)
        "write_poi_lock" -> ProtobufCodec.encodeWritePoi(45, PoiType.LOCK_AE_AF, 0.0f, 1.0f)
        "write_stab_1" -> ProtobufCodec.encodeWriteStabilization(46, 1)
        "write_stab_neg" -> ProtobufCodec.encodeWriteStabilization(47, -1)
        "write_light_on" -> ProtobufCodec.encodeWriteLight(48, true, 50)
        "write_light_off" -> ProtobufCodec.encodeWriteLight(49, false, 0)
        "write_lut_display" -> ProtobufCodec.encodeWriteLut(50, "Film.cube", true, false)
        "write_lut_empty" -> ProtobufCodec.encodeWriteLut(52, "", false, false)
        "write_lut_both" -> ProtobufCodec.encodeWriteLut(53, "A", true, true)
        else -> error("unknown enc vector: $name")
    }

    @Test
    fun allEncoderVectorsMatchCByteForByte() {
        val (enc, _) = loadVectors()
        assertEquals("expected 55 encoder vectors", 55, enc.size)
        for (v in enc) {
            val actual = ProtobufCodec.toHex(kotlinEncoder(v.name))
            assertEquals("encoder mismatch for ${v.name}", v.hex, actual)
        }
    }

    @Test
    fun allDecoderVectorsMatchCFieldByField() {
        val (_, dec) = loadVectors()
        assertEquals("expected 48 decoder vectors", 48, dec.size)
        for (v in dec) {
            assertTrue("all vectors expected ok=1 (${v.name})", v.ok)
            val msgs = ProtobufCodec.decodeSubordinateMessages(v.input)
            val actual = msgs.joinToString("#") { canonical(it) }
            assertEquals("decoder mismatch for ${v.name}", v.canonical, actual)
        }
    }

    // ---- P1-14 / P2-4 新增编解码向量（对照 iPad cm_pb_* 与设备实测属性矩阵）----

    private fun decodeProp(propId: Int, valueHex: String): PbProperty {
        val value = ProtobufCodec.fromHex(valueHex)
        val msg = ProtobufCodec.decodeSubordinateMessages(ServerPb.readPropResp(1, propId, value)).single()
        val prop = msg.property
        assertNotNull("property missing for $propId", prop)
        assertEquals(propId, prop!!.id)
        assertTrue(prop.hasValue)
        return prop
    }

    @Test
    fun extendedPropertyDecodeGoldenVectors() {
        // 16 CAM_STABILIZATION 读 0801 → level=1
        assertEquals(1, decodeProp(PropId.CAM_STABILIZATION, "0801").stabilizationLevel)

        // 32 CAM_STABILIZATION_VALUES 0a084c656e7332356d6d12020102 → ["Lens25mm"], [1,2]
        val stabVals = decodeProp(PropId.CAM_STABILIZATION_VALUES, "0a084c656e7332356d6d12020102")
        assertEquals("Lens25mm", stabVals.stabilizationLensName)
        assertEquals(listOf(1, 2), stabVals.stabilizationValues)
        // 非 packed 重复 varint 也兼容
        assertEquals(listOf(1, 2), decodeProp(PropId.CAM_STABILIZATION_VALUES, "10011002").stabilizationValues)

        // 31 CAM_APERTURE_VALUES 0a084c656e7332356d6d1204b81ee53f → "Lens25mm", [1.79]
        val apVals = decodeProp(PropId.CAM_APERTURE_VALUES, "0a084c656e7332356d6d1204b81ee53f")
        assertEquals("Lens25mm", apVals.apertureLensName)
        assertEquals(listOf(1.79f), apVals.apertureValues)
        // 非 packed float32
        assertEquals(listOf(1.79f), decodeProp(PropId.CAM_APERTURE_VALUES, "15b81ee53f").apertureValues)

        // 40 CAM_LIGHT 读 1832 → enabled=false, value=50
        val light = decodeProp(PropId.CAM_LIGHT, "1832")
        assertFalse(light.lightEnabled)
        assertEquals(50, light.lightValue)
        // 写 enabled=true,value=50 → 08011832（字段升序）；enabled=false,value=50 → 1832
        assertEquals("0a0f083c320b0a090828c2020408011832", ProtobufCodec.toHex(ProtobufCodec.encodeWriteLight(60, true, 50)))
        assertEquals("0a0d083d32090a070828c202021832", ProtobufCodec.toHex(ProtobufCodec.encodeWriteLight(61, false, 50)))

        // 37 CAM_ZOOM_TRANSITION 0d0000803f → 1.0f
        assertEquals(1.0f, decodeProp(PropId.CAM_ZOOM_TRANSITION, "0d0000803f").zoomTransition)

        // 38 AVAILABLE_AUTO_EXPOSURE_PREFERENCES 0a0103 → [3]
        assertEquals(listOf(3), decodeProp(PropId.AVAILABLE_AUTO_EXPOSURE_PREFERENCES, "0a0103").autoExposurePreferences)
        // 39 CAM_AUTO_EXPOSURE_PREFERENCE 0803 → 3
        assertEquals(3, decodeProp(PropId.CAM_AUTO_EXPOSURE_PREFERENCE, "0803").autoExposurePreference)

        // 19 RECORDING_FORMAT 08801e10f0101801 → 3840,2160,colorSpace=1,openGate=false
        val fmt = decodeProp(PropId.RECORDING_FORMAT, "08801e10f0101801")
        assertEquals(3840, fmt.width)
        assertEquals(2160, fmt.height)
        assertEquals(1, fmt.colorSpace)
        assertFalse(fmt.isOpenGate)

        // 24 AUDIO_SOURCE 0a0744656661756c741002 → Default, 2
        val audio = decodeProp(PropId.AUDIO_SOURCE, "0a0744656661756c741002")
        assertEquals("Default", audio.audioSourceName)
        assertEquals(2, audio.audioNumChannels)

        // 17 CAM_FOCUS_MARKERS 0d0000003f2802 → 0.5, 2
        val fm = decodeProp(PropId.CAM_FOCUS_MARKERS, "0d0000003f2802")
        assertEquals(0.5f, fm.focusMarkerPos)
        assertEquals(2, fm.focusMarkerState)

        // 20 STATE 0802 → 2
        assertEquals(2, decodeProp(PropId.STATE, "0802").stateCode)

        // 35/36/43/44 空值（实测空）→ 安全解析，hasValue=true，无字段
        val presets = decodeProp(PropId.AVAILABLE_SETTINGS_PRESETS, "")
        assertTrue(presets.settingsPresets.isEmpty())
        val preset = decodeProp(PropId.SETTINGS_PRESET, "")
        assertEquals("", preset.settingsPreset)
        assertTrue(decodeProp(PropId.CONTINUOUS_RECORDING, "").hasValue)
        assertTrue(decodeProp(PropId.FLICKER_FREE_SHUTTER, "").hasValue)

        // 29 CAM_SHUTTER_RANGE 实测 `0a084c656e7332356d6d1204080110181a05080110c03e` → 1/24 .. 1/8000
        val shRange = decodeProp(PropId.CAM_SHUTTER_RANGE, "0a084c656e7332356d6d1204080110181a05080110c03e")
        assertEquals(24, shRange.shutterMin.den)
        assertEquals(8000, shRange.shutterMax.den)

        // 28 CAM_FRAME_RATE_RANGE 实测含 lens 名 f1 与 packed f4 列表
        val fpsRange = decodeProp(
            PropId.CAM_FRAME_RATE_RANGE,
            "0a084c656e7332356d6d1204080c10011a04083c10012204080c10012204080d1001",
        )
        assertEquals(12, fpsRange.fpsMin.num)
        assertEquals(1, fpsRange.fpsMin.den)
        assertEquals(60, fpsRange.fpsMax.num)
        assertEquals(listOf(PbRational(12, 1), PbRational(13, 1)), fpsRange.fpsValues)
    }

    @Test
    fun newWriteEncodersMatchGoldenWireVectors() {
        // P2-4 CAM_APERTURE(33) field1 float32 1.79
        assertEquals(
            "0a10083c320c0a0a08218a02050db81ee53f",
            ProtobufCodec.toHex(ProtobufCodec.encodeWriteAperture(60, 1.79f)),
        )
        assertEquals(
            "0a10083d320c0a0a08218a02050d33333340",
            ProtobufCodec.toHex(ProtobufCodec.encodeWriteAperture(61, 2.8f)),
        )
        // P2-4 CAM_AUTO_EXPOSURE_PREFERENCE(39) field1 varint 3
        assertEquals(
            "0a0d083d32090a070827ba02020803",
            ProtobufCodec.toHex(ProtobufCodec.encodeWriteAutoExposurePreference(61, 3)),
        )
    }

    @Test
    fun encodeWriteIsoMatchesIPadCByteForByte() {
        // 与 iPad cm_pb_encode_write_iso 生成的现有向量（ENC write_iso_auto / write_iso_manual）一致
        assertEquals("0a0c081432080a06080842020801", ProtobufCodec.toHex(ProtobufCodec.encodeWriteIso(20, true, 0)))
        assertEquals("0a0f0815320b0a0908084205080210a006", ProtobufCodec.toHex(ProtobufCodec.encodeWriteIso(21, false, 800)))
        // 边界值：编码器只按传入值编码（不 clamp）
        assertEquals("0a0e083c320a0a080808420408021032", ProtobufCodec.toHex(ProtobufCodec.encodeWriteIso(60, false, 50)))
        assertEquals("0a0f083d320b0a09080842050802108019", ProtobufCodec.toHex(ProtobufCodec.encodeWriteIso(61, false, 3200)))
        assertEquals("0a0f083e320b0a09080842050802108c19", ProtobufCodec.toHex(ProtobufCodec.encodeWriteIso(62, false, 3212)))
        assertEquals("0a0f083f320b0a09080842050802108064", ProtobufCodec.toHex(ProtobufCodec.encodeWriteIso(63, false, 12800)))
        // AUTO 只写 metering，忽略 iso 值
        assertEquals("0a0c081432080a06080842020801", ProtobufCodec.toHex(ProtobufCodec.encodeWriteIso(20, true, 3212)))
    }

    @Test
    fun clampIsoToRangePureFunction() {
        assertEquals(50, ProtobufCodec.clampIsoToRange(10, 50, 3200))
        assertEquals(3200, ProtobufCodec.clampIsoToRange(6400, 50, 3200))
        assertEquals(800, ProtobufCodec.clampIsoToRange(800, 50, 3200))
        // 范围无效（未收到 27）不钳制，由引擎按范围未就绪拒绝
        assertEquals(800, ProtobufCodec.clampIsoToRange(800, 0, 0))
        assertEquals(800, ProtobufCodec.clampIsoToRange(800, 3200, 50))
    }

    @Test
    fun malformedInputStopsGracefully() {
        // 截断的顶层消息不应抛异常
        val msgs = ProtobufCodec.decodeSubordinateMessages(ProtobufCodec.fromHex("0a7f081b"))
        assertEquals(0, msgs.size)
        assertEquals(0, ProtobufCodec.decodeSubordinateMessages(ByteArray(0)).size)
        // 非 field1 顶层字段被跳过
        val skipped = ProtobufCodec.decodeSubordinateMessages(ProtobufCodec.fromHex("0801"))
        assertEquals(0, skipped.size)
    }

    // ---- 与 C 侧 dump_cb2/dump_property 严格一致的规范化文本 ----

    private fun hex(bytes: ByteArray): String = ProtobufCodec.toHex(bytes)

    private fun fbits(f: Float): String = String.format(java.util.Locale.US, "%08x", java.lang.Float.floatToRawIntBits(f))

    private fun canonical(m: PbSubordinateMessage): String {
        val sb = StringBuilder()
        sb.append("mid=").append(m.messageId)
        sb.append(",cmid=").append(m.controllerMessageId)
        sb.append(",kind=").append(m.kind)
        sb.append(",app=").append(m.appName).append('|').append(m.appVersion).append('|').append(m.deviceModel)
        sb.append(",codecs=[")
        m.codecs.forEachIndexed { i, c -> if (i > 0) sb.append(','); sb.append(c) }
        sb.append(']')
        sb.append(",status=").append(m.statusCode)
        sb.append(",frames=").append(m.framesDropped)
        sb.append(",sdp=").append(m.sdp?.let { hex(it) } ?: "-")
        sb.append(",prop=").append(m.property?.let { canonicalProp(it) } ?: "-")
        return sb.toString()
    }

    private fun canonicalProp(p: PbProperty): String {
        val sb = StringBuilder()
        sb.append("id=").append(p.id).append(",hv=").append(if (p.hasValue) 1 else 0)
        sb.append(",batt=").append(fbits(p.batteryPercentage))
        sb.append(",stg=").append(p.storageName).append('|').append(if (p.storageIsInternal) 1 else 0)
            .append('|').append(p.storageTotalBytes).append('|').append(p.storageFreeBytes)
            .append('|').append(p.storageRuntimeSecs)
        sb.append(",acam=").append(p.activeCamId).append('|').append(if (p.activeCamIsAuto) 1 else 0)
            .append('|').append(if (p.activeCamIsDisabled) 1 else 0)
        sb.append(",fps=").append(p.playbackFps.num).append(',').append(p.playbackFps.den)
        sb.append(",offspeed=").append(if (p.offSpeedEnabled) 1 else 0).append(',')
            .append(p.offSpeedFps.num).append(',').append(p.offSpeedFps.den)
        sb.append(",sh=").append(p.shutterMetering).append(',').append(if (p.hasShutterSpeed) 1 else 0).append(',')
            .append(p.shutterSpeed.num).append(',').append(p.shutterSpeed.den).append(',')
            .append(if (p.hasShutterAngle) 1 else 0).append(',').append(fbits(p.shutterAngle))
        sb.append(",iso=").append(p.isoMetering).append(',').append(p.iso)
        sb.append(",ev=").append(p.evMetering).append(',').append(fbits(p.exposureCompStops)).append(',')
            .append(if (p.evBiasEnabled) 1 else 0)
        sb.append(",wb=").append(p.wbMetering).append(',').append(p.whiteBalanceKelvin)
        sb.append(",tint=").append(p.tintMetering).append(',').append(p.tint)
        sb.append(",foc=").append(if (p.focusIsAuto) 1 else 0).append(',').append(if (p.hasFocusValue) 1 else 0)
            .append(',').append(fbits(p.focusValue)).append(',').append(if (p.focusIsLocked) 1 else 0)
        sb.append(",zoom=").append(fbits(p.zoomFactor))
        sb.append(",ori=").append(p.orientation).append(',').append(if (p.isVerticalVideo) 1 else 0)
        sb.append(",stab=").append(p.stabilizationLevel)
        sb.append(",rec=").append(if (p.isRecording) 1 else 0).append(',').append(if (p.isWritingToStorage) 1 else 0)
            .append(',').append(if (p.isRecordingPaused) 1 else 0).append(',').append(p.timecodeMode).append(',')
            .append(if (p.hasSystemTimecode) 1 else 0).append(',').append(p.systemTimecode.seconds).append(',')
            .append(p.systemTimecode.frameCount).append(',').append(if (p.hasRecordedDuration) 1 else 0).append(',')
            .append(p.recordedDuration.seconds).append(',').append(p.recordedDuration.frameCount)
        sb.append(",fmt=").append(p.width).append(',').append(p.height).append(',').append(p.colorSpace).append(',')
            .append(if (p.isOpenGate) 1 else 0)
        sb.append(",cams=[")
        for (c in p.cameras) {
            sb.append(c.id).append('~').append(c.lensType).append('~').append(c.focalLengthMm).append('~')
                .append(fbits(c.opticalZoomFactor)).append('~').append(fbits(c.maxAperture)).append('~')
                .append(fbits(c.zoomMin)).append('~').append(fbits(c.zoomMax)).append('~')
                .append(if (c.isDisabled) 1 else 0).append('~').append(if (c.isUnavailable) 1 else 0).append(';')
        }
        sb.append("],camsAuto=").append(if (p.availableCamsAutoSupported) 1 else 0)
        sb.append(",audio=").append(p.audioSourceName).append('|').append(p.audioNumChannels)
        sb.append(",wbR=").append(p.wbMin).append(',').append(p.wbMax)
        sb.append(",tintR=").append(p.tintMin).append(',').append(p.tintMax)
        sb.append(",isoR=").append(p.isoMin).append(',').append(p.isoMax)
        sb.append(",fpsR=").append(p.fpsMin.num).append(',').append(p.fpsMin.den).append(',')
            .append(p.fpsMax.num).append(',').append(p.fpsMax.den).append(",[")
        for (r in p.fpsValues) sb.append(r.num).append('/').append(r.den).append(';')
        sb.append(']')
        sb.append(",shR=").append(p.shutterMin.num).append(',').append(p.shutterMin.den).append(',')
            .append(p.shutterMax.num).append(',').append(p.shutterMax.den)
        sb.append(",evR=").append(fbits(p.evMin)).append(',').append(fbits(p.evMax))
        sb.append(",focR=").append(fbits(p.focusMin)).append(',').append(fbits(p.focusMax))
        sb.append(",ap=").append(fbits(p.aperture))
        sb.append(",light=").append(if (p.lightEnabled) 1 else 0).append(',').append(p.lightValue)
        sb.append(",luts=[")
        for (l in p.availableLuts) sb.append(l).append(';')
        sb.append("],lut=").append(p.selectedLut).append('|').append(if (p.isDisplayLut) 1 else 0).append('|')
            .append(if (p.isRecordLut) 1 else 0)
        return sb.toString()
    }
}
