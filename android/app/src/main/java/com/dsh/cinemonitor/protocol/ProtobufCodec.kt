package com.dsh.cinemonitor.protocol

import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlin.math.min

/**
 * Protobuf v5.0 常量/数据结构（与 `CMProtobufCodec.h` 逐字段一致）。
 *
 * 所有 wire 值直接取自 iPad 版 `app/src/main/cpp/protocol/CMProtobufCodec.h`（与 iOS 源 `CMProtobufCodec.h` 完全相同）。
 */
object PbCodec {
    const val UNSPECIFIED = 0
    const val H264 = 1
    const val H265_MAIN = 2
    const val H265_MAIN_10 = 3
    const val H265_MAIN_422_10 = 4
}

object PbMetering {
    const val UNSPECIFIED = 0
    const val AUTO = 1
    const val MANUAL = 2
    const val LOCKED = 3
}

/** cm_pb_property_id_t（44 项属性）。 */
object PropId {
    const val UNSPECIFIED = 0
    const val SLATE = 2
    const val BATTERY = 3
    const val ACTIVE_STORAGE = 4
    const val ACTIVE_CAM = 5
    const val CAM_FRAMERATE = 6
    const val CAM_SHUTTER = 7
    const val CAM_SENSIBILITY = 8
    const val CAM_EXPOSURE_COMP = 9
    const val CAM_WHITE_BALANCE = 10
    const val CAM_TINT = 11
    const val CAM_FOCUS = 12
    const val CAM_ZOOM = 13
    const val CAM_POINT_OF_INTEREST = 14
    const val CAM_ORIENTATION = 15
    const val CAM_STABILIZATION = 16
    const val CAM_FOCUS_MARKERS = 17
    const val RECORDING_STATE = 18
    const val RECORDING_FORMAT = 19
    const val STATE = 20
    const val CLOUD_STATE = 21
    const val AVAILABLE_CAMS = 22
    const val PREVIEW_VISIBILITY = 23
    const val AUDIO_SOURCE = 24
    const val CAM_WHITE_BALANCE_RANGE = 25
    const val CAM_TINT_RANGE = 26
    const val CAM_SENSIBILITY_RANGE = 27
    const val CAM_FRAME_RATE_RANGE = 28
    const val CAM_SHUTTER_RANGE = 29
    const val CAM_EXPOSURE_COMP_RANGE = 30
    const val CAM_APERTURE_VALUES = 31
    const val CAM_STABILIZATION_VALUES = 32
    const val CAM_APERTURE = 33
    const val CAM_FOCUS_RANGE = 34
    const val AVAILABLE_SETTINGS_PRESETS = 35
    const val SETTINGS_PRESET = 36
    const val CAM_ZOOM_TRANSITION = 37
    const val AVAILABLE_AUTO_EXPOSURE_PREFERENCES = 38
    const val CAM_AUTO_EXPOSURE_PREFERENCE = 39
    const val CAM_LIGHT = 40
    const val AVAILABLE_LUTS = 41
    const val LUT = 42
    const val CONTINUOUS_RECORDING = 43
    const val FLICKER_FREE_SHUTTER = 44
}

/** cm_pb_subordinate_kind_t（SubordinateMessages 子消息种类）。 */
object SubKind {
    const val NONE = 0
    const val HELLO_RESPONSE = 3
    const val DISCONNECT_EVENT = 4
    const val ERROR_EVENT = 5
    const val READ_PROPERTY_RESPONSE = 6
    const val WRITE_PROPERTY_RESPONSE = 7
    const val PROPERTY_CHANGED_EVENT = 8
    const val START_PREVIEW_RESPONSE = 9
    const val STOP_PREVIEW_RESPONSE = 10
    const val START_RECORDING_RESPONSE = 11
    const val STOP_RECORDING_RESPONSE = 12
    const val HEARTBEAT_REQUEST = 13
    const val HEARTBEAT_RESPONSE = 14
    const val WEBRTC_SDP_REQUEST = 15
    const val WEBRTC_SDP_RESPONSE = 16
    const val FRAMES_DROPPED_EVENT = 18
    const val IDENTIFY_RESPONSE = 19
    const val PAUSE_RECORDING_RESPONSE = 23
}

/** cm_pb_poi_type_t。 */
object PoiType {
    const val SINGLE_SHOT_AE = 1
    const val SINGLE_SHOT_AF = 2
    const val SINGLE_SHOT_AE_AF = 3
    const val LOCK_AE_AF = 4
    const val LOCK_WB = 5
}

data class PbRational(val num: Int = 0, val den: Int = 0)

data class PbTimecode(val seconds: Long = 0L, val frameCount: Long = 0L)

data class PbCameraInfo(
    val id: String = "",
    val lensType: Int = 0,
    val focalLengthMm: Int = 0,
    val opticalZoomFactor: Float = 0f,
    val maxAperture: Float = 0f,
    val zoomMin: Float = 0f,
    val zoomMax: Float = 0f,
    val isDisabled: Boolean = false,
    val isUnavailable: Boolean = false,
)

/** 解码后的 `cm_pb_property_t`（`hasValue` 对应 C 的 `has_value`）。 */
data class PbProperty(
    val id: Int = PropId.UNSPECIFIED,
    val hasValue: Boolean = false,

    // Battery (3)
    val batteryPercentage: Float = 0f,

    // ActiveStorage (4)
    val storageName: String = "",
    val storageIsInternal: Boolean = false,
    val storageTotalBytes: Long = 0L,
    val storageFreeBytes: Long = 0L,
    val storageRuntimeSecs: Long = 0L,

    // ActiveCam (5)
    val activeCamId: String = "",
    val activeCamIsAuto: Boolean = false,
    val activeCamIsDisabled: Boolean = false,

    // Framerate (6)
    val playbackFps: PbRational = PbRational(),
    val offSpeedEnabled: Boolean = false,
    val offSpeedFps: PbRational = PbRational(),

    // Shutter (7)
    val shutterMetering: Int = PbMetering.UNSPECIFIED,
    val hasShutterSpeed: Boolean = false,
    val shutterSpeed: PbRational = PbRational(),
    val hasShutterAngle: Boolean = false,
    val shutterAngle: Float = 0f,

    // ISO (8)
    val isoMetering: Int = PbMetering.UNSPECIFIED,
    val iso: Int = 0,

    // Exposure Comp (9)
    val evMetering: Int = PbMetering.UNSPECIFIED,
    val exposureCompStops: Float = 0f,
    val evBiasEnabled: Boolean = false,

    // White Balance (10)
    val wbMetering: Int = PbMetering.UNSPECIFIED,
    val whiteBalanceKelvin: Int = 0,

    // Tint (11)
    val tintMetering: Int = PbMetering.UNSPECIFIED,
    val tint: Int = 0,

    // Focus (12)
    val focusIsAuto: Boolean = false,
    val hasFocusValue: Boolean = false,
    val focusValue: Float = 0f,
    val focusIsLocked: Boolean = false,

    // Zoom (13)
    val zoomFactor: Float = 0f,

    // Orientation (15)
    val orientation: Int = 0,
    val isVerticalVideo: Boolean = false,

    // Stabilization (16)
    val stabilizationLevel: Int = 0,

    // Recording State (18)
    val isRecording: Boolean = false,
    val isWritingToStorage: Boolean = false,
    val isRecordingPaused: Boolean = false,
    val timecodeMode: Int = 0,
    val hasSystemTimecode: Boolean = false,
    val systemTimecode: PbTimecode = PbTimecode(),
    val hasRecordedDuration: Boolean = false,
    val recordedDuration: PbTimecode = PbTimecode(),

    // Recording Format (19)
    val width: Int = 0,
    val height: Int = 0,
    val colorSpace: Int = 0,
    val isOpenGate: Boolean = false,

    // Available Cams (22)
    val cameras: List<PbCameraInfo> = emptyList(),
    val availableCamsAutoSupported: Boolean = false,

    // Audio Source (24)
    val audioSourceName: String = "",
    val audioNumChannels: Int = 0,

    // Ranges (25..30, 34)
    val wbMin: Int = 0,
    val wbMax: Int = 0,
    val tintMin: Int = 0,
    val tintMax: Int = 0,
    val isoMin: Int = 0,
    val isoMax: Int = 0,
    val fpsMin: PbRational = PbRational(),
    val fpsMax: PbRational = PbRational(),
    val fpsValues: List<PbRational> = emptyList(),
    val shutterMin: PbRational = PbRational(),
    val shutterMax: PbRational = PbRational(),
    val evMin: Float = 0f,
    val evMax: Float = 0f,
    val focusMin: Float = 0f,
    val focusMax: Float = 0f,

    // Aperture (33)
    val aperture: Float = 0f,

    // Light (40)
    val lightEnabled: Boolean = false,
    val lightValue: Int = 0,

    // Available LUTs (41)
    val availableLuts: List<String> = emptyList(),

    // LUT (42)
    val selectedLut: String = "",
    val isDisplayLut: Boolean = false,
    val isRecordLut: Boolean = false,

    // ---- P2-4 扩展属性（契约 §6 属性矩阵）----
    // Focus Markers (17)
    val focusMarkerPos: Float = 0f,
    val focusMarkerState: Int = 0,

    // State (20)
    val stateCode: Int = 0,

    // Aperture Values (31): f1 lens name, f2 packed float32 values
    val apertureLensName: String = "",
    val apertureValues: List<Float> = emptyList(),

    // Stabilization Values (32): f1 lens name, f2 packed varint levels
    val stabilizationLensName: String = "",
    val stabilizationValues: List<Int> = emptyList(),

    // Available Settings Presets (35): repeated string
    val settingsPresets: List<String> = emptyList(),

    // Settings Preset (36): f1 string
    val settingsPreset: String = "",

    // Zoom Transition (37): f1 float32
    val zoomTransition: Float = 0f,

    // Available Auto Exposure Preferences (38): f1 packed varint
    val autoExposurePreferences: List<Int> = emptyList(),

    // Auto Exposure Preference (39): f1 varint
    val autoExposurePreference: Int = 0,
)

/** 解码后的 `cm_pb_subordinate_msg_t`。 */
data class PbSubordinateMessage(
    val messageId: Long = 0L,
    val controllerMessageId: Long = 0L,
    val kind: Int = SubKind.NONE,
    val appName: String = "",
    val appVersion: String = "",
    val deviceModel: String = "",
    val codecs: List<Int> = emptyList(),
    val statusCode: Int = 0,
    /** 等价 C 的 `has_property`：null 表示未携带属性。 */
    val property: PbProperty? = null,
    /** 等价 C 的 `sdp_ptr/sdp_len`（原始 UTF-8 字节，可能为空数组）；null 表示未携带。 */
    val sdp: ByteArray? = null,
    val framesDropped: Long = 0L,
)

/**
 * Blackmagic Camera Remote Protocol v5.0 的 Protobuf v3 wire-format 编解码器（纯 Kotlin，无 Android 依赖）。
 *
 * 与 iPad 版 `CMProtobufCodec.c` 逐字段、逐字节一致：
 * - 编码器 26 个函数均包装为 `ControllerMessages { repeated ControllerMessage messages = 1 }`；
 * - 解码器 [decodeSubordinateMessages] 等价 `cm_pb_decode_subordinate_messages`；
 * - 未知字段按 wire type 跳过；varint 最多 10 字节且第 10 字节 > 1 视为溢出失败；
 * - 字符串字段按 C 固定缓冲上限（64/32 字节，含 NUL）截断；重复项上限 codecs 8 / cameras 8 / luts 16 / fpsValues 16。
 */
object ProtobufCodec {

    private const val WT_VARINT = 0
    private const val WT_64BIT = 1
    private const val WT_LEN = 2
    private const val WT_32BIT = 5

    private const val CAP_64 = 64
    private const val CAP_32 = 32

    // =========================================================================
    // Writer
    // =========================================================================

    private class PbWriter(initial: Int = 64) {
        private val out = ByteArrayOutputStream(initial)

        fun writeRaw(bytes: ByteArray) {
            out.write(bytes)
        }

        fun writeVarint(value: Long) {
            var v = value
            while ((v and 0x7FL.inv()) != 0L) {
                out.write(((v and 0x7F).toInt()) or 0x80)
                v = v ushr 7
            }
            out.write(v.toInt() and 0xFF)
        }

        fun writeTag(field: Int, wireType: Int) {
            writeVarint(((field shl 3) or (wireType and 7)).toLong())
        }

        fun writeUint64(field: Int, value: Long) {
            writeTag(field, WT_VARINT)
            writeVarint(value)
        }

        /** C `pb_write_int32`：tag + `(uint64_t)(int64_t)v`（负数按 64 位符号扩展 → 10 字节）。 */
        fun writeInt32(field: Int, value: Int) {
            writeTag(field, WT_VARINT)
            writeVarint(value.toLong())
        }

        fun writeFloat(field: Int, value: Float) {
            val bits = java.lang.Float.floatToRawIntBits(value)
            writeTag(field, WT_32BIT)
            out.write(bits and 0xFF)
            out.write((bits ushr 8) and 0xFF)
            out.write((bits ushr 16) and 0xFF)
            out.write((bits ushr 24) and 0xFF)
        }

        fun writeLenBytes(field: Int, bytes: ByteArray) {
            writeTag(field, WT_LEN)
            writeVarint(bytes.size.toLong())
            out.write(bytes)
        }

        fun writeLenBytes(field: Int, bytes: ByteArray, offset: Int, length: Int) {
            writeTag(field, WT_LEN)
            writeVarint(length.toLong())
            out.write(bytes, offset, length)
        }

        fun writeString(field: Int, s: String?) {
            if (s == null) return
            val bytes = s.toByteArray(Charsets.UTF_8)
            if (bytes.isEmpty()) return
            writeLenBytes(field, bytes)
        }

        fun writeRational(field: Int, num: Int, den: Int) {
            val sub = PbWriter(8)
            if (num != 0) sub.writeUint64(1, num.toLong() and 0xFFFFFFFFL)
            if (den != 0) sub.writeUint64(2, den.toLong() and 0xFFFFFFFFL)
            writeLenBytes(field, sub.toByteArray())
        }

        fun toByteArray(): ByteArray = out.toByteArray()
    }

    /**
     * 包装 `ControllerMessage` 进 `ControllerMessages`。
     * 对齐 `wrap_controller_msg`：msg_id 非 0 才写 field 1；has_sub_id 为 true 时即使 sub_id==0 也写 field 2；
     * oneof 字段即使 body 为空也写 tag+len(0)。
     */
    private fun wrapControllerMsg(
        msgId: Long,
        hasSubId: Boolean,
        subId: Long,
        oneofField: Int,
        body: ByteArray,
    ): ByteArray {
        val cm = PbWriter(32 + body.size)
        if (msgId != 0L) cm.writeUint64(1, msgId)
        if (hasSubId) cm.writeUint64(2, subId)
        cm.writeLenBytes(oneofField, body)
        val out = PbWriter(36 + body.size)
        out.writeLenBytes(1, cm.toByteArray())
        return out.toByteArray()
    }

    private fun wrapWriteProperty(msgId: Long, propId: Int, value: ByteArray): ByteArray {
        val prop = PbWriter(16 + value.size)
        prop.writeUint64(1, propId.toLong())
        prop.writeLenBytes(propId, value)
        val req = PbWriter(24 + value.size)
        req.writeLenBytes(1, prop.toByteArray())
        return wrapControllerMsg(msgId, false, 0L, 6, req.toByteArray())
    }

    // =========================================================================
    // Encoders（与 CMProtobufCodec.c 的 26 个 cm_pb_encode_* 一一对应）
    // =========================================================================

    fun encodeHelloRequest(msgId: Long, deviceModel: String?): ByteArray {
        val app = PbWriter(64)
        app.writeString(1, "Blackmagic Camera")
        app.writeString(2, "3.5.0")
        app.writeUint64(3, 1L) // APP_PLATFORM_IOS = 1
        app.writeString(4, "10.3.3")
        app.writeString(5, if (!deviceModel.isNullOrEmpty()) deviceModel else "iPad Pro")
        app.writeString(6, "en")
        val req = PbWriter(80)
        req.writeLenBytes(1, app.toByteArray())
        return wrapControllerMsg(msgId, false, 0L, 3, req.toByteArray())
    }

    fun encodeHeartbeatRequest(msgId: Long): ByteArray =
        wrapControllerMsg(msgId, false, 0L, 11, ByteArray(0))

    fun encodeHeartbeatResponse(msgId: Long, subMsgId: Long): ByteArray =
        wrapControllerMsg(msgId, true, subMsgId, 12, ByteArray(0))

    fun encodeDisconnectEvent(msgId: Long): ByteArray =
        wrapControllerMsg(msgId, false, 0L, 4, ByteArray(0))

    fun encodeReadProperty(msgId: Long, propId: Int): ByteArray {
        val req = PbWriter(8)
        req.writeUint64(1, propId.toLong())
        return wrapControllerMsg(msgId, false, 0L, 5, req.toByteArray())
    }

    fun encodeStartPreview(
        msgId: Long,
        codec: Int,
        fpsNum: Int,
        fpsDen: Int,
        audioChannels: Int,
    ): ByteArray {
        val req = PbWriter(32)
        req.writeUint64(1, codec.toLong())
        // frame_rate is MANDATORY (omitting crashes Blackmagic Camera app)
        req.writeRational(2, if (fpsNum != 0) fpsNum else 30, if (fpsDen != 0) fpsDen else 1)
        if (audioChannels > 0) {
            req.writeUint64(3, audioChannels.toLong() and 0xFFFFFFFFL)
        }
        return wrapControllerMsg(msgId, false, 0L, 7, req.toByteArray())
    }

    fun encodeStopPreview(msgId: Long): ByteArray =
        wrapControllerMsg(msgId, false, 0L, 8, ByteArray(0))

    fun encodeWebrtcSdpResponse(msgId: Long, subMsgId: Long, sdp: ByteArray): ByteArray {
        val resp = PbWriter(16 + sdp.size)
        resp.writeLenBytes(1, sdp)
        return wrapControllerMsg(msgId, true, subMsgId, 14, resp.toByteArray())
    }

    fun encodeStartRecording(msgId: Long, dimScreen: Boolean): ByteArray {
        val req = PbWriter(8)
        if (dimScreen) req.writeUint64(1, 1L)
        return wrapControllerMsg(msgId, false, 0L, 9, req.toByteArray())
    }

    fun encodeStopRecording(msgId: Long): ByteArray =
        wrapControllerMsg(msgId, false, 0L, 10, ByteArray(0))

    fun encodePauseRecording(msgId: Long): ByteArray =
        wrapControllerMsg(msgId, false, 0L, 19, ByteArray(0))

    fun encodeIdentify(msgId: Long): ByteArray =
        wrapControllerMsg(msgId, false, 0L, 16, ByteArray(0))

    fun encodeWriteIso(msgId: Long, isAuto: Boolean, iso: Int): ByteArray {
        val v = PbWriter(16)
        v.writeUint64(1, (if (isAuto) PbMetering.AUTO else PbMetering.MANUAL).toLong())
        if (!isAuto) v.writeUint64(2, iso.toLong() and 0xFFFFFFFFL)
        return wrapWriteProperty(msgId, PropId.CAM_SENSIBILITY, v.toByteArray())
    }

    fun encodeWriteShutterSpeed(msgId: Long, isAuto: Boolean, den: Int): ByteArray {
        val v = PbWriter(24)
        v.writeUint64(1, (if (isAuto) PbMetering.AUTO else PbMetering.MANUAL).toLong())
        if (!isAuto && den > 0) v.writeRational(2, 1, den)
        return wrapWriteProperty(msgId, PropId.CAM_SHUTTER, v.toByteArray())
    }

    fun encodeWriteShutterAngle(msgId: Long, isAuto: Boolean, angleDeg: Float): ByteArray {
        val v = PbWriter(16)
        v.writeUint64(1, (if (isAuto) PbMetering.AUTO else PbMetering.MANUAL).toLong())
        if (!isAuto) v.writeFloat(3, angleDeg)
        return wrapWriteProperty(msgId, PropId.CAM_SHUTTER, v.toByteArray())
    }

    fun encodeWriteWhiteBalance(msgId: Long, isAuto: Boolean, kelvin: Int): ByteArray {
        val v = PbWriter(16)
        v.writeUint64(1, (if (isAuto) PbMetering.AUTO else PbMetering.MANUAL).toLong())
        if (!isAuto) v.writeUint64(2, kelvin.toLong() and 0xFFFFFFFFL)
        return wrapWriteProperty(msgId, PropId.CAM_WHITE_BALANCE, v.toByteArray())
    }

    fun encodeWriteTint(msgId: Long, isAuto: Boolean, tint: Int): ByteArray {
        val v = PbWriter(16)
        v.writeUint64(1, (if (isAuto) PbMetering.AUTO else PbMetering.MANUAL).toLong())
        if (!isAuto) v.writeInt32(2, tint)
        return wrapWriteProperty(msgId, PropId.CAM_TINT, v.toByteArray())
    }

    fun encodeWriteExposureComp(msgId: Long, stops: Float): ByteArray {
        val v = PbWriter(16)
        v.writeUint64(1, PbMetering.AUTO.toLong())
        v.writeFloat(2, stops)
        return wrapWriteProperty(msgId, PropId.CAM_EXPOSURE_COMP, v.toByteArray())
    }

    fun encodeWriteFocus(msgId: Long, isAuto: Boolean, focusValue: Float, isLocked: Boolean): ByteArray {
        val v = PbWriter(16)
        if (isAuto) v.writeUint64(1, 1L)
        if (!isAuto) v.writeFloat(2, focusValue)
        if (isLocked) v.writeUint64(4, 1L)
        return wrapWriteProperty(msgId, PropId.CAM_FOCUS, v.toByteArray())
    }

    fun encodeWriteZoom(msgId: Long, zoomFactor: Float): ByteArray {
        val v = PbWriter(8)
        v.writeFloat(1, zoomFactor)
        return wrapWriteProperty(msgId, PropId.CAM_ZOOM, v.toByteArray())
    }

    fun encodeWriteActiveCam(msgId: Long, cameraId: String?, isAuto: Boolean): ByteArray {
        val v = PbWriter(32)
        v.writeString(1, cameraId)
        if (isAuto) v.writeUint64(2, 1L)
        return wrapWriteProperty(msgId, PropId.ACTIVE_CAM, v.toByteArray())
    }

    fun encodeWriteFramerate(msgId: Long, num: Int, den: Int): ByteArray {
        val v = PbWriter(16)
        v.writeRational(1, num, if (den != 0) den else 1)
        return wrapWriteProperty(msgId, PropId.CAM_FRAMERATE, v.toByteArray())
    }

    fun encodeWritePoi(msgId: Long, type: Int, x: Float, y: Float): ByteArray {
        val pt = PbWriter(16)
        pt.writeFloat(1, x)
        pt.writeFloat(2, y)
        val v = PbWriter(32)
        v.writeUint64(1, type.toLong())
        v.writeLenBytes(2, pt.toByteArray())
        return wrapWriteProperty(msgId, PropId.CAM_POINT_OF_INTEREST, v.toByteArray())
    }

    fun encodeWriteStabilization(msgId: Long, level: Int): ByteArray {
        val v = PbWriter(8)
        v.writeInt32(1, level)
        return wrapWriteProperty(msgId, PropId.CAM_STABILIZATION, v.toByteArray())
    }

    fun encodeWriteLight(msgId: Long, enabled: Boolean, value: Int): ByteArray {
        val v = PbWriter(16)
        if (enabled) v.writeUint64(1, 1L)
        v.writeUint64(3, value.toLong() and 0xFFFFFFFFL)
        return wrapWriteProperty(msgId, PropId.CAM_LIGHT, v.toByteArray())
    }

    fun encodeWriteLut(msgId: Long, lutName: String?, displayLut: Boolean, recordLut: Boolean): ByteArray {
        val v = PbWriter(32)
        if (!lutName.isNullOrEmpty()) v.writeString(1, lutName)
        if (displayLut) v.writeUint64(2, 1L)
        if (recordLut) v.writeUint64(3, 1L)
        return wrapWriteProperty(msgId, PropId.LUT, v.toByteArray())
    }

    /** P2-4：CAM_APERTURE(33) 写 `field1 float32 aperture`（对应 iPad `cm_pb_encode_write_aperture`）。 */
    fun encodeWriteAperture(msgId: Long, aperture: Float): ByteArray {
        val v = PbWriter(8)
        v.writeFloat(1, aperture)
        return wrapWriteProperty(msgId, PropId.CAM_APERTURE, v.toByteArray())
    }

    /** P2-4：CAM_AUTO_EXPOSURE_PREFERENCE(39) 写 `field1 varint pref`（对应 iPad `cm_pb_encode_write_auto_exposure_preference`）。 */
    fun encodeWriteAutoExposurePreference(msgId: Long, pref: Int): ByteArray {
        val v = PbWriter(8)
        v.writeInt32(1, pref)
        return wrapWriteProperty(msgId, PropId.CAM_AUTO_EXPOSURE_PREFERENCE, v.toByteArray())
    }

    /**
     * 纯函数：把 ISO 钳制到相机回报范围 `[min, max]`（P1-14 共享单测；编码器 [encodeWriteIso] 本身不 clamp）。
     * 范围无效（未收到：min<=0 或 max<min）时原样返回，由调用方按「范围未就绪」拒绝写入。
     */
    fun clampIsoToRange(iso: Int, min: Int, max: Int): Int {
        if (min <= 0 || max < min) return iso
        return iso.coerceIn(min, max)
    }

    // =========================================================================
    // Reader / Decoder（与 CMProtobufCodec.c 解码逻辑逐行对应）
    // =========================================================================

    private class PbReader(private val data: ByteArray, private var pos: Int, private val end: Int) {
        fun hasRemaining(): Boolean = pos < end

        /** 对应 C `rd_varint`：最多 10 字节，第 10 字节 > 1 视为溢出。 */
        fun readVarint(): Long? {
            var v = 0L
            var shift = 0
            var count = 0
            while (pos < end && count < 10) {
                val b = data[pos++].toInt() and 0xFF
                count++
                if (count == 10 && b > 1) return null
                v = v or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return v
                shift += 7
            }
            return null
        }

        fun readFloat(): Float? {
            if (end - pos < 4) return null
            val bits = (data[pos].toInt() and 0xFF) or
                ((data[pos + 1].toInt() and 0xFF) shl 8) or
                ((data[pos + 2].toInt() and 0xFF) shl 16) or
                ((data[pos + 3].toInt() and 0xFF) shl 24)
            pos += 4
            return java.lang.Float.intBitsToFloat(bits)
        }

        fun readLenBytes(): ByteArray? {
            val n = readVarint() ?: return null
            if (n < 0 || n > (end - pos).toLong()) return null
            val len = n.toInt()
            val out = ByteArray(len)
            if (len > 0) System.arraycopy(data, pos, out, 0, len)
            pos += len
            return out
        }

        fun skip(wireType: Int): Boolean = when (wireType) {
            WT_VARINT -> readVarint() != null
            WT_64BIT -> {
                if (end - pos < 8) false else {
                    pos += 8
                    true
                }
            }
            WT_LEN -> readLenBytes() != null
            WT_32BIT -> {
                if (end - pos < 4) false else {
                    pos += 4
                    true
                }
            }
            else -> false
        }
    }

    private fun fixedString(bytes: ByteArray, cap: Int): String {
        val limit = min(bytes.size, cap - 1)
        var end = 0
        while (end < limit && bytes[end].toInt() != 0) end++
        return String(bytes, 0, end, Charsets.UTF_8)
    }

    // --- 解码用可变中间结构（镜像 C 结构体） ---

    private class MRational(var num: Int = 0, var den: Int = 0)

    private class MTimecode(var seconds: Long = 0L, var frameCount: Long = 0L)

    private class MCameraInfo(
        var id: String = "",
        var lensType: Int = 0,
        var focalLengthMm: Int = 0,
        var opticalZoomFactor: Float = 0f,
        var maxAperture: Float = 0f,
        var zoomMin: Float = 0f,
        var zoomMax: Float = 0f,
        var isDisabled: Boolean = false,
        var isUnavailable: Boolean = false,
    ) {
        fun toImmutable(): PbCameraInfo = PbCameraInfo(
            id = id,
            lensType = lensType,
            focalLengthMm = focalLengthMm,
            opticalZoomFactor = opticalZoomFactor,
            maxAperture = maxAperture,
            zoomMin = zoomMin,
            zoomMax = zoomMax,
            isDisabled = isDisabled,
            isUnavailable = isUnavailable,
        )
    }

    private class MProperty {
        var id: Int = 0
        var hasValue: Boolean = false
        var batteryPercentage: Float = 0f
        var storageName: String = ""
        var storageIsInternal: Boolean = false
        var storageTotalBytes: Long = 0L
        var storageFreeBytes: Long = 0L
        var storageRuntimeSecs: Long = 0L
        var activeCamId: String = ""
        var activeCamIsAuto: Boolean = false
        var activeCamIsDisabled: Boolean = false
        val playbackFps = MRational()
        var offSpeedEnabled: Boolean = false
        val offSpeedFps = MRational()
        var shutterMetering: Int = 0
        var hasShutterSpeed: Boolean = false
        val shutterSpeed = MRational()
        var hasShutterAngle: Boolean = false
        var shutterAngle: Float = 0f
        var isoMetering: Int = 0
        var iso: Int = 0
        var evMetering: Int = 0
        var exposureCompStops: Float = 0f
        var evBiasEnabled: Boolean = false
        var wbMetering: Int = 0
        var whiteBalanceKelvin: Int = 0
        var tintMetering: Int = 0
        var tint: Int = 0
        var focusIsAuto: Boolean = false
        var hasFocusValue: Boolean = false
        var focusValue: Float = 0f
        var focusIsLocked: Boolean = false
        var zoomFactor: Float = 0f
        var orientation: Int = 0
        var isVerticalVideo: Boolean = false
        var stabilizationLevel: Int = 0
        var isRecording: Boolean = false
        var isWritingToStorage: Boolean = false
        var isRecordingPaused: Boolean = false
        var timecodeMode: Int = 0
        var hasSystemTimecode: Boolean = false
        val systemTimecode = MTimecode()
        var hasRecordedDuration: Boolean = false
        val recordedDuration = MTimecode()
        var width: Int = 0
        var height: Int = 0
        var colorSpace: Int = 0
        var isOpenGate: Boolean = false
        val cameras = ArrayList<MCameraInfo>(8)
        var availableCamsAutoSupported: Boolean = false
        var audioSourceName: String = ""
        var audioNumChannels: Int = 0
        var wbMin: Int = 0
        var wbMax: Int = 0
        var tintMin: Int = 0
        var tintMax: Int = 0
        var isoMin: Int = 0
        var isoMax: Int = 0
        val fpsMin = MRational()
        val fpsMax = MRational()
        val fpsValues = ArrayList<MRational>(4)
        val shutterMin = MRational()
        val shutterMax = MRational()
        var evMin: Float = 0f
        var evMax: Float = 0f
        var focusMin: Float = 0f
        var focusMax: Float = 0f
        var aperture: Float = 0f
        var lightEnabled: Boolean = false
        var lightValue: Int = 0
        val availableLuts = ArrayList<String>(4)
        var selectedLut: String = ""
        var isDisplayLut: Boolean = false
        var isRecordLut: Boolean = false
        var focusMarkerPos: Float = 0f
        var focusMarkerState: Int = 0
        var stateCode: Int = 0
        var apertureLensName: String = ""
        val apertureValues = ArrayList<Float>(4)
        var stabilizationLensName: String = ""
        val stabilizationValues = ArrayList<Int>(4)
        val settingsPresets = ArrayList<String>(4)
        var settingsPreset: String = ""
        var zoomTransition: Float = 0f
        val autoExposurePreferences = ArrayList<Int>(4)
        var autoExposurePreference: Int = 0
    }

    private class MSubordinate {
        var messageId: Long = 0L
        var controllerMessageId: Long = 0L
        var kind: Int = SubKind.NONE
        var appName: String = ""
        var appVersion: String = ""
        var deviceModel: String = ""
        val codecs = ArrayList<Int>(4)
        var statusCode: Int = 0
        var property: MProperty? = null
        var sdp: ByteArray? = null
        var framesDropped: Long = 0L
    }

    private fun decodeRational(data: ByteArray, out: MRational) {
        val r = PbReader(data, 0, data.size)
        while (r.hasRemaining()) {
            val tag = r.readVarint() ?: break
            val f = (tag ushr 3).toInt()
            val wt = (tag and 7L).toInt()
            if (f == 1 && wt == WT_VARINT) {
                val v = r.readVarint() ?: break
                out.num = v.toInt()
            } else if (f == 2 && wt == WT_VARINT) {
                val v = r.readVarint() ?: break
                out.den = v.toInt()
            } else if (!r.skip(wt)) {
                break
            }
        }
    }

    private fun decodeTimecode(data: ByteArray, out: MTimecode) {
        val r = PbReader(data, 0, data.size)
        while (r.hasRemaining()) {
            val tag = r.readVarint() ?: break
            val f = (tag ushr 3).toInt()
            val wt = (tag and 7L).toInt()
            if (f == 1 && wt == WT_VARINT) {
                val v = r.readVarint() ?: break
                out.seconds = v and 0xFFFFFFFFL
            } else if (f == 2 && wt == WT_VARINT) {
                val v = r.readVarint() ?: break
                out.frameCount = v and 0xFFFFFFFFL
            } else if (!r.skip(wt)) {
                break
            }
        }
    }

    /** 对应 C `decode_lens`（CameraInfo.Lens 子消息）。 */
    private fun decodeLens(data: ByteArray, cam: MCameraInfo) {
        val r = PbReader(data, 0, data.size)
        while (r.hasRemaining()) {
            val tag = r.readVarint() ?: break
            val f = (tag ushr 3).toInt()
            val wt = (tag and 7L).toInt()
            when {
                f == 1 && wt == WT_VARINT -> {
                    val v = r.readVarint() ?: break
                    cam.lensType = v.toInt()
                }
                f == 2 && wt == WT_VARINT -> {
                    val v = r.readVarint() ?: break
                    cam.focalLengthMm = v.toInt()
                }
                f == 3 && wt == WT_32BIT -> {
                    val fv = r.readFloat() ?: break
                    cam.opticalZoomFactor = fv
                }
                f == 4 && wt == WT_32BIT -> {
                    val fv = r.readFloat() ?: break
                    cam.maxAperture = fv
                }
                f == 5 && wt == WT_32BIT -> {
                    val fv = r.readFloat() ?: break
                    cam.zoomMin = fv
                }
                f == 6 && wt == WT_32BIT -> {
                    val fv = r.readFloat() ?: break
                    cam.zoomMax = fv
                }
                f == 10 && wt == WT_VARINT -> {
                    val v = r.readVarint() ?: break
                    cam.isUnavailable = v != 0L
                }
                !r.skip(wt) -> break
            }
        }
    }

    /** 对应 C `decode_camera_info`（CameraInfo 子消息）。 */
    private fun decodeCameraInfo(data: ByteArray, cam: MCameraInfo) {
        val r = PbReader(data, 0, data.size)
        while (r.hasRemaining()) {
            val tag = r.readVarint() ?: break
            val f = (tag ushr 3).toInt()
            val wt = (tag and 7L).toInt()
            if (f == 1 && wt == WT_LEN) {
                val sp = r.readLenBytes() ?: break
                cam.id = fixedString(sp, CAP_64)
            } else if (f == 2 && wt == WT_LEN) {
                val sp = r.readLenBytes() ?: break
                decodeLens(sp, cam)
            } else if (f == 13 && wt == WT_VARINT) {
                val v = r.readVarint() ?: break
                cam.isDisabled = v != 0L
            } else if (!r.skip(wt)) {
                break
            }
        }
    }

    /** 对应 C `decode_property`。 */
    private fun decodeProperty(data: ByteArray): MProperty {
        val p = MProperty()
        val r = PbReader(data, 0, data.size)
        while (r.hasRemaining()) {
            val tag = r.readVarint() ?: break
            val f = (tag ushr 3).toInt()
            val wt = (tag and 7L).toInt()
            if (f == 1 && wt == WT_VARINT) {
                val v = r.readVarint() ?: break
                p.id = v.toInt()
                continue
            }
            if (wt != WT_LEN) {
                if (!r.skip(wt)) break
                continue
            }
            val value = r.readLenBytes() ?: continue
            if (p.id == PropId.UNSPECIFIED) p.id = f
            p.hasValue = true

            val sr = PbReader(value, 0, value.size)
            while (sr.hasRemaining()) {
                val stag = sr.readVarint() ?: break
                val sf = (stag ushr 3).toInt()
                val swt = (stag and 7L).toInt()
                var handled = true
                when (f) {
                    PropId.BATTERY -> {
                        if (sf == 1 && swt == WT_32BIT) {
                            p.batteryPercentage = sr.readFloat() ?: break
                        } else handled = false
                    }
                    PropId.ACTIVE_STORAGE -> {
                        if (sf == 1 && swt == WT_LEN) {
                            val d = sr.readLenBytes() ?: break
                            val dr = PbReader(d, 0, d.size)
                            while (dr.hasRemaining()) {
                                val dtag = dr.readVarint() ?: break
                                val df = (dtag ushr 3).toInt()
                                val dwt = (dtag and 7L).toInt()
                                when {
                                    df == 1 && dwt == WT_LEN -> {
                                        val dp = dr.readLenBytes() ?: break
                                        p.storageName = fixedString(dp, CAP_64)
                                    }
                                    df == 2 && dwt == WT_VARINT -> {
                                        val dv = dr.readVarint() ?: break
                                        p.storageIsInternal = dv != 0L
                                    }
                                    df == 3 && dwt == WT_VARINT -> {
                                        val dv = dr.readVarint() ?: break
                                        p.storageTotalBytes = dv
                                    }
                                    df == 4 && dwt == WT_VARINT -> {
                                        val dv = dr.readVarint() ?: break
                                        p.storageFreeBytes = dv
                                    }
                                    df == 5 && dwt == WT_VARINT -> {
                                        val dv = dr.readVarint() ?: break
                                        p.storageRuntimeSecs = dv
                                    }
                                    !dr.skip(dwt) -> break
                                }
                            }
                        } else handled = false
                    }
                    PropId.ACTIVE_CAM -> {
                        if (sf == 1 && swt == WT_LEN) {
                            val sp = sr.readLenBytes() ?: break
                            p.activeCamId = fixedString(sp, CAP_64)
                        } else if (sf == 2 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.activeCamIsAuto = sv != 0L
                        } else if (sf == 3 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.activeCamIsDisabled = sv != 0L
                        } else handled = false
                    }
                    PropId.CAM_FRAMERATE -> {
                        if (sf == 1 && swt == WT_LEN) {
                            val sp = sr.readLenBytes() ?: break
                            decodeRational(sp, p.playbackFps)
                        } else if (sf == 2 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.offSpeedEnabled = sv != 0L
                        } else if (sf == 3 && swt == WT_LEN) {
                            val sp = sr.readLenBytes() ?: break
                            decodeRational(sp, p.offSpeedFps)
                        } else handled = false
                    }
                    PropId.CAM_SHUTTER -> {
                        if (sf == 1 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.shutterMetering = sv.toInt()
                        } else if (sf == 2 && swt == WT_LEN) {
                            val sp = sr.readLenBytes() ?: break
                            p.hasShutterSpeed = true
                            decodeRational(sp, p.shutterSpeed)
                        } else if (sf == 3 && swt == WT_32BIT) {
                            val sfv = sr.readFloat() ?: break
                            p.hasShutterAngle = true
                            p.shutterAngle = sfv
                        } else handled = false
                    }
                    PropId.CAM_SENSIBILITY -> {
                        if (sf == 1 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.isoMetering = sv.toInt()
                        } else if (sf == 2 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.iso = sv.toInt()
                        } else handled = false
                    }
                    PropId.CAM_EXPOSURE_COMP -> {
                        if (sf == 1 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.evMetering = sv.toInt()
                        } else if (sf == 2 && swt == WT_32BIT) {
                            val sfv = sr.readFloat() ?: break
                            p.exposureCompStops = sfv
                        } else if (sf == 3 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.evBiasEnabled = sv != 0L
                        } else handled = false
                    }
                    PropId.CAM_WHITE_BALANCE -> {
                        if (sf == 1 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.wbMetering = sv.toInt()
                        } else if (sf == 2 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.whiteBalanceKelvin = sv.toInt()
                        } else handled = false
                    }
                    PropId.CAM_TINT -> {
                        if (sf == 1 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.tintMetering = sv.toInt()
                        } else if (sf == 2 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.tint = sv.toInt()
                        } else handled = false
                    }
                    PropId.CAM_FOCUS -> {
                        if (sf == 1 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.focusIsAuto = sv != 0L
                        } else if (sf == 2 && swt == WT_32BIT) {
                            val sfv = sr.readFloat() ?: break
                            p.hasFocusValue = true
                            p.focusValue = sfv
                        } else if (sf == 4 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.focusIsLocked = sv != 0L
                        } else handled = false
                    }
                    PropId.CAM_ZOOM -> {
                        if (sf == 1 && swt == WT_32BIT) {
                            p.zoomFactor = sr.readFloat() ?: break
                        } else handled = false
                    }
                    PropId.CAM_ORIENTATION -> {
                        if (sf == 1 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.orientation = sv.toInt()
                        } else if (sf == 2 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.isVerticalVideo = sv != 0L
                        } else handled = false
                    }
                    PropId.CAM_STABILIZATION -> {
                        if (sf == 1 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.stabilizationLevel = sv.toInt()
                        } else handled = false
                    }
                    PropId.RECORDING_STATE -> {
                        if (sf == 1 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.isRecording = sv != 0L
                        } else if (sf == 2 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.isWritingToStorage = sv != 0L
                        } else if (sf == 3 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.timecodeMode = sv.toInt()
                        } else if (sf == 4 && swt == WT_LEN) {
                            val sp = sr.readLenBytes() ?: break
                            p.hasSystemTimecode = true
                            decodeTimecode(sp, p.systemTimecode)
                        } else if (sf == 5 && swt == WT_LEN) {
                            val sp = sr.readLenBytes() ?: break
                            p.hasRecordedDuration = true
                            decodeTimecode(sp, p.recordedDuration)
                        } else if (sf == 7 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.isRecordingPaused = sv != 0L
                        } else handled = false
                    }
                    PropId.RECORDING_FORMAT -> {
                        if (sf == 1 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.width = sv.toInt()
                        } else if (sf == 2 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.height = sv.toInt()
                        } else if (sf == 3 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.colorSpace = sv.toInt()
                        } else if (sf == 4 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.isOpenGate = sv != 0L
                        } else handled = false
                    }
                    PropId.AVAILABLE_CAMS -> {
                        if (sf == 1 && swt == WT_LEN) {
                            val sp = sr.readLenBytes() ?: break
                            if (p.cameras.size < 8) {
                                val cam = MCameraInfo()
                                decodeCameraInfo(sp, cam)
                                p.cameras.add(cam)
                            }
                        } else if (sf == 2 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.availableCamsAutoSupported = sv != 0L
                        } else handled = false
                    }
                    PropId.AUDIO_SOURCE -> {
                        if (sf == 1 && swt == WT_LEN) {
                            val sp = sr.readLenBytes() ?: break
                            p.audioSourceName = fixedString(sp, CAP_64)
                        } else if (sf == 2 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.audioNumChannels = sv.toInt()
                        } else handled = false
                    }
                    PropId.CAM_WHITE_BALANCE_RANGE -> {
                        if (sf == 2 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.wbMin = sv.toInt()
                        } else if (sf == 3 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.wbMax = sv.toInt()
                        } else handled = false
                    }
                    PropId.CAM_TINT_RANGE -> {
                        if (sf == 2 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.tintMin = sv.toInt()
                        } else if (sf == 3 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.tintMax = sv.toInt()
                        } else handled = false
                    }
                    PropId.CAM_SENSIBILITY_RANGE -> {
                        if (sf == 2 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.isoMin = sv.toInt()
                        } else if (sf == 3 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.isoMax = sv.toInt()
                        } else handled = false
                    }
                    PropId.CAM_FRAME_RATE_RANGE -> {
                        if (sf == 2 && swt == WT_LEN) {
                            val sp = sr.readLenBytes() ?: break
                            decodeRational(sp, p.fpsMin)
                        } else if (sf == 3 && swt == WT_LEN) {
                            val sp = sr.readLenBytes() ?: break
                            decodeRational(sp, p.fpsMax)
                        } else if (sf == 4 && swt == WT_LEN) {
                            val sp = sr.readLenBytes() ?: break
                            // 实测 Xiaomi 3.3.2 返回 12..60 共 49 个可选拍摄帧率；旧上限 16 截断了 28..60，
                            // 导致 FPS 编辑器无法选择 30/50/60 档。
                            if (p.fpsValues.size < 64) {
                                val rat = MRational()
                                decodeRational(sp, rat)
                                p.fpsValues.add(rat)
                            }
                        } else handled = false
                    }
                    PropId.CAM_SHUTTER_RANGE -> {
                        if (sf == 2 && swt == WT_LEN) {
                            val sp = sr.readLenBytes() ?: break
                            decodeRational(sp, p.shutterMin)
                        } else if (sf == 3 && swt == WT_LEN) {
                            val sp = sr.readLenBytes() ?: break
                            decodeRational(sp, p.shutterMax)
                        } else handled = false
                    }
                    PropId.CAM_EXPOSURE_COMP_RANGE -> {
                        if (sf == 2 && swt == WT_32BIT) {
                            p.evMin = sr.readFloat() ?: break
                        } else if (sf == 3 && swt == WT_32BIT) {
                            p.evMax = sr.readFloat() ?: break
                        } else handled = false
                    }
                    PropId.CAM_APERTURE -> {
                        if (sf == 1 && swt == WT_32BIT) {
                            p.aperture = sr.readFloat() ?: break
                        } else handled = false
                    }
                    PropId.CAM_FOCUS_RANGE -> {
                        if (sf == 2 && swt == WT_32BIT) {
                            p.focusMin = sr.readFloat() ?: break
                        } else if (sf == 3 && swt == WT_32BIT) {
                            p.focusMax = sr.readFloat() ?: break
                        } else handled = false
                    }
                    PropId.CAM_LIGHT -> {
                        if (sf == 1 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.lightEnabled = sv != 0L
                        } else if (sf == 3 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.lightValue = sv.toInt()
                        } else handled = false
                    }
                    PropId.AVAILABLE_LUTS -> {
                        if (sf == 1 && swt == WT_LEN) {
                            val sp = sr.readLenBytes() ?: break
                            if (p.availableLuts.size < 16) {
                                p.availableLuts.add(fixedString(sp, CAP_64))
                            }
                        } else handled = false
                    }
                    PropId.LUT -> {
                        if (sf == 1 && swt == WT_LEN) {
                            val sp = sr.readLenBytes() ?: break
                            p.selectedLut = fixedString(sp, CAP_64)
                        } else if (sf == 2 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.isDisplayLut = sv != 0L
                        } else if (sf == 3 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.isRecordLut = sv != 0L
                        } else handled = false
                    }
                    PropId.CAM_FOCUS_MARKERS -> {
                        // 17: f1 float focus_marker_pos, f5 varint focus_marker_state
                        if (sf == 1 && swt == WT_32BIT) {
                            p.focusMarkerPos = sr.readFloat() ?: break
                        } else if (sf == 5 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.focusMarkerState = sv.toInt()
                        } else handled = false
                    }
                    PropId.STATE -> {
                        // 20: f1 varint state code
                        if (sf == 1 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.stateCode = sv.toInt()
                        } else handled = false
                    }
                    PropId.CAM_APERTURE_VALUES -> {
                        // 31: f1 lens name, f2 packed (or unpacked) float32 aperture values
                        if (sf == 1 && swt == WT_LEN) {
                            val sp = sr.readLenBytes() ?: break
                            p.apertureLensName = fixedString(sp, CAP_64)
                        } else if (sf == 2 && swt == WT_LEN) {
                            val packed = sr.readLenBytes() ?: break
                            val pr = PbReader(packed, 0, packed.size)
                            while (pr.hasRemaining() && p.apertureValues.size < 16) {
                                val fv = pr.readFloat() ?: break
                                p.apertureValues.add(fv)
                            }
                        } else if (sf == 2 && swt == WT_32BIT) {
                            val fv = sr.readFloat() ?: break
                            if (p.apertureValues.size < 16) p.apertureValues.add(fv)
                        } else handled = false
                    }
                    PropId.CAM_STABILIZATION_VALUES -> {
                        // 32: f1 lens name, f2 packed (or unpacked) varint levels
                        if (sf == 1 && swt == WT_LEN) {
                            val sp = sr.readLenBytes() ?: break
                            p.stabilizationLensName = fixedString(sp, CAP_64)
                        } else if (sf == 2 && swt == WT_LEN) {
                            val packed = sr.readLenBytes() ?: break
                            val pr = PbReader(packed, 0, packed.size)
                            while (pr.hasRemaining() && p.stabilizationValues.size < 16) {
                                val sv = pr.readVarint() ?: break
                                p.stabilizationValues.add(sv.toInt())
                            }
                        } else if (sf == 2 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            if (p.stabilizationValues.size < 16) p.stabilizationValues.add(sv.toInt())
                        } else handled = false
                    }
                    PropId.AVAILABLE_SETTINGS_PRESETS -> {
                        // 35: repeated string（实测为空；wire 布局按 repeated string f1 兼容解析）
                        if (sf == 1 && swt == WT_LEN) {
                            val sp = sr.readLenBytes() ?: break
                            if (p.settingsPresets.size < 16) {
                                p.settingsPresets.add(fixedString(sp, CAP_64))
                            }
                        } else handled = false
                    }
                    PropId.SETTINGS_PRESET -> {
                        // 36: f1 string preset name（实测为空）
                        if (sf == 1 && swt == WT_LEN) {
                            val sp = sr.readLenBytes() ?: break
                            p.settingsPreset = fixedString(sp, CAP_64)
                        } else handled = false
                    }
                    PropId.CAM_ZOOM_TRANSITION -> {
                        // 37: f1 float32 transition
                        if (sf == 1 && swt == WT_32BIT) {
                            p.zoomTransition = sr.readFloat() ?: break
                        } else handled = false
                    }
                    PropId.AVAILABLE_AUTO_EXPOSURE_PREFERENCES -> {
                        // 38: f1 packed (or unpacked) varint preference ids
                        if (sf == 1 && swt == WT_LEN) {
                            val packed = sr.readLenBytes() ?: break
                            val pr = PbReader(packed, 0, packed.size)
                            while (pr.hasRemaining() && p.autoExposurePreferences.size < 16) {
                                val sv = pr.readVarint() ?: break
                                p.autoExposurePreferences.add(sv.toInt())
                            }
                        } else if (sf == 1 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            if (p.autoExposurePreferences.size < 16) p.autoExposurePreferences.add(sv.toInt())
                        } else handled = false
                    }
                    PropId.CAM_AUTO_EXPOSURE_PREFERENCE -> {
                        // 39: f1 varint preference
                        if (sf == 1 && swt == WT_VARINT) {
                            val sv = sr.readVarint() ?: break
                            p.autoExposurePreference = sv.toInt()
                        } else handled = false
                    }
                    else -> handled = false
                }
                if (!handled && !sr.skip(swt)) break
            }
        }
        return p
    }

    /** 对应 C `decode_hello_response`。 */
    private fun decodeHelloResponse(data: ByteArray, m: MSubordinate) {
        val r = PbReader(data, 0, data.size)
        while (r.hasRemaining()) {
            val tag = r.readVarint() ?: break
            val f = (tag ushr 3).toInt()
            val wt = (tag and 7L).toInt()
            if (f == 1 && wt == WT_LEN) {
                val app = r.readLenBytes() ?: break
                val ar = PbReader(app, 0, app.size)
                while (ar.hasRemaining()) {
                    val atag = ar.readVarint() ?: break
                    val af = (atag ushr 3).toInt()
                    val awt = (atag and 7L).toInt()
                    if (af == 1 && awt == WT_LEN) {
                        val ap = ar.readLenBytes() ?: break
                        m.appName = fixedString(ap, CAP_64)
                    } else if (af == 2 && awt == WT_LEN) {
                        val ap = ar.readLenBytes() ?: break
                        m.appVersion = fixedString(ap, CAP_32)
                    } else if (af == 5 && awt == WT_LEN) {
                        val ap = ar.readLenBytes() ?: break
                        m.deviceModel = fixedString(ap, CAP_64)
                    } else if (!ar.skip(awt)) break
                }
            } else if (f == 2 && wt == WT_VARINT) {
                val v = r.readVarint() ?: break
                if (m.codecs.size < 8) m.codecs.add(v.toInt())
            } else if (f == 2 && wt == WT_LEN) {
                val packed = r.readLenBytes() ?: break
                val pr = PbReader(packed, 0, packed.size)
                while (pr.hasRemaining()) {
                    val v = pr.readVarint() ?: break
                    if (m.codecs.size < 8) m.codecs.add(v.toInt())
                }
            } else if (!r.skip(wt)) {
                break
            }
        }
    }

    /** 对应 C `decode_subordinate_msg`。 */
    private fun decodeSubordinateMsg(data: ByteArray): MSubordinate {
        val m = MSubordinate()
        val r = PbReader(data, 0, data.size)
        while (r.hasRemaining()) {
            val tag = r.readVarint() ?: break
            val f = (tag ushr 3).toInt()
            val wt = (tag and 7L).toInt()
            if (f == 1 && wt == WT_VARINT) {
                m.messageId = r.readVarint() ?: break
            } else if (f == 2 && wt == WT_VARINT) {
                m.controllerMessageId = r.readVarint() ?: break
            } else if (wt == WT_LEN) {
                val body = r.readLenBytes() ?: break
                m.kind = f
                when (f) {
                    SubKind.HELLO_RESPONSE -> decodeHelloResponse(body, m)
                    SubKind.ERROR_EVENT,
                    SubKind.START_PREVIEW_RESPONSE,
                    SubKind.START_RECORDING_RESPONSE,
                    SubKind.STOP_RECORDING_RESPONSE,
                    SubKind.PAUSE_RECORDING_RESPONSE -> {
                        val br = PbReader(body, 0, body.size)
                        while (br.hasRemaining()) {
                            val btag = br.readVarint() ?: break
                            val bf = (btag ushr 3).toInt()
                            val bwt = (btag and 7L).toInt()
                            if (bf == 1 && bwt == WT_VARINT) {
                                m.statusCode = (br.readVarint() ?: break).toInt()
                            } else if (!br.skip(bwt)) break
                        }
                    }
                    SubKind.READ_PROPERTY_RESPONSE,
                    SubKind.PROPERTY_CHANGED_EVENT -> {
                        val br = PbReader(body, 0, body.size)
                        while (br.hasRemaining()) {
                            val btag = br.readVarint() ?: break
                            val bf = (btag ushr 3).toInt()
                            val bwt = (btag and 7L).toInt()
                            if (bf == 1 && bwt == WT_LEN) {
                                val pp = br.readLenBytes() ?: break
                                m.property = decodeProperty(pp)
                            } else if (!br.skip(bwt)) break
                        }
                    }
                    SubKind.WRITE_PROPERTY_RESPONSE -> {
                        val br = PbReader(body, 0, body.size)
                        while (br.hasRemaining()) {
                            val btag = br.readVarint() ?: break
                            val bf = (btag ushr 3).toInt()
                            val bwt = (btag and 7L).toInt()
                            if (bf == 1 && bwt == WT_VARINT) {
                                m.statusCode = (br.readVarint() ?: break).toInt()
                            } else if (bf == 4 && bwt == WT_LEN) {
                                val pp = br.readLenBytes() ?: break
                                m.property = decodeProperty(pp)
                            } else if (!br.skip(bwt)) break
                        }
                    }
                    SubKind.WEBRTC_SDP_REQUEST,
                    SubKind.WEBRTC_SDP_RESPONSE -> {
                        val br = PbReader(body, 0, body.size)
                        while (br.hasRemaining()) {
                            val btag = br.readVarint() ?: break
                            val bf = (btag ushr 3).toInt()
                            val bwt = (btag and 7L).toInt()
                            if (bf == 1 && bwt == WT_LEN) {
                                m.sdp = br.readLenBytes() ?: break
                            } else if (!br.skip(bwt)) break
                        }
                    }
                    SubKind.FRAMES_DROPPED_EVENT -> {
                        val br = PbReader(body, 0, body.size)
                        while (br.hasRemaining()) {
                            val btag = br.readVarint() ?: break
                            val bf = (btag ushr 3).toInt()
                            val bwt = (btag and 7L).toInt()
                            if (bf == 1 && bwt == WT_VARINT) {
                                m.framesDropped = br.readVarint() ?: break
                            } else if (!br.skip(bwt)) break
                        }
                    }
                    else -> Unit
                }
            } else if (!r.skip(wt)) {
                break
            }
        }
        return m
    }

    private fun MProperty.toImmutable(): PbProperty = PbProperty(
        id = id,
        hasValue = hasValue,
        batteryPercentage = batteryPercentage,
        storageName = storageName,
        storageIsInternal = storageIsInternal,
        storageTotalBytes = storageTotalBytes,
        storageFreeBytes = storageFreeBytes,
        storageRuntimeSecs = storageRuntimeSecs,
        activeCamId = activeCamId,
        activeCamIsAuto = activeCamIsAuto,
        activeCamIsDisabled = activeCamIsDisabled,
        playbackFps = PbRational(playbackFps.num, playbackFps.den),
        offSpeedEnabled = offSpeedEnabled,
        offSpeedFps = PbRational(offSpeedFps.num, offSpeedFps.den),
        shutterMetering = shutterMetering,
        hasShutterSpeed = hasShutterSpeed,
        shutterSpeed = PbRational(shutterSpeed.num, shutterSpeed.den),
        hasShutterAngle = hasShutterAngle,
        shutterAngle = shutterAngle,
        isoMetering = isoMetering,
        iso = iso,
        evMetering = evMetering,
        exposureCompStops = exposureCompStops,
        evBiasEnabled = evBiasEnabled,
        wbMetering = wbMetering,
        whiteBalanceKelvin = whiteBalanceKelvin,
        tintMetering = tintMetering,
        tint = tint,
        focusIsAuto = focusIsAuto,
        hasFocusValue = hasFocusValue,
        focusValue = focusValue,
        focusIsLocked = focusIsLocked,
        zoomFactor = zoomFactor,
        orientation = orientation,
        isVerticalVideo = isVerticalVideo,
        stabilizationLevel = stabilizationLevel,
        isRecording = isRecording,
        isWritingToStorage = isWritingToStorage,
        isRecordingPaused = isRecordingPaused,
        timecodeMode = timecodeMode,
        hasSystemTimecode = hasSystemTimecode,
        systemTimecode = PbTimecode(systemTimecode.seconds, systemTimecode.frameCount),
        hasRecordedDuration = hasRecordedDuration,
        recordedDuration = PbTimecode(recordedDuration.seconds, recordedDuration.frameCount),
        width = width,
        height = height,
        colorSpace = colorSpace,
        isOpenGate = isOpenGate,
        cameras = cameras.map { it.toImmutable() },
        availableCamsAutoSupported = availableCamsAutoSupported,
        audioSourceName = audioSourceName,
        audioNumChannels = audioNumChannels,
        wbMin = wbMin,
        wbMax = wbMax,
        tintMin = tintMin,
        tintMax = tintMax,
        isoMin = isoMin,
        isoMax = isoMax,
        fpsMin = PbRational(fpsMin.num, fpsMin.den),
        fpsMax = PbRational(fpsMax.num, fpsMax.den),
        fpsValues = fpsValues.map { PbRational(it.num, it.den) },
        shutterMin = PbRational(shutterMin.num, shutterMin.den),
        shutterMax = PbRational(shutterMax.num, shutterMax.den),
        evMin = evMin,
        evMax = evMax,
        focusMin = focusMin,
        focusMax = focusMax,
        aperture = aperture,
        lightEnabled = lightEnabled,
        lightValue = lightValue,
        availableLuts = availableLuts.toList(),
        selectedLut = selectedLut,
        isDisplayLut = isDisplayLut,
        isRecordLut = isRecordLut,
        focusMarkerPos = focusMarkerPos,
        focusMarkerState = focusMarkerState,
        stateCode = stateCode,
        apertureLensName = apertureLensName,
        apertureValues = apertureValues.toList(),
        stabilizationLensName = stabilizationLensName,
        stabilizationValues = stabilizationValues.toList(),
        settingsPresets = settingsPresets.toList(),
        settingsPreset = settingsPreset,
        zoomTransition = zoomTransition,
        autoExposurePreferences = autoExposurePreferences.toList(),
        autoExposurePreference = autoExposurePreference,
    )

    private fun MSubordinate.toImmutable(): PbSubordinateMessage = PbSubordinateMessage(
        messageId = messageId,
        controllerMessageId = controllerMessageId,
        kind = kind,
        appName = appName,
        appVersion = appVersion,
        deviceModel = deviceModel,
        codecs = codecs.toList(),
        statusCode = statusCode,
        property = property?.toImmutable(),
        sdp = sdp,
        framesDropped = framesDropped,
    )

    /**
     * 对应 C `cm_pb_decode_subordinate_messages`：解析顶层 `ControllerMessages.messages`（field 1）
     * 并逐个解码子消息。遇到畸形数据时停止并返回已解出的消息（等价 C 回调已触发的部分）。
     */
    fun decodeSubordinateMessages(data: ByteArray): List<PbSubordinateMessage> {
        if (data.isEmpty()) return emptyList()
        val out = ArrayList<PbSubordinateMessage>(2)
        val r = PbReader(data, 0, data.size)
        while (r.hasRemaining()) {
            val tag = r.readVarint() ?: break
            val f = (tag ushr 3).toInt()
            val wt = (tag and 7L).toInt()
            if (f == 1 && wt == WT_LEN) {
                val mp = r.readLenBytes() ?: break
                out.add(decodeSubordinateMsg(mp).toImmutable())
            } else if (!r.skip(wt)) {
                break
            }
        }
        return out
    }

    /** 调试/向量测试辅助：小写十六进制。 */
    fun toHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
        }
        return sb.toString()
    }

    private val HEX = "0123456789abcdef".toCharArray()

    /** 调试/向量测试辅助：解析十六进制。 */
    fun fromHex(hex: String): ByteArray {
        val h = hex.trim().lowercase(Locale.ROOT)
        require(h.length % 2 == 0) { "odd hex length" }
        val out = ByteArray(h.length / 2)
        for (i in out.indices) {
            out[i] = ((HEX.indexOf(h[i * 2]) shl 4) or HEX.indexOf(h[i * 2 + 1])).toByte()
        }
        return out
    }
}
