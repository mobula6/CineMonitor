package com.dsh.cinemonitor.protocol

import android.os.SystemClock
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import java.util.Locale

/**
 * 协议层公共类型（对齐 iPad 版 `CMProtocolBridge.h` / `CMCameraState.h` / `CMZoomController.h`）。
 * 所有类型均为不可变值对象：协议层每次属性更新后生成新的 [CameraState] 快照并通过
 * [ProtocolEngine.Listener.onCameraStateChanged] 交付（主线程）。
 */

/** 会话状态机（与 `CMSessionState` 一致）。 */
enum class SessionState {
    IDLE,
    CONNECTING,
    AUTHENTICATING,
    NEGOTIATING,
    CONNECTED,
    PREVIEWING,
    RECONNECTING,
    DISCONNECTED,
    ERROR,
}

/** Remote Protocol v5.0 视频编码枚举（wire 值对齐 `CM_PB_CODEC_*`）。 */
enum class RemoteVideoCodec(val wire: Int) {
    UNSPECIFIED(0),
    H264(1),
    H265_MAIN(2),
    H265_MAIN_10(3),
    H265_MAIN_422_10(4),
}

/** 监看帧率档位（`StartPreviewRequest.frame_rate`；不改变相机本地录像帧率）。 */
enum class PreviewProfile(val wire: Int) {
    AUTO_CAP30(0),
    FPS24(1),
    FPS30(2),
    FPS60(3),
}

enum class ShutterDisplayMode { SPEED, ANGLE }

enum class CameraLensKind { UNKNOWN, ULTRA_WIDE, WIDE_MAIN, TELEPHOTO, FRONT, AUTO }

/** 物理镜头（100% 来自协议 `AVAILABLE_CAMS`，不做硬编码机型假设）。 */
data class CameraLens(
    val cameraId: String = "",
    val lensType: Int = 0,
    val focalLengthMm: Int = 0,
    val opticalZoomFactor: Float = 1.0f,
    val maxAperture: Float = 0f,
    val zoomMin: Float = 0f,
    val zoomMax: Float = 0f,
    val isDisabled: Boolean = false,
    val isUnavailable: Boolean = false,
) {
    val isAutoLens: Boolean get() = cameraId == "LensAuto"

    val isFront: Boolean
        get() {
            if (lensType == 4 || lensType == 7) return true
            val lower = cameraId.lowercase(Locale.ROOT)
            return lower.contains("front") || lower.contains("selfie")
        }

    val lensKind: CameraLensKind
        get() = when {
            isAutoLens -> CameraLensKind.AUTO
            lensType == 1 || lensType == 5 -> CameraLensKind.ULTRA_WIDE
            lensType == 2 -> CameraLensKind.WIDE_MAIN
            lensType == 3 || lensType == 6 -> CameraLensKind.TELEPHOTO
            lensType == 4 || lensType == 7 -> CameraLensKind.FRONT
            isFront -> CameraLensKind.FRONT
            opticalZoomFactor > 0f && opticalZoomFactor < 0.85f -> CameraLensKind.ULTRA_WIDE
            opticalZoomFactor >= 1.7f -> CameraLensKind.TELEPHOTO
            opticalZoomFactor > 0f -> CameraLensKind.WIDE_MAIN
            else -> CameraLensKind.UNKNOWN
        }

    val minZoomFactor: Float
        get() = if (zoomMin > 0f) zoomMin else if (opticalZoomFactor > 0f) opticalZoomFactor else 1f

    val maxZoomFactor: Float
        get() = if (zoomMax >= minZoomFactor && zoomMax > 0f) zoomMax else minZoomFactor

    val supportsContinuousZoom: Boolean get() = maxZoomFactor > minZoomFactor + 0.05f
    val supportsManualFocus: Boolean get() = !isFront

    /** 未禁用且未被相机标记为不可用。 */
    val isUsable: Boolean get() = !isDisabled && !isUnavailable
}

/** 拍摄帧率离散档位。 */
data class ShootingFrameRateOption(val num: Int, val den: Int = 1) {
    val value: Double get() = if (den == 0) 0.0 else num.toDouble() / den.toDouble()

    val displayLabel: String
        get() = when {
            den == 1001 && num == 24000 -> "23.976"
            den == 1001 && num == 30000 -> "29.97"
            den == 1001 && num == 60000 -> "59.94"
            den == 1 -> num.toString()
            else -> String.format(Locale.US, "%.2f", value)
        }
}

/** 变焦状态机对外可观察状态（[ProtocolEngine.zoomState]）。 */
data class ZoomState(
    val machineState: Int = 0, // 0 Idle, 1 SwitchingLens, 2 SendingZoom（对齐 CMZoomMachineState）
    val isInteracting: Boolean = false,
    val isLensLocked: Boolean = false,
    val activeCameraId: String? = null,
    val isFrontCamera: Boolean = false,
    val userTargetGlobalZoom: Float = 1f,
    val cameraActualGlobalZoom: Float = 1f,
    val effectiveMinGlobalZoom: Float = 0.5f,
    val effectiveMaxGlobalZoom: Float = 1f,
    val lensLocalZoomFactor: Float = 1f,
    val equivalentFocalLengthMm: Int = 0,
)

/** 协议层每秒诊断计数（对齐 `CMProtocolDiagSnapshot`）。 */
data class ProtocolDiagSnapshot(
    val totalMessages: Long = 0,
    val readPropResp: Long = 0,
    val propChanged: Long = 0,
    val sdpRequests: Long = 0,
    val framesDroppedEvents: Long = 0,
    val lastFramesDropped: Long = 0,
    val recordingStateMsgs: Long = 0,
    val recordingFormatMsgs: Long = 0,
    val otherPropMsgs: Long = 0,
    val propertyHistogram: LongArray = LongArray(64),
)

/**
 * 相机实时属性快照（对齐 `CMCameraState.h`，全部由 Protobuf v5.0 属性动态驱动）。
 * 派生属性（镜头/变焦范围/快门换算/时间码/格式文本）的换算逻辑与 `CMCameraState.m` 一致。
 */
data class CameraState(
    // 身份
    val deviceName: String? = null,
    val modelName: String? = null,
    val slateName: String? = null,
    val appVersion: String? = null,
    val supportedVideoCodecs: List<RemoteVideoCodec> = emptyList(),

    // 录制与时间码
    val isRecording: Boolean = false,
    val isWritingToStorage: Boolean = false,
    val isRecordingPaused: Boolean = false,
    val recordingStartSystemSeconds: Long = 0L,
    val recordingStartFrameCount: Long = 0L,
    val lastRecordedDurationSeconds: Long = 0L,
    val lastRecordedDurationFrames: Long = 0L,
    /** SystemClock.elapsedRealtime() 毫秒；本地乐观计时兜底（仅录制中有效）。 */
    val localRecordStartedMonotonicMs: Long = 0L,

    // 格式与帧率
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val colorSpace: Int = 0,
    val isOpenGate: Boolean = false,
    val fpsNum: Int = 0,
    val fpsDen: Int = 1,
    val fpsMinNum: Int = 0,
    val fpsMaxNum: Int = 0,
    /** 协议上报的离散拍摄帧率列表（REORDER/FRAME_RATE_RANGE）；空则回退标准列表。 */
    val protocolFrameRates: List<ShootingFrameRateOption> = emptyList(),

    // 曝光与色彩
    val isoAuto: Boolean = false,
    val iso: Int = 0,
    val isoMin: Int = 0,
    val isoMax: Int = 0,

    val shutterAuto: Boolean = false,
    val shutterDisplayMode: ShutterDisplayMode = ShutterDisplayMode.SPEED,
    val shutterSpeedDen: Int = 0,
    val shutterAngle: Float = 0f,
    val shutterMinDen: Int = 0,
    val shutterMaxDen: Int = 0,

    val whiteBalanceAuto: Boolean = false,
    val whiteBalanceKelvin: Int = 0,
    val wbMin: Int = 0,
    val wbMax: Int = 0,

    val tintAuto: Boolean = false,
    val tint: Int = 0,
    val tintMin: Int = 0,
    val tintMax: Int = 0,

    val exposureBiasEnabled: Boolean = false,
    val exposureCompStops: Float = 0f,
    val evMin: Float = 0f,
    val evMax: Float = 0f,

    // 镜头、对焦与变焦
    val activeCameraId: String? = null,
    val activeCameraAuto: Boolean = false,
    val supportsAutoLensSwitching: Boolean = false,
    val availableLenses: List<CameraLens> = emptyList(),
    val aperture: Float = 0f,
    val zoomFactor: Float = 1f,
    val focusAuto: Boolean = false,
    val focusLocked: Boolean = false,
    val aeAfLocked: Boolean = false,
    val focusValue: Float = 0f,
    val focusMin: Float = 0f,
    val focusMax: Float = 0f,
    val stabilizationLevel: Int = 0,

    // 电量、存储与音频
    val batteryPercentage: Float = -1f,
    val storageName: String? = null,
    val storageTotalBytes: Long = 0L,
    val storageFreeBytes: Long = 0L,
    val storageRuntimeSeconds: Long = 0L,
    val audioSourceName: String? = null,
    val audioChannels: Int = 0,

    // 其他与相机端 LUT 状态（用于双重 LUT 警示）
    val orientation: Int = 0,
    val isVerticalVideo: Boolean = false,
    val lightEnabled: Boolean = false,
    val lightValue: Int = 0,
    val availableLuts: List<String> = emptyList(),
    val selectedLut: String? = null,
    val isDisplayLut: Boolean = false,
    val isRecordLut: Boolean = false,
) {
    val frameRate: Double get() = if (fpsDen == 0) 0.0 else fpsNum.toDouble() / fpsDen.toDouble()

    val shutterIsAngle: Boolean get() = shutterDisplayMode == ShutterDisplayMode.ANGLE

    val formattedShootingFrameRate: String
        get() = ShootingFrameRateOption(
            if (fpsNum > 0) fpsNum else 30,
            if (fpsDen > 0) fpsDen else 1,
        ).displayLabel

    /** 离散拍摄帧率：优先协议列表，否则按 fpsMin/fpsMax 过滤标准档位。 */
    val availableShootingFrameRates: List<ShootingFrameRateOption>
        get() {
            if (protocolFrameRates.isNotEmpty()) return protocolFrameRates
            val lo = if (fpsMinNum > 0) fpsMinNum.toDouble() else 23.0
            val hi = if (fpsMaxNum > 0) fpsMaxNum.toDouble() else 60.0
            return STANDARD_FRAME_RATES.filter { it.value >= lo - 0.1 && it.value <= hi + 0.1 }
        }

    /** 按实际拍摄帧率把快门角度换算为 1/den（绝不使用监看帧率）。 */
    fun shutterSpeedDenominatorForAngle(angleDegrees: Float): Int {
        val fps = max(frameRate, 1.0)
        val ang = max(1.0, min(360.0, angleDegrees.toDouble()))
        val den = (360.0 * fps / ang).roundToLong().toInt()
        val minD = if (shutterMinDen > 0) shutterMinDen else fps.roundToLong().toInt()
        val maxD = if (shutterMaxDen > 0) shutterMaxDen else 8000
        val lo = min(minD, maxD)
        val hi = max(minD, maxD)
        return max(lo, min(hi, den))
    }

    fun shutterAngleForSpeedDenominator(den: Int): Float {
        if (den == 0) return 180f
        val fps = max(frameRate, 1.0)
        val ang = 360.0 * fps / den.toDouble()
        return max(1.0, min(360.0, ang)).toFloat()
    }

    val availableShutterSpeedDens: List<Int>
        get() {
            val fps = max(frameRate, 1.0)
            val lo = (if (shutterMaxDen > 0) min(shutterMinDen.takeIf { it > 0 } ?: fps.roundToLong().toInt(), shutterMaxDen) else fps.roundToLong().toInt())
                .coerceAtLeast(floor(fps).toInt())
            val hi = if (shutterMaxDen > 0) max(shutterMinDen.takeIf { it > 0 } ?: 8000, shutterMaxDen) else 8000
            return STD_SHUTTER_DENS.filter { it in lo..hi }
        }

    val availableShutterAngles: List<Float>
        get() {
            val fps = max(frameRate, 1.0)
            val maxD = if (shutterMaxDen > 0) max(shutterMinDen.takeIf { it > 0 } ?: 8000, shutterMaxDen) else 8000
            return STD_SHUTTER_ANGLES.filter { (360.0 * fps / it.toDouble()) <= maxD + 1.0 }
        }

    /** 当前激活镜头（按 activeCameraId 匹配；未同步时回退首镜头）。 */
    val activeLens: CameraLens?
        get() {
            val id = activeCameraId
            if (id.isNullOrEmpty()) return availableLenses.firstOrNull()
            return availableLenses.firstOrNull { it.cameraId == id }
        }

    val isFrontCameraActive: Boolean
        get() {
            val active = activeLens
            if (active != null) return active.isFront
            val lower = activeCameraId.orEmpty().lowercase(Locale.ROOT)
            return lower.contains("front") || lower.contains("selfie")
        }

    val hasFrontCamera: Boolean get() = availableLenses.any { it.isFront && it.isUsable }
    val hasRearCamera: Boolean get() = availableLenses.any { !it.isFront && !it.isAutoLens && it.isUsable }

    /** 当前侧别有效变焦下限：前置用自身范围，后置跨全部后置镜头（如 0.5x..15x）。 */
    val currentZoomMin: Float
        get() {
            val active = activeLens
            if (active != null && active.isFront) return active.minZoomFactor
            var rearMin = 0f
            for (lens in availableLenses) {
                if (!lens.isFront && !lens.isAutoLens && lens.isUsable) {
                    val m = lens.minZoomFactor
                    if (m > 0f && (rearMin <= 0f || m < rearMin)) rearMin = m
                }
            }
            if (rearMin > 0f) return rearMin
            return active?.minZoomFactor ?: 1f
        }

    val currentZoomMax: Float
        get() {
            val active = activeLens
            if (active != null && active.isFront) return active.maxZoomFactor
            var rearMax = 0f
            for (lens in availableLenses) {
                if (!lens.isFront && !lens.isAutoLens && lens.isUsable) {
                    if (lens.maxZoomFactor > rearMax) rearMax = lens.maxZoomFactor
                }
            }
            if (rearMax > 0f) return rearMax
            return active?.maxZoomFactor ?: 1f
        }

    /** 后置物理镜头光学倍率点（升序去重，±0.05 容差），如 [0.5, 1.0]。 */
    val rearOpticalZoomStops: List<Float>
        get() {
            val stops = ArrayList<Float>()
            for (lens in availableLenses) {
                if (lens.isFront || lens.isAutoLens || !lens.isUsable) continue
                val z = if (lens.opticalZoomFactor > 0f) lens.opticalZoomFactor else lens.minZoomFactor
                if (z <= 0f) continue
                if (stops.none { abs(it - z) < 0.05f }) stops.add(z)
            }
            stops.sort()
            return stops
        }

    /** 电量百分比整数；<0 表示未知。 */
    val batteryPercentInt: Int
        get() = when {
            batteryPercentage < 0f -> -1
            batteryPercentage <= 1f -> (batteryPercentage * 100f).roundToInt()
            else -> batteryPercentage.roundToInt()
        }

    val cameraLutEnabled: Boolean
        get() = !selectedLut.isNullOrEmpty() && (isDisplayLut || isRecordLut)

    val cameraLutName: String? get() = if (cameraLutEnabled) selectedLut else null

    /** 运行时间码 "HH:MM:SS:FF"（录制中按相机起始秒或本地单调时钟，否则显示上次录制时长）。 */
    fun formattedTimecode(nowSystemMs: Long = System.currentTimeMillis(), nowMonotonicMs: Long = SystemClock.elapsedRealtime()): String {
        val fps = max(frameRate, 1.0)
        var fpsInt = fps.roundToInt()
        if (fpsInt == 0) fpsInt = 30
        if (isRecording) {
            var elapsed = 0.0
            val nowUnix = nowSystemMs / 1000.0
            if (recordingStartSystemSeconds > 1_000_000_000L &&
                nowUnix >= recordingStartSystemSeconds.toDouble() &&
                nowUnix - recordingStartSystemSeconds.toDouble() < 86400.0
            ) {
                elapsed = nowUnix - recordingStartSystemSeconds.toDouble()
            } else if (localRecordStartedMonotonicMs > 0L) {
                elapsed = max(0.0, (nowMonotonicMs - localRecordStartedMonotonicMs) / 1000.0)
            }
            val totalFrames = (elapsed * fps).toLong()
            val ff = (totalFrames % fpsInt).toInt()
            val totalSecs = totalFrames / fpsInt
            val ss = (totalSecs % 60).toInt()
            val mm = ((totalSecs / 60) % 60).toInt()
            val hh = ((totalSecs / 3600) % 24).toInt()
            return String.format(Locale.US, "%02d:%02d:%02d:%02d", hh, mm, ss, ff)
        }
        val secs = lastRecordedDurationSeconds
        val ff = (lastRecordedDurationFrames % fpsInt).toInt()
        val ss = (secs % 60).toInt()
        val mm = ((secs / 60) % 60).toInt()
        val hh = ((secs / 3600) % 24).toInt()
        return String.format(Locale.US, "%02d:%02d:%02d:%02d", hh, mm, ss, ff)
    }

    /** 快门显示文本："1/48"、"180°"、"A 1/48"、"A 180°"、"AUTO"。 */
    fun formattedShutter(): String {
        if (shutterDisplayMode == ShutterDisplayMode.ANGLE) {
            val ang = if (shutterAngle > 0f) shutterAngle else shutterAngleForSpeedDenominator(shutterSpeedDen)
            val valText = if (abs(ang - ang.roundToInt()) < 0.05f) String.format(Locale.US, "%.0f°", ang)
            else String.format(Locale.US, "%.1f°", ang)
            return if (shutterAuto) "A $valText" else valText
        }
        val den = if (shutterSpeedDen > 0) shutterSpeedDen else shutterSpeedDenominatorForAngle(shutterAngle)
        if (den > 0) return if (shutterAuto) "A 1/$den" else "1/$den"
        return if (shutterAuto) "AUTO" else "--"
    }

    /** 存储剩余可录制时长："2h 06m" / "18m" / "--"。 */
    fun formattedRemainingStorage(): String {
        if (storageRuntimeSeconds <= 0L) return "--"
        val mins = storageRuntimeSeconds / 60
        val hours = mins / 60
        val remMins = mins % 60
        return if (hours > 0) String.format(Locale.US, "%dh %02dm", hours, remMins)
        else String.format(Locale.US, "%dm", remMins)
    }

    companion object {
        val STANDARD_FRAME_RATES: List<ShootingFrameRateOption> = listOf(
            ShootingFrameRateOption(24000, 1001),
            ShootingFrameRateOption(24, 1),
            ShootingFrameRateOption(25, 1),
            ShootingFrameRateOption(30000, 1001),
            ShootingFrameRateOption(30, 1),
            ShootingFrameRateOption(50, 1),
            ShootingFrameRateOption(60000, 1001),
            ShootingFrameRateOption(60, 1),
        )
        val STD_SHUTTER_DENS: List<Int> =
            listOf(24, 25, 30, 48, 50, 60, 96, 100, 120, 180, 200, 240, 250, 500, 1000, 2000, 4000, 8000)
        val STD_SHUTTER_ANGLES: List<Float> =
            listOf(11.2f, 22.5f, 45.0f, 90.0f, 120.0f, 144.0f, 172.8f, 180.0f, 270.0f, 360.0f)
    }
}

/** 发现的局域网相机（NSD/Bonjour 或手动 IP）。 */
data class DiscoveredCamera(
    val cameraKey: String,
    val serviceName: String,
    val displayName: String,
    val modelName: String? = null,
    val slateName: String? = null,
    val host: String,
    val port: Int = CameraDiscovery.DEFAULT_PORT,
    val isManual: Boolean = false,
) {
    companion object {
        /** 手动 IP 条目：key = `manual-<host>:<port>`。 */
        fun manual(host: String, port: Int = CameraDiscovery.DEFAULT_PORT, name: String? = null): DiscoveredCamera {
            val h = host.trim()
            val key = "manual-${h.lowercase(Locale.ROOT)}:$port"
            return DiscoveredCamera(
                cameraKey = key,
                serviceName = "",
                displayName = name?.takeIf { it.isNotBlank() } ?: h,
                host = h,
                port = port,
                isManual = true,
            )
        }
    }
}

/** 连接请求（PIN 仅运行时传入，绝不硬编码/落明文）。 */
data class ConnectionRequest(
    val host: String,
    val port: Int = CameraDiscovery.DEFAULT_PORT,
    val pin: String,
    val deviceName: String? = null,
    val modelName: String? = null,
)
