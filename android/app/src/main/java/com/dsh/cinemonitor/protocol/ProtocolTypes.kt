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
            // 实测 Xiaomi Blackmagic Camera 3.3.2：lens_type 1=超广角(15mm)，2=自动(25mm)，
            // 3=长焦(49mm)，4=前置，5=广角主摄(25mm)。5 不可再归入超广角（否则主摄徽标显示“超广”）。
            lensType == 1 -> CameraLensKind.ULTRA_WIDE
            lensType == 2 || lensType == 5 -> CameraLensKind.WIDE_MAIN
            lensType == 3 || lensType == 6 -> CameraLensKind.TELEPHOTO
            lensType == 4 || lensType == 7 -> CameraLensKind.FRONT
            isFront -> CameraLensKind.FRONT
            opticalZoomFactor > 0f && opticalZoomFactor < 0.85f -> CameraLensKind.ULTRA_WIDE
            opticalZoomFactor >= 1.7f -> CameraLensKind.TELEPHOTO
            opticalZoomFactor > 0f -> CameraLensKind.WIDE_MAIN
            else -> CameraLensKind.UNKNOWN
        }

    /**
     * 相机 `CAM_ZOOM` 上报单位与“全局倍率（相对主摄 1x）”的换算系数。
     *
     * 实测：
     * - Xiaomi 3.3.2：Lens15mm(optical=0.6, zoomMin=1, zoomMax=10) 上报 1.0..10.0（镜头本地倍率，1.0=光变基点
     *   0.6x 全局）；Lens49mm(optical=2, zoomMin=1, zoomMax=10) 上报 1.0..10.0（光变基点 2.0x 全局）；
     * - iPhone Blackmagic Camera：Lens13mm(optical=0.5, zoomMin=0.5, zoomMax=15) 上报 0.5..15.0（已是全局倍率）。
     * 因此：`zoomMin` 自身就是全局尺度（≈optical 或 <1，如 0.5/0.6）→ 系数 1；否则为镜头本地尺度（从 1 起算）→ 系数 optical。
     */
    val cameraZoomGlobalScale: Float
        get() {
            if (zoomMin <= 0f) return 1f
            val optical = if (opticalZoomFactor > 0f) opticalZoomFactor else 1f
            if (abs(zoomMin - optical) <= 0.05f || zoomMin < 0.95f) return 1f
            return optical
        }

    /** 相机 `CAM_ZOOM` 原生范围下限（相机上报单位）。 */
    val cameraZoomMin: Float
        get() = if (zoomMin > 0f) zoomMin else if (opticalZoomFactor > 0f) opticalZoomFactor else 1f

    /** 相机 `CAM_ZOOM` 原生范围上限（相机上报单位）。 */
    val cameraZoomMax: Float
        get() = if (zoomMax >= cameraZoomMin && zoomMax > 0f) zoomMax else cameraZoomMin

    /** 全局倍率（相对主摄 1x）下限。 */
    val minZoomFactor: Float
        get() = cameraZoomMin * cameraZoomGlobalScale

    /** 全局倍率（相对主摄 1x）上限。 */
    val maxZoomFactor: Float
        get() = cameraZoomMax * cameraZoomGlobalScale

    /** 镜头光变基点（全局倍率，如 0.6 / 1.0 / 2.0）。 */
    val opticalBaseGlobalZoom: Float
        get() = if (opticalZoomFactor > 0f) opticalZoomFactor else minZoomFactor

    /** 相机原生 `CAM_ZOOM` 值 → 全局倍率。 */
    fun cameraToGlobalZoom(cameraZoom: Float): Float = cameraZoom * cameraZoomGlobalScale

    /** 全局倍率 → 相机原生 `CAM_ZOOM` 写入值。 */
    fun globalToCameraZoom(globalZoom: Float): Float {
        val s = cameraZoomGlobalScale
        return if (s > 0f) globalZoom / s else globalZoom
    }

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
    // P1-13 回读保护：写 ACK 后结算窗口（误差 < 0.03 或 0.6s 超时退出）
    val isSettling: Boolean = false,
    val hasPendingTarget: Boolean = false,
    val pendingTargetGlobalZoom: Float = 1f,
    /** isInteracting || isSettling || hasPendingTarget || machineState != Idle：为 true 时 UI 不得用回读覆盖目标。 */
    val isTargetAuthoritative: Boolean = false,
)

/**
 * 快门角度/速度连续映射纯函数（P1-7；供 UI/协议/单测共享）。
 *
 * 语义与 `CameraState.shutterSpeedDenominatorForAngle` / `shutterAngleForSpeedDenominator` 一致：
 * 曝光时间 = angle / (360 × fps) ⇒ den = 360 × fps / angle；angle = 360 × fps / den。
 * 角度可选 11.25°–360°，步进 0.5°；速度 den 在 [1, 8000] 对数连续。
 */
object ShutterMath {
    const val MIN_ANGLE_DEGREES = 11.25
    const val MAX_ANGLE_DEGREES = 360.0
    const val ANGLE_STEP_DEGREES = 0.5
    const val MIN_SPEED_DEN = 1.0
    const val MAX_SPEED_DEN = 8000.0

    /** den = round(360 × fps / angle)，角度钳制到 [1, 360]，fps 下限 1.0（对齐 iPad）。 */
    fun denominatorForAngle(angleDegrees: Double, fps: Double): Int {
        val f = max(fps, 1.0)
        val ang = angleDegrees.coerceIn(1.0, 360.0)
        return (360.0 * f / ang).roundToLong().toInt()
    }

    /** 逆换算 angle = 360 × fps / den（den<=0 返回 180°；结果钳制到 [1, 360]）。 */
    fun angleForDenominator(den: Int, fps: Double): Double {
        if (den <= 0) return 180.0
        val f = max(fps, 1.0)
        return (360.0 * f / den.toDouble()).coerceIn(1.0, 360.0)
    }

    /** 把连续角度吸附到 0.5° 步进并钳制到 [11.25, 360]。 */
    fun snapAngle(angleDegrees: Double): Double {
        val snapped = kotlin.math.round(angleDegrees / ANGLE_STEP_DEGREES) * ANGLE_STEP_DEGREES
        return snapped.coerceIn(MIN_ANGLE_DEGREES, MAX_ANGLE_DEGREES)
    }

    /** 把速度分母钳制到 [1, 8000]。 */
    fun clampDenominator(den: Double): Double = den.coerceIn(MIN_SPEED_DEN, MAX_SPEED_DEN)
}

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
    /** P1-14：写响应缺失/0/不匹配 controller_message_id 的计数（不猜 FIFO）。 */
    val unmatchedWriteResponses: Long = 0,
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
    /** 全局变焦倍率（相对主摄 1x；已按当前镜头 [CameraLens.cameraZoomGlobalScale] 从相机原生 CAM_ZOOM 换算）。 */
    val zoomFactor: Float = 1f,
    /** 相机原生 `CAM_ZOOM` 上报值（镜头本地尺度；用于 ACTIVE_CAM/AVAILABLE_CAMS 到达后重新换算全局倍率）。 */
    val zoomFactorRaw: Float = 0f,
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

    // ---- P2-4 扩展相机属性（契约 §6 属性矩阵）----
    /** 17 CAM_FOCUS_MARKERS（只读，诊断/状态）。 */
    val focusMarkerPos: Float = 0f,
    val focusMarkerState: Int = 0,
    /** 20 STATE（只读）。 */
    val cameraStateCode: Int = 0,
    /** 21 CLOUD_STATE（只读；收到即置 true）。 */
    val cloudStateRawPresent: Boolean = false,
    /** 31 CAM_APERTURE_VALUES（只读列表）。 */
    val availableApertures: List<Float> = emptyList(),
    val apertureLensName: String = "",
    /** 32 CAM_STABILIZATION_VALUES（只读列表）。 */
    val availableStabilizationLevels: List<Int> = emptyList(),
    val stabilizationLensName: String = "",
    /** 35 AVAILABLE_SETTINGS_PRESETS（只读列表；实测空）。 */
    val availableSettingsPresets: List<String> = emptyList(),
    /** 36 SETTINGS_PRESET（只读；非空时为当前值，空/未提供为 null）。 */
    val settingsPreset: String? = null,
    /** 37 CAM_ZOOM_TRANSITION（只读，诊断）。 */
    val zoomTransition: Float = 0f,
    /** 38 AVAILABLE_AUTO_EXPOSURE_PREFERENCES（只读列表）。 */
    val availableAutoExposurePreferences: List<Int> = emptyList(),
    /** 39 CAM_AUTO_EXPOSURE_PREFERENCE（当前值）。 */
    val autoExposurePreference: Int = 0,
    /** 43 CONTINUOUS_RECORDING 读/写无响应 → 诊断标记（相机未提供）。 */
    val continuousRecordingUnsupported: Boolean = false,
    /** 44 FLICKER_FREE_SHUTTER 读/写无响应 → 诊断标记（相机未提供）。 */
    val flickerFreeShutterUnsupported: Boolean = false,
    /** 属性 34（CAM_FOCUS_RANGE）是否已由相机上报（未上报前 focuMin/Max 为默认值，不做范围拒绝）。 */
    val focusRangeFromCamera: Boolean = false,
) {
    /**
     * P1-14 动态范围可用性：仅当相机回报属性 27/25/26 后才可用（零值/非法组合视为未收到，
     * 禁止回退硬编码 50–3200 / 32–6400 / 2500–10000）。
     */
    val isIsoRangeAvailable: Boolean get() = isoMin > 0 && isoMax >= isoMin
    val isWbRangeAvailable: Boolean get() = wbMin > 0 && wbMax >= wbMin
    val isTintRangeAvailable: Boolean get() = (tintMin != 0 || tintMax != 0) && tintMax >= tintMin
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

    /** 快门速度分母有效范围（`shutterMinDen..shutterMaxDen`；缺失时按拍摄帧率/8000 兜底并排序）。 */
    val shutterDenRange: IntRange
        get() {
            val fps = frameRate
            val fallbackMin = if (fps > 0.0) fps.roundToInt().coerceAtLeast(1) else 1
            val rawMin = if (shutterMinDen > 0) shutterMinDen else fallbackMin
            val rawMax = if (shutterMaxDen > 0) shutterMaxDen else 8000
            return min(rawMin, rawMax)..max(rawMin, rawMax)
        }

    /**
     * P1-7 角度模式可行范围：等效 den 必须落于 [shutterMinDen, shutterMaxDen]，再钳制到 11.25°–360°。
     * `frameRate <= 0` 时返回 null（禁止换算与写入）。
     */
    fun feasibleShutterAngleRange(): ClosedFloatingPointRange<Float>? {
        val fps = frameRate
        if (fps <= 0.0) return null
        val den = shutterDenRange
        val lo = (360.0 * fps / den.last.toDouble()).coerceIn(ShutterMath.MIN_ANGLE_DEGREES, ShutterMath.MAX_ANGLE_DEGREES)
        val hi = (360.0 * fps / den.first.toDouble()).coerceIn(ShutterMath.MIN_ANGLE_DEGREES, ShutterMath.MAX_ANGLE_DEGREES)
        return if (lo <= hi) lo.toFloat()..hi.toFloat() else hi.toFloat()..lo.toFloat()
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

    /** Common clock for the regular timecode and the clean feed's seconds display. */
    fun recordingElapsedMs(nowSystemMs: Long = System.currentTimeMillis(),
                           nowMonotonicMs: Long = SystemClock.elapsedRealtime()): Long {
        if (!isRecording) return 0L
        val delta = nowSystemMs - recordingStartSystemSeconds * 1000L
        if (recordingStartSystemSeconds > 1_000_000_000L && delta in 0L until 86_400_000L) return delta
        return if (localRecordStartedMonotonicMs > 0L)
            (nowMonotonicMs-localRecordStartedMonotonicMs).coerceAtLeast(0L) else 0L
    }

    /** 运行时间码 "HH:MM:SS:FF"（录制中按相机起始秒或本地单调时钟，否则显示上次录制时长）。 */
    fun formattedTimecode(nowSystemMs: Long = System.currentTimeMillis(), nowMonotonicMs: Long = SystemClock.elapsedRealtime()): String {
        val fps = max(frameRate, 1.0)
        var fpsInt = fps.roundToInt()
        if (fpsInt == 0) fpsInt = 30
        if (isRecording) {
            // Count elapsed wall seconds independently of fractional frame rates.
            val millis = recordingElapsedMs(nowSystemMs,nowMonotonicMs)
            val totalSecs = millis / 1000L
            val ff = ((millis % 1000L) * fps / 1000.0).toInt().coerceAtMost(fpsInt - 1)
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
