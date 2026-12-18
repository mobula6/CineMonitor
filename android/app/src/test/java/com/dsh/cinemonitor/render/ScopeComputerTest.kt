package com.dsh.cinemonitor.render

import com.dsh.cinemonitor.media.DecodedVideoFrame
import com.dsh.cinemonitor.media.FrameFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class ScopeComputerTest {

    /** 构造 8-bit 平面 YUV 帧（直接缓冲，行主序紧密排列）。 */
    private fun makeFrame(
        w: Int, h: Int,
        yAt: (Int, Int) -> Int,
        cbAt: (Int, Int) -> Int = { _, _ -> 128 },
        crAt: (Int, Int) -> Int = { _, _ -> 128 },
        fullRange: Boolean = false,
    ): FrameReader {
        val yStride = w
        val cw = maxOf(1, w / 2); val ch = maxOf(1, h / 2)
        val y = ByteBuffer.allocateDirect(yStride * h)
        for (yy in 0 until h) for (xx in 0 until w) y.put(yy * yStride + xx, yAt(xx, yy).toByte())
        y.position(0); y.limit(yStride * h)
        val u = ByteBuffer.allocateDirect(cw * ch)
        val v = ByteBuffer.allocateDirect(cw * ch)
        for (yy in 0 until ch) for (xx in 0 until cw) {
            u.put(yy * cw + xx, cbAt(xx, yy).toByte())
            v.put(yy * cw + xx, crAt(xx, yy).toByte())
        }
        u.position(0); u.limit(cw * ch)
        v.position(0); v.limit(cw * ch)
        val frame = DecodedVideoFrame(
            width = w, height = h, format = FrameFormat.YUV420_PLANAR,
            y = y, yRowStride = yStride,
            u = u, uRowStride = cw, uPixelStride = 1,
            v = v, vRowStride = cw, vPixelStride = 1,
        )
        val r = FrameReader(frame)
        assertTrue(r.isValid)
        return r
    }

    @Test
    fun yuvToRgbLimitedBlackWhite() {
        val out = FloatArray(3)
        // limited black: Y=16, Cb=Cr=128
        ColorMath.yuvToRgb(16f / 255f, 0.5f, 0.5f, false, out)
        assertEquals(0f, out[0], 1e-5f); assertEquals(0f, out[1], 1e-5f); assertEquals(0f, out[2], 1e-5f)
        // limited white: Y=235
        ColorMath.yuvToRgb(235f / 255f, 0.5f, 0.5f, false, out)
        assertEquals(1f, out[0], 1e-5f); assertEquals(1f, out[1], 1e-5f); assertEquals(1f, out[2], 1e-5f)
        // full range black/white
        ColorMath.yuvToRgb(0f, 0.5f, 0.5f, true, out)
        assertEquals(0f, out[0], 1e-5f)
        ColorMath.yuvToRgb(1f, 0.5f, 0.5f, true, out)
        assertEquals(1f, out[0], 1e-5f); assertEquals(1f, out[1], 1e-5f); assertEquals(1f, out[2], 1e-5f)
    }

    @Test
    fun yuvToRgbMatchesRec709FormulaAndClamps() {
        val out = FloatArray(3)
        val y = 0.5f; val cb = 0.6f; val cr = 0.4f
        ColorMath.yuvToRgb(y, cb, cr, true, out)
        assertEquals(0.5f + 1.5748f * -0.1f, out[0], 1e-5f)
        assertEquals(0.5f - 0.1873f * 0.1f - 0.4681f * -0.1f, out[1], 1e-5f)
        assertEquals(0.5f + 1.8556f * 0.1f, out[2], 1e-5f)
        // 上溢/下溢 clamp 到 0..1
        ColorMath.yuvToRgb(0.9f, 0.5f, 0.9f, true, out)
        assertEquals(1f, out[0], 0f)
        ColorMath.yuvToRgb(0.0f, 0.5f, 0.0f, true, out) // Cr=-0.5 → R=-0.787 下溢 clamp 0；B=0
        assertEquals(0f, out[0], 0f)
        assertEquals(0f, out[2], 0f)
        ColorMath.yuvToRgb(0.0f, 1.0f, 1.0f, true, out) // Cb=Cr=+0.5 → G=-0.3277 下溢 clamp 0
        assertEquals(0f, out[1], 0f)
        // limited 色度缩放系数 255/224
        ColorMath.yuvToRgb(0.5f, 0.6f, 0.5f, false, out)
        val yy = (0.5f - 16f / 255f) * (255f / 219f)
        val cbScaled = 0.1f * (255f / 224f)
        assertEquals((yy - 0.1873f * cbScaled).coerceIn(0f, 1f), out[1], 1e-5f)
        assertEquals((yy + 1.8556f * cbScaled).coerceIn(0f, 1f), out[2], 1e-5f)
    }

    @Test
    fun histogramDownsampleStepAndLayout() {
        // 12x8 → 采样点 px=0,4,8（3 个），py=0,4（2 行）→ 6 个采样；全白（limited Y=235）
        val r = makeFrame(12, 8, { _, _ -> 235 })
        val bins = ScopeComputer.computeHistogram(r, fullRange = false)
        assertEquals(1024, bins.size)
        assertEquals(6, bins[255])
        assertEquals(6, bins[256 + 255])
        assertEquals(6, bins[512 + 255])
        assertEquals(6, bins[768 + 255])
        // 所有桶总和 = 6 采样 × 4 通道
        assertEquals(24, bins.sum())
    }

    @Test
    fun histogramNonUniformLumaBins() {
        // 16x4：采样点 px=0,4,8,12；py=0 → 4 个采样
        val ys = intArrayOf(16, 90, 160, 235)
        val r = makeFrame(16, 4, { x, _ -> ys[(x / 4).coerceIn(0, 3)] })
        val bins = ScopeComputer.computeHistogram(r, fullRange = false)
        assertEquals(4, bins.sum() / 4)
        // Luma 桶：Y=16→0；Y=90→(74/219)*255=86.16+0.5→86；Y=160→168；Y=235→255
        assertEquals(1, bins[768 + 0])
        assertEquals(1, bins[768 + 86])
        assertEquals(1, bins[768 + 168])
        assertEquals(1, bins[768 + 255])
        // RGB 桶：Cb=Cr=128/255 并非精确 0.5，按 Rec.709 参考公式逐样本核对
        val expected = IntArray(1024)
        val rgb = FloatArray(3)
        for (yv in ys) {
            ColorMath.yuvToRgb(yv / 255f, 128f / 255f, 128f / 255f, false, rgb)
            expected[(rgb[0] * 255f + 0.5f).toInt().coerceIn(0, 255)]++
            expected[256 + (rgb[1] * 255f + 0.5f).toInt().coerceIn(0, 255)]++
            expected[512 + (rgb[2] * 255f + 0.5f).toInt().coerceIn(0, 255)]++
            expected[768 + (ColorMath.luma709(rgb[0], rgb[1], rgb[2]) * 255f + 0.5f).toInt().coerceIn(0, 255)]++
        }
        for (i in 0 until 1024) assertEquals("bin $i", expected[i], bins[i])
        assertEquals(16, bins.sum())
    }

    @Test
    fun histogramFullRangeAndChromaMatrix() {
        // full range：Y=255, Cb=255, Cr=255 → R=1+1.5748*0.5→clamp 1, G=1-0.09365-0.23405=0.6723, B=1+0.9278→clamp 1
        val r = makeFrame(4, 4, { _, _ -> 255 }, { _, _ -> 255 }, { _, _ -> 255 }, fullRange = true)
        val bins = ScopeComputer.computeHistogram(r, fullRange = true)
        val rgb = FloatArray(3)
        ColorMath.yuvToRgb(1f, 1f, 1f, true, rgb)
        val rB = (rgb[0] * 255f + 0.5f).toInt()
        val gB = (rgb[1] * 255f + 0.5f).toInt()
        val bB = (rgb[2] * 255f + 0.5f).toInt()
        val lB = (ColorMath.luma709(rgb[0], rgb[1], rgb[2]) * 255f + 0.5f).toInt()
        // 只有一个采样点 (px=0,py=0)
        assertEquals(1, bins[rB])
        assertEquals(1, bins[256 + gB])
        assertEquals(1, bins[512 + bB])
        assertEquals(1, bins[768 + lB])
        assertEquals(4, bins.sum())
        assertEquals(255, rB)
        assertEquals(255, bB)
        assertEquals(171, gB) // 0.6723*255+0.5 = 171.94 → 171
    }

    @Test
    fun histogramSubsampledChromaCoordinates() {
        // 色度读取位于 (px>>1, py>>1)：px=4,py=4 → 色度 (2,2)
        val r = makeFrame(8, 8, { _, _ -> 235 }, { x, y -> if (x == 0 && y == 0) 255 else 128 }, { _, _ -> 128 })
        val bins = ScopeComputer.computeHistogram(r, fullRange = false)
        // 4 个采样点：(0,0) 用 Cb=255；(4,0),(0,4),(4,4) 用 Cb=128
        // (0,0)：Y=1, Cb=0.5 offset→ 1*255/224=... 计算 G/B 与其余三点不同 → 总数仍为 4*4
        assertEquals(16, bins.sum())
    }

    @Test
    fun waveformLimitedAndColumnMapping() {
        // 16x8：px=0,4,8,12 对应 col=0,64,128,192；py=0,4 两行 → 每列 2 次计数
        val map = mapOf(0 to 16, 4 to 235, 8 to 126, 12 to 100)
        val r = makeFrame(16, 8, { x, _ -> map[x] ?: 50 })
        val grid = ScopeComputer.computeWaveform(r, fullRange = false)
        assertEquals(ScopeComputer.WAVEFORM_SIZE, grid.size)
        assertEquals(8, grid.sum())
        // Y=16 → luma 0 → row 0；Y=235 → 1 → row 127；Y=126 → 0.50228 → 64；Y=100 → 0.38356 → 49
        assertEquals(2, grid[0 * 256 + 0])
        assertEquals(2, grid[127 * 256 + 64])
        assertEquals(2, grid[64 * 256 + 128])
        assertEquals(2, grid[49 * 256 + 192])
        assertEquals(0, grid[1 * 256 + 0])
        // 未采样像素不影响结果
        assertEquals(0, grid[0 * 256 + 1])
    }

    @Test
    fun waveformFullRange() {
        val r = makeFrame(8, 4, { x, _ -> if (x == 0) 128 else 255 })
        val grid = ScopeComputer.computeWaveform(r, fullRange = true)
        // px=0 → col 0；px=4 → col min(4*256/8=128,255)=128；py=0 一行 → 2 个采样
        assertEquals(2, grid.sum())
        // 128/255=0.50196 → row = (0.50196*127+0.5)=64.25 → 64
        assertEquals(1, grid[64 * 256 + 0])
        // 255 → row 127
        assertEquals(1, grid[127 * 256 + 128])
    }

    @Test
    fun waveformLargeFrameSampleCount() {
        // 1920x1080 → 480×270 = 129,600 采样点
        val w = 1920; val h = 1080
        val r = makeFrame(w, h, { _, _ -> 160 })
        val grid = ScopeComputer.computeWaveform(r, fullRange = false)
        assertEquals(129_600, grid.sum())
        val bins = ScopeComputer.computeHistogram(r, fullRange = false)
        assertEquals(129_600, bins.copyOfRange(768, 1024).sum())
    }

    @Test
    fun planePathMatchesReaderPathForAllLayouts() {
        val w = 16; val h = 8; val cw = 8; val ch = 4
        // 1) 平面（带行填充）
        val yStride = 20; val cStride = 10
        val yb = ByteBuffer.allocateDirect(yStride * h)
        for (row in 0 until h) for (x in 0 until w) yb.put(row * yStride + x, ((row * 17 + x * 9) % 200 + 20).toByte())
        yb.position(0); yb.limit(yStride * h)
        val ub = ByteBuffer.allocateDirect(cStride * ch)
        val vb = ByteBuffer.allocateDirect(cStride * ch)
        for (row in 0 until ch) for (x in 0 until cw) {
            ub.put(row * cStride + x, (80 + x * 5 + row * 7).toByte())
            vb.put(row * cStride + x, (160 - x * 4 - row * 3).toByte())
        }
        ub.position(0); ub.limit(cStride * ch); vb.position(0); vb.limit(cStride * ch)
        val planar = FrameReader(
            DecodedVideoFrame(
                width = w, height = h, format = FrameFormat.YUV420_PLANAR,
                y = yb, yRowStride = yStride, u = ub, uRowStride = cStride, uPixelStride = 1,
                v = vb, vRowStride = cStride, vPixelStride = 1,
            )
        )
        assertPlaneMatchesReader(planar)

        // 2) NV12 / NV21（交错，带行填充）
        val uvStride = 20
        val uvb = ByteBuffer.allocateDirect(uvStride * ch)
        for (row in 0 until ch) for (x in 0 until cw) {
            uvb.put(row * uvStride + x * 2, (60 + x * 3 + row * 9).toByte())
            uvb.put(row * uvStride + x * 2 + 1, (190 - x * 6 + row * 4).toByte())
        }
        uvb.position(0); uvb.limit(uvStride * ch)
        for (fmt in listOf(FrameFormat.NV12, FrameFormat.NV21)) {
            val semi = FrameReader(
                DecodedVideoFrame(
                    width = w, height = h, format = fmt,
                    y = yb, yRowStride = yStride,
                    u = uvb, uRowStride = uvStride, uPixelStride = 2,
                    v = uvb, vRowStride = uvStride, vPixelStride = 2,
                )
            )
            assertPlaneMatchesReader(semi)
        }
    }

    private fun assertPlaneMatchesReader(r: FrameReader) {
        val scratch = ScopeComputer.Scratch()
        scratch.ensure(r.width, r.height)
        r.copyYTo(scratch.y)
        r.copyChromaTo(scratch.cb, scratch.cr, scratch.row)

        val readerHist = ScopeComputer.computeHistogram(r, fullRange = false)
        val planeHist = ScopeComputer.computeHistogramPlanes(r.width, r.height, scratch.y, scratch.cb, scratch.cr, fullRange = false)
        assertTrue(readerHist.contentEquals(planeHist))
        val readerHistFull = ScopeComputer.computeHistogram(r, fullRange = true)
        val planeHistFull = ScopeComputer.computeHistogramPlanes(r.width, r.height, scratch.y, scratch.cb, scratch.cr, fullRange = true)
        assertTrue(readerHistFull.contentEquals(planeHistFull))

        val readerWave = ScopeComputer.computeWaveform(r, fullRange = false)
        val planeWave = ScopeComputer.computeWaveformPlane(r.width, r.height, scratch.y, fullRange = false)
        assertTrue(readerWave.contentEquals(planeWave))
        val readerWaveFull = ScopeComputer.computeWaveform(r, fullRange = true)
        val planeWaveFull = ScopeComputer.computeWaveformPlane(r.width, r.height, scratch.y, fullRange = true)
        assertTrue(readerWaveFull.contentEquals(planeWaveFull))
    }

    @Test
    fun scopeRenderMathHistogramNormalization() {
        val bins = IntArray(1024)
        bins[0] = 1_000_000 // 忽略极端尖峰
        bins[255] = 1_000_000
        bins[2] = 3
        bins[3] = 1
        val norm = ScopeRenderMath.histogramNormalized(bins, 0)
        assertEquals(256, norm.size)
        assertEquals(1f, norm[2], 1e-6f) // log2(4)/log2(4) = 1
        assertEquals(0f, norm[1], 1e-6f) // log2(1)/2 = 0
        assertEquals(0.5f, norm[3], 1e-6f) // log2(2)/log2(4) = 0.5
        assertEquals(1f, norm[0], 1e-6f) // 尖峰被截到 1
        // 全零：maxVal 保底 1，全部为 0
        val zero = ScopeRenderMath.histogramNormalized(IntArray(1024), 768)
        for (v in zero) assertEquals(0f, v, 0f)
    }

    @Test
    fun scopeRenderMathWaveformPixels() {
        assertEquals(0f, ScopeRenderMath.waveformIntensity(0), 0f)
        assertEquals(0.24f, ScopeRenderMath.waveformIntensity(1), 1e-6f)
        assertEquals(0.96f, ScopeRenderMath.waveformIntensity(15), 1e-5f)
        assertEquals(1f, ScopeRenderMath.waveformIntensity(100_000), 0f)
        assertEquals(0, ScopeRenderMath.waveformPixelArgb(0))

        val px = ScopeRenderMath.waveformPixelArgb(15)
        val intensity = 0.96f
        val g = (intensity * 255f).toInt()
        val r = (intensity * 130f).toInt()
        val b = (intensity * 210f).toInt()
        val a = (minOf(1f, intensity + 0.25f) * 255f).toInt()
        assertEquals((a shl 24) or (r shl 16) or (g shl 8) or b, px)
        assertEquals(0xFF, (px ushr 24) and 0xFF)
        assertEquals(244, (px ushr 8) and 0xFF)
        assertEquals(124, (px ushr 16) and 0xFF)
        assertEquals(201, px and 0xFF)
    }

    @Test
    fun scopeRenderMathWaveformRowFlip() {
        val grid = IntArray(ScopeComputer.WAVEFORM_SIZE)
        grid[127 * 256 + 5] = 15 // 100 IRE 行（顶部）
        grid[0 * 256 + 7] = 1 // 0 IRE 行（底部）
        val argb = ScopeRenderMath.waveformToArgb(grid)
        assertEquals(ScopeComputer.WAVEFORM_SIZE, argb.size)
        // grid row 127 → 图像 row 0
        assertEquals(ScopeRenderMath.waveformPixelArgb(15), argb[0 * 256 + 5])
        // grid row 0 → 图像 row 127
        assertEquals(ScopeRenderMath.waveformPixelArgb(1), argb[127 * 256 + 7])
        assertEquals(0, argb[127 * 256 + 5])
    }
}
