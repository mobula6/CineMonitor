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
    val frameMatteOpacity: Float = 0.5f,
    val ruleOfThirdsEnabled: Boolean = false,
    val centerCrossEnabled: Boolean = false,
    val safeAreaEnabled: Boolean = false,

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

    companion object {
        val DEFAULT = RenderConfig()
    }
}
