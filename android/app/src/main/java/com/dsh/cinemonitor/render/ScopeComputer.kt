package com.dsh.cinemonitor.render

import kotlin.math.log2
import kotlin.math.min

/** Rec.709 YUV↔RGB 与亮度运算（与 `CMMetalShaders.h` 中 `cm_yuv_to_rgb` / luma 权重逐常量一致）。 */
object ColorMath {
    const val LUMA_R = 0.2126f
    const val LUMA_G = 0.7152f
    const val LUMA_B = 0.0722f

    /**
     * 对齐 MSL `cm_yuv_to_rgb`（`CMMetalShaders.h:145-158`）：
     * limited（Video）范围 Y: 16..235、Cb/Cr: 16..240，full 范围 0..255；Rec.709 系数，输出 clamp 0..1。
     */
    fun yuvToRgb(y: Float, cb: Float, cr: Float, fullRange: Boolean, out: FloatArray) {
        val yy = if (fullRange) y else (y - (16f / 255f)) * (255f / 219f)
        var cbb = cb - 0.5f
        var crr = cr - 0.5f
        if (!fullRange) {
            cbb *= (255f / 224f)
            crr *= (255f / 224f)
        }
        val r = yy + 1.5748f * crr
        val g = yy - 0.1873f * cbb - 0.4681f * crr
        val b = yy + 1.8556f * cbb
        out[0] = r.coerceIn(0f, 1f)
        out[1] = g.coerceIn(0f, 1f)
        out[2] = b.coerceIn(0f, 1f)
    }

    fun luma709(r: Float, g: Float, b: Float): Float = r * LUMA_R + g * LUMA_G + b * LUMA_B
}

/**
 * CPU 示波器计算（GLES 3.0 基线：对齐 Metal compute 4×4 降采样内核 `cm_scope_histogram_kernel`
 * 与 `cm_scope_waveform_kernel`（`CMMetalShaders.h:261-321`）的采样口径与输出布局）。
 *
 * - 采样步长 4 像素：`px = 0,4,8,...`（对应 Metal `gid * 4`，覆盖区域 ⌈w/4⌉×⌈h/4⌉，1080p 为 129,600 点）；
 * - 直方图：Y 取 `(px.x, px.y)`，色度取 `(px.x>>1, px.y>>1)`（最近邻，非双线性）；
 *   1024 桶布局 `[0..255]=R, [256..511]=G, [512..767]=B, [768..1023]=Luma`；
 *   分桶 `clamp(uint(v*255+0.5),0,255)`；
 * - 波形：仅原始 Y 平面；limited 范围先归一化到 0..1 并 clamp；列为 `min(px.x*256/w,255)`，
 *   行为 `min(uint(luma*127+0.5),127)`（row 0 = 0 IRE 底部，row 127 = 100 IRE 顶部）。
 *
 * 计算发生在渲染线程（`onVideoFrame` 只交接引用），按 1/30s 节流；结果拷贝后回调主线程。
 */
object ScopeComputer {
    const val HISTOGRAM_BINS = 1024
    const val WAVEFORM_COLS = 256
    const val WAVEFORM_ROWS = 128
    const val WAVEFORM_SIZE = WAVEFORM_COLS * WAVEFORM_ROWS
    const val DOWNSAMPLE = 4
    /**
     * 示波器更新节流（对齐 iOS `kCMScopeMinInterval = 1/30s` ≈ 33.33ms）。
     * 取 33.0ms（上限 30.3Hz）而非 33.33ms：60Hz 显示下相邻两帧间隔约 33.3ms，
     * 恰好可能略小于 1/30s 而跌到每 3 帧更新一次（20Hz）；33.0ms 保证稳定 ~30Hz 且仍 ≤30.3Hz。
     */
    const val MIN_INTERVAL_NANOS = 33_000_000L

    /** 复用缓冲（渲染线程单持有），避免每帧分配 Y/Cb/Cr 临时数组。 */
    class Scratch {
        var width = 0
            private set
        var height = 0
            private set
        lateinit var y: ByteArray
            private set
        lateinit var cb: ByteArray
            private set
        lateinit var cr: ByteArray
            private set
        lateinit var row: ByteArray
            private set

        fun ensure(w: Int, h: Int) {
            if (w == width && h == height && ::y.isInitialized) return
            width = w
            height = h
            val cw = maxOf(1, w / 2)
            val ch = maxOf(1, h / 2)
            y = ByteArray(w * h)
            cb = ByteArray(cw * ch)
            cr = ByteArray(cw * ch)
            row = ByteArray(maxOf(cw * 2, cw * 4))
        }
    }

    /**
     * 平面数组版直方图（渲染热路径）：先由 [FrameReader.copyYTo] / [FrameReader.copyChromaTo]
     * 批量拷贝到 [Scratch]，再按 4×4 步长采样计算。语义与 [computeHistogram] 完全一致。
     */
    fun computeHistogramPlanes(
        width: Int,
        height: Int,
        yPlane: ByteArray,
        cbPlane: ByteArray,
        crPlane: ByteArray,
        fullRange: Boolean,
        out: IntArray = IntArray(HISTOGRAM_BINS),
    ): IntArray {
        java.util.Arrays.fill(out, 0, HISTOGRAM_BINS, 0)
        val cw = maxOf(1, width / 2)
        val rgb = FloatArray(3)
        var py = 0
        while (py < height) {
            val cy = py shr 1
            val yRow = py * width
            val cRow = cy * cw
            var px = 0
            while (px < width) {
                val y = (yPlane[yRow + px].toInt() and 0xFF) * (1f / 255f)
                val cx = px shr 1
                val cb = (cbPlane[cRow + cx].toInt() and 0xFF) * (1f / 255f)
                val cr = (crPlane[cRow + cx].toInt() and 0xFF) * (1f / 255f)
                ColorMath.yuvToRgb(y, cb, cr, fullRange, rgb)
                val luma = ColorMath.luma709(rgb[0], rgb[1], rgb[2])
                out[(rgb[0] * 255f + 0.5f).toInt().coerceIn(0, 255)]++
                out[256 + (rgb[1] * 255f + 0.5f).toInt().coerceIn(0, 255)]++
                out[512 + (rgb[2] * 255f + 0.5f).toInt().coerceIn(0, 255)]++
                out[768 + (luma * 255f + 0.5f).toInt().coerceIn(0, 255)]++
                px += DOWNSAMPLE
            }
            py += DOWNSAMPLE
        }
        return out
    }

    /** 平面数组版亮度波形（渲染热路径）。语义与 [computeWaveform] 完全一致。 */
    fun computeWaveformPlane(
        width: Int,
        height: Int,
        yPlane: ByteArray,
        fullRange: Boolean,
        out: IntArray = IntArray(WAVEFORM_SIZE),
    ): IntArray {
        java.util.Arrays.fill(out, 0, WAVEFORM_SIZE, 0)
        var py = 0
        while (py < height) {
            val yRow = py * width
            var px = 0
            while (px < width) {
                val raw = (yPlane[yRow + px].toInt() and 0xFF) * (1f / 255f)
                val luma = if (fullRange) {
                    raw
                } else {
                    ((raw - (16f / 255f)) * (255f / 219f)).coerceIn(0f, 1f)
                }
                val col = min((px * WAVEFORM_COLS) / width, WAVEFORM_COLS - 1)
                val row = min((luma * 127f + 0.5f).toInt(), WAVEFORM_ROWS - 1)
                out[row * WAVEFORM_COLS + col]++
                px += DOWNSAMPLE
            }
            py += DOWNSAMPLE
        }
        return out
    }

    /** 计算 1024 桶直方图并写入 [out]（长度 ≥1024；先清零）。 */
    fun computeHistogram(reader: FrameReader, fullRange: Boolean, out: IntArray = IntArray(HISTOGRAM_BINS)): IntArray {
        java.util.Arrays.fill(out, 0, HISTOGRAM_BINS, 0)
        val rgb = FloatArray(3)
        val w = reader.width
        val h = reader.height
        var py = 0
        while (py < h) {
            val cy = py shr 1
            var px = 0
            while (px < w) {
                val y = reader.sampleY(px, py) * (1f / 255f)
                val cx = px shr 1
                val cb = reader.sampleCb(cx, cy) * (1f / 255f)
                val cr = reader.sampleCr(cx, cy) * (1f / 255f)
                ColorMath.yuvToRgb(y, cb, cr, fullRange, rgb)
                val luma = ColorMath.luma709(rgb[0], rgb[1], rgb[2])
                val rBin = (rgb[0] * 255f + 0.5f).toInt().coerceIn(0, 255)
                val gBin = (rgb[1] * 255f + 0.5f).toInt().coerceIn(0, 255)
                val bBin = (rgb[2] * 255f + 0.5f).toInt().coerceIn(0, 255)
                val lBin = (luma * 255f + 0.5f).toInt().coerceIn(0, 255)
                out[rBin]++
                out[256 + gBin]++
                out[512 + bBin]++
                out[768 + lBin]++
                px += DOWNSAMPLE
            }
            py += DOWNSAMPLE
        }
        return out
    }

    /** 计算 256×128 亮度波形密度网格并写入 [out]（长度 ≥32768；先清零）。 */
    fun computeWaveform(reader: FrameReader, fullRange: Boolean, out: IntArray = IntArray(WAVEFORM_SIZE)): IntArray {
        java.util.Arrays.fill(out, 0, WAVEFORM_SIZE, 0)
        val w = reader.width
        val h = reader.height
        var py = 0
        while (py < h) {
            var px = 0
            while (px < w) {
                val raw = reader.sampleY(px, py) * (1f / 255f)
                val luma = if (fullRange) {
                    raw
                } else {
                    ((raw - (16f / 255f)) * (255f / 219f)).coerceIn(0f, 1f)
                }
                val col = min((px * WAVEFORM_COLS) / w, WAVEFORM_COLS - 1)
                val row = min((luma * 127f + 0.5f).toInt(), WAVEFORM_ROWS - 1)
                out[row * WAVEFORM_COLS + col]++
                px += DOWNSAMPLE
            }
            py += DOWNSAMPLE
        }
        return out
    }
}

/**
 * 示波器/伪色叠加层绘制辅助（纯数学，供 UI 自绘或单测对照 iPad `CMScopeOverlayView.m`）。
 * 不涉及 Android View/Canvas 依赖。
 */
object ScopeRenderMath {

    /**
     * 直方图通道归一化曲线，对齐 `CMScopeOverlayView.m:161-180`（drawHistogramChannel）：
     * 以 bins[2..253] 的最大值做对数归一化（忽略 0/255 极端削波尖峰），
     * `norm = min(1, log2(count+1) / log2(maxVal+1))`。
     * @param start 通道起始下标：0=R, 256=G, 512=B, 768=Luma
     */
    fun histogramNormalized(bins: IntArray, start: Int = 768): FloatArray {
        val out = FloatArray(256)
        var maxVal = 1
        for (i in 2 until 254) {
            val v = bins[start + i]
            if (v > maxVal) maxVal = v
        }
        val logMax = log2(maxVal.toDouble() + 1.0)
        for (i in 0 until 256) {
            val c = bins[start + i].coerceAtLeast(0)
            out[i] = min(1.0, log2(c.toDouble() + 1.0) / logMax).toFloat()
        }
        return out
    }

    /** 波形荧光强度（对齐 `updateWaveformGrid`：`min(1, log2(count+1) * 0.24)`）。 */
    fun waveformIntensity(count: Int): Float {
        if (count <= 0) return 0f
        return min(1f, log2(count.toFloat() + 1f) * 0.24f)
    }

    /** 单个波形密度单元的 ARGB 像素；count==0 时返回 0（全透明）。 */
    fun waveformPixelArgb(count: Int): Int {
        if (count <= 0) return 0
        val intensity = waveformIntensity(count)
        val g = (intensity * 255f).toInt() and 0xFF
        val r = (intensity * 130f).toInt() and 0xFF
        val b = (intensity * 210f).toInt() and 0xFF
        val a = (min(1f, intensity + 0.25f) * 255f).toInt() and 0xFF
        return (a shl 24) or (r shl 16) or (g shl 8) or b
    }

    /**
     * 将 256×128 波形网格转为 ARGB 图像（长度 256*128，行 0 = 图像顶部 = 127 IRE 附近）。
     * 对齐 `CMScopeOverlayView.m:94-115`：grid row 0（0 IRE）放到图像最底行（imgRow = 127 - row）。
     */
    fun waveformToArgb(grid: IntArray): IntArray {
        require(grid.size >= ScopeComputer.WAVEFORM_SIZE) { "waveform grid too small" }
        val out = IntArray(ScopeComputer.WAVEFORM_SIZE)
        for (row in 0 until ScopeComputer.WAVEFORM_ROWS) {
            val imgRow = ScopeComputer.WAVEFORM_ROWS - 1 - row
            val srcBase = row * ScopeComputer.WAVEFORM_COLS
            val dstBase = imgRow * ScopeComputer.WAVEFORM_COLS
            for (col in 0 until ScopeComputer.WAVEFORM_COLS) {
                out[dstBase + col] = waveformPixelArgb(grid[srcBase + col])
            }
        }
        return out
    }
}
