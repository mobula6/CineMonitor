package com.dsh.cinemonitor.render

/**
 * 示波器数据（由 [MonitorRenderer.Listener] 以主线程 ≤30Hz 回调）。
 *
 * - [HistogramData.bins]：1024 个 uint32 桶，布局与 iPad 版一致：
 *   `[0..255]` = R，`[256..511]` = G，`[512..767]` = B，`[768..1023]` = Luma。
 * - [WaveformData.grid]：`256 * 128` 个 uint32 密度计数，row 0 = 0 IRE（底部），row 127 = 100 IRE（顶部）。
 *   触发模式恒为 luma（`ScopeMode.WAVEFORM_LUMA`）。
 */
class HistogramData(val bins: IntArray) {
    init {
        require(bins.size == HISTOGRAM_BINS) { "bins must be $HISTOGRAM_BINS" }
    }

    companion object {
        const val HISTOGRAM_BINS = 1024
        fun empty(): HistogramData = HistogramData(IntArray(HISTOGRAM_BINS))
    }
}

class WaveformData(val grid: IntArray) {
    init {
        require(grid.size == WAVEFORM_COLS * WAVEFORM_ROWS) { "grid must be ${WAVEFORM_COLS * WAVEFORM_ROWS}" }
    }

    companion object {
        const val WAVEFORM_COLS = 256
        const val WAVEFORM_ROWS = 128
        fun empty(): WaveformData = WaveformData(IntArray(WAVEFORM_COLS * WAVEFORM_ROWS))
    }
}

/** 渲染层统计（供诊断中心与 1Hz 遥测）。 */
data class RenderStats(
    val lastRenderMs: Double = 0.0,
    val avgRenderMs: Double = 0.0,
    val framesRendered: Long = 0L,
    val isReady: Boolean = false,
)
