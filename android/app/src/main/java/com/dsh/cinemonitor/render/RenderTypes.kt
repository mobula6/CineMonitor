package com.dsh.cinemonitor.render

/**
 * 渲染辅助枚举与配置（对齐 iPad 版 `CineMonitor/Render/CMRenderConfig.h`）。
 * 所有字段默认值与 iOS `CMRenderConfigDefault()` 保持一致。
 */
enum class PeakingColor { RED, GREEN, BLUE, WHITE }

enum class PeakingSensitivity(val threshold: Float) {
    LOW(0.55f),
    MEDIUM(0.34f),
    HIGH(0.20f),
}

enum class FrameGuideAspect(val ratio: Float) {
    NONE(0f),
    RATIO_239(2.39f),
    RATIO_200(2.00f),
    RATIO_185(1.85f),
    RATIO_916(9f / 16f),
}

enum class ScopeMode { OFF, HISTOGRAM_LUMA, HISTOGRAM_RGB, WAVEFORM_LUMA }

enum class VideoRotation(val degrees: Int) {
    ROTATION_0(0),
    ROTATION_90(90),
    ROTATION_180(180),
    ROTATION_270(270),
}

/**
 * 监看渲染配置。
 * - [isRecording] / [isSignalLost] / [isFullRangeYuv] 由 App 层根据协议/媒体状态覆盖，UI 不要手工设置。
 * - [zoomScale] 为监看端本地放大（1.0–4.0x），与相机光学变焦 `CameraState.zoomFactor` 无关。
 * - [panOffsetX]/[panOffsetY] 为归一化平移量（-0.5..0.5）。
 */
data class RenderConfig(
    val peakingEnabled: Boolean = false,
    val peakingColor: PeakingColor = PeakingColor.RED,
    val peakingSensitivity: PeakingSensitivity = PeakingSensitivity.MEDIUM,
    val peakingMonoBackground: Boolean = false,

    val zebraEnabled: Boolean = false,
    val zebraHighThreshold: Float = 0.95f,
    val zebraMidEnabled: Boolean = false,
    val zebraMidThreshold: Float = 0.70f,

    val falseColorEnabled: Boolean = false,

    val lutEnabled: Boolean = false,

    val frameGuideAspect: FrameGuideAspect = FrameGuideAspect.NONE,
    val frameMatteOpacity: Float = GUIDE_DEFAULT_MATTE_OPACITY,
    val ruleOfThirdsEnabled: Boolean = false,
    val centerCrossEnabled: Boolean = false,
    val safeAreaEnabled: Boolean = false,

    /** 峰值混合强度 0..1（P2-2；`CM_PeakingMix`，默认 1.0）。 */
    val peakingMix: Float = 1.0f,
    /** 安全框比例分子；0 = 跟随画面（P1-11；`CM_SafeAreaAspectNum`，默认 16）。 */
    val safeAreaAspectNum: Int = SAFE_AREA_DEFAULT_ASPECT_NUM,
    /** 安全框比例分母，≥1（`CM_SafeAreaAspectDen`，默认 9）。 */
    val safeAreaAspectDen: Int = SAFE_AREA_DEFAULT_ASPECT_DEN,
    /** 安全框宽度百分比 50..100（`CM_SafeAreaWidthPercent`，默认 90）。 */
    val safeAreaWidthPercent: Float = SAFE_AREA_DEFAULT_WIDTH_PERCENT,

    val rotation: VideoRotation = VideoRotation.ROTATION_0,
    val mirrorHorizontal: Boolean = false,
    val flipVertical: Boolean = false,
    val zoomScale: Float = 1.0f,
    val panOffsetX: Float = 0f,
    val panOffsetY: Float = 0f,

    val scopeMode: ScopeMode = ScopeMode.OFF,

    val isRecording: Boolean = false,
    val isSignalLost: Boolean = false,
    val isFullRangeYuv: Boolean = false,
) {
    /** 峰值对焦 Sobel 阈值（0.55 / 0.34 / 0.20）。 */
    val peakingThreshold: Float get() = peakingSensitivity.threshold

    /**
     * 合法性规整（契约 §1.4 / §2.1）：`safeAreaAspectNum < 0 → 0`；`safeAreaAspectDen <= 0 → 1`；
     * `safeAreaWidthPercent` clamp 50..100；`frameMatteOpacity` 归整到冻结档位 0.5/0.75/1.0；
     * `peakingMix` clamp 0..1。
     */
    fun sanitized(): RenderConfig = copy(
        frameMatteOpacity = normalizeMatteOpacity(frameMatteOpacity),
        peakingMix = if (peakingMix.isNaN()) 1.0f else peakingMix.coerceIn(0f, 1f),
        safeAreaAspectNum = sanitizeAspectNum(safeAreaAspectNum),
        safeAreaAspectDen = sanitizeAspectDen(safeAreaAspectDen),
        safeAreaWidthPercent = clampSafeAreaWidth(safeAreaWidthPercent),
    )

    companion object {
        // 安全框 / 遮罩共享常量（双端同名语义；契约 §2.1 / §1.4）
        const val GUIDE_DEFAULT_MATTE_OPACITY = 0.5f
        const val GUIDE_MATTE_LIGHT = 0.50f
        const val GUIDE_MATTE_MEDIUM = 0.75f
        const val GUIDE_MATTE_DEEP = 1.00f
        const val SAFE_AREA_DEFAULT_ASPECT_NUM = 16
        const val SAFE_AREA_DEFAULT_ASPECT_DEN = 9
        const val SAFE_AREA_DEFAULT_WIDTH_PERCENT = 90.0f
        const val SAFE_AREA_MIN_WIDTH_PERCENT = 50.0f
        const val SAFE_AREA_MAX_WIDTH_PERCENT = 100.0f
        const val SAFE_AREA_CENTER_CROSS_ARM_DP = 14.0f

        fun sanitizeAspectNum(num: Int): Int = if (num < 0) 0 else num

        fun sanitizeAspectDen(den: Int): Int = if (den <= 0) 1 else den

        fun clampSafeAreaWidth(percent: Float): Float =
            if (percent.isNaN()) SAFE_AREA_DEFAULT_WIDTH_PERCENT
            else percent.coerceIn(SAFE_AREA_MIN_WIDTH_PERCENT, SAFE_AREA_MAX_WIDTH_PERCENT)

        /** 遮罩浓度只允许冻结档位 0.50 / 0.75 / 1.00；其余值归整到最近档位。 */
        fun normalizeMatteOpacity(opacity: Float): Float {
            if (opacity.isNaN()) return GUIDE_DEFAULT_MATTE_OPACITY
            return when {
                opacity <= (GUIDE_MATTE_LIGHT + GUIDE_MATTE_MEDIUM) * 0.5f -> GUIDE_MATTE_LIGHT
                opacity <= (GUIDE_MATTE_MEDIUM + GUIDE_MATTE_DEEP) * 0.5f -> GUIDE_MATTE_MEDIUM
                else -> GUIDE_MATTE_DEEP
            }
        }

        val DEFAULT = RenderConfig()
    }
}
