package com.dsh.cinemonitor.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RenderMathTest {

    private fun apply(m: FloatArray, x: Float, y: Float): Pair<Float, Float> {
        // 列主序：out.x = m0*x + m4*y + m12; out.y = m1*x + m5*y + m13
        val ox = m[0] * x + m[4] * y + m[12]
        val oy = m[1] * x + m[5] * y + m[13]
        return ox to oy
    }

    @Test
    fun peakingColorsMatchIos() {
        assertArrayEqualsTol(floatArrayOf(1.0f, 0.145f, 0.129f), RenderMath.peakingColorRgb(PeakingColor.RED))
        assertArrayEqualsTol(floatArrayOf(0.133f, 0.855f, 0.369f), RenderMath.peakingColorRgb(PeakingColor.GREEN))
        assertArrayEqualsTol(floatArrayOf(0.161f, 0.780f, 1.0f), RenderMath.peakingColorRgb(PeakingColor.BLUE))
        assertArrayEqualsTol(floatArrayOf(0.98f, 0.98f, 0.98f), RenderMath.peakingColorRgb(PeakingColor.WHITE))
    }

    @Test
    fun peakingSensitivityThresholdsMatchIos() {
        assertEquals(0.55f, PeakingSensitivity.LOW.threshold, 0f)
        assertEquals(0.34f, PeakingSensitivity.MEDIUM.threshold, 0f)
        assertEquals(0.20f, PeakingSensitivity.HIGH.threshold, 0f)
        assertEquals(0f, FrameGuideAspect.NONE.ratio, 0f)
        assertEquals(2.39f, FrameGuideAspect.RATIO_239.ratio, 0f)
        assertEquals(2.00f, FrameGuideAspect.RATIO_200.ratio, 0f)
        assertEquals(1.85f, FrameGuideAspect.RATIO_185.ratio, 0f)
        assertEquals(9f / 16f, FrameGuideAspect.RATIO_916.ratio, 1e-7f)
    }

    @Test
    fun buildFlagsMirrorsIos() {
        val d = RenderConfig.DEFAULT
        assertEquals(0, RenderMath.buildFlags(d, false, false))
        assertEquals(ShaderFlags.HAS_VIDEO, RenderMath.buildFlags(d, true, false))

        val all = d.copy(
            peakingEnabled = true, peakingMonoBackground = true,
            zebraEnabled = true, zebraMidEnabled = true,
            falseColorEnabled = true, lutEnabled = true,
            isSignalLost = true, isFullRangeYuv = true,
        )
        val f = RenderMath.buildFlags(all, true, true)
        val expected = ShaderFlags.HAS_VIDEO or ShaderFlags.FULL_RANGE or ShaderFlags.LUT or
            ShaderFlags.FALSE_COLOR or ShaderFlags.ZEBRA_HIGH or ShaderFlags.ZEBRA_MID or
            ShaderFlags.PEAKING or ShaderFlags.PEAKING_MONO or ShaderFlags.SIGNAL_LOST
        assertEquals(expected, f)
        // LUT 未加载时不置位
        assertEquals(expected xor ShaderFlags.LUT, RenderMath.buildFlags(all, true, false))
        // 斑马中阈值只在总斑马开启时生效
        val midOnly = d.copy(zebraEnabled = false, zebraMidEnabled = true)
        assertEquals(0, RenderMath.buildFlags(midOnly, false, false))
        // 单色底只在峰值开启时生效
        val monoOnly = d.copy(peakingEnabled = false, peakingMonoBackground = true)
        assertEquals(0, RenderMath.buildFlags(monoOnly, false, false))
    }

    @Test
    fun falseColorBandsMatchShader() {
        val out = FloatArray(3)
        RenderMath.falseColorForLuma(0.0f, out)
        assertArrayEqualsTol(floatArrayOf(0.32f, 0f, 0.55f), out)
        RenderMath.falseColorForLuma(0.03f, out)
        assertArrayEqualsTol(floatArrayOf(0f, 0.18f, 0.85f), out)
        RenderMath.falseColorForLuma(0.10f, out)
        assertArrayEqualsTol(floatArrayOf(0f, 0.55f, 0.85f), out)
        RenderMath.falseColorForLuma(0.20f, out)
        assertArrayEqualsTol(floatArrayOf(0.20f * 0.85f, 0.20f * 0.85f, 0.20f * 0.85f), out)
        RenderMath.falseColorForLuma(0.40f, out)
        assertArrayEqualsTol(floatArrayOf(0.15f, 0.78f, 0.25f), out)
        RenderMath.falseColorForLuma(0.50f, out)
        assertArrayEqualsTol(floatArrayOf(0.50f * 0.90f, 0.50f * 0.90f, 0.50f * 0.90f), out)
        RenderMath.falseColorForLuma(0.55f, out)
        assertArrayEqualsTol(floatArrayOf(0.95f, 0.55f, 0.68f), out)
        RenderMath.falseColorForLuma(0.70f, out)
        assertArrayEqualsTol(floatArrayOf(0.70f * 0.95f, 0.70f * 0.95f, 0.70f * 0.95f), out)
        RenderMath.falseColorForLuma(0.85f, out)
        assertArrayEqualsTol(floatArrayOf(0.95f, 0.85f, 0.15f), out)
        RenderMath.falseColorForLuma(0.95f, out)
        assertArrayEqualsTol(floatArrayOf(0.98f, 0.50f, 0.08f), out)
        RenderMath.falseColorForLuma(0.99f, out)
        assertArrayEqualsTol(floatArrayOf(0.95f, 0.10f, 0.10f), out)
        // 边界值：恰为 0.025 进入第二段，恰为 0.98 进入最后一段
        RenderMath.falseColorForLuma(0.025f, out)
        assertEquals(0.18f, out[1], 1e-6f)
        RenderMath.falseColorForLuma(0.980f, out)
        assertEquals(0.95f, out[0], 1e-6f)
        assertEquals(0.10f, out[1], 1e-6f)
    }

    @Test
    fun falseColorLegendHas10Bands() {
        assertEquals(10, RenderMath.FALSE_COLOR_LEGEND.size)
        assertEquals(Triple(0.95f, 0.10f, 0.10f), RenderMath.FALSE_COLOR_LEGEND.first())
        assertEquals(Triple(0.32f, 0.00f, 0.55f), RenderMath.FALSE_COLOR_LEGEND.last())
    }

    @Test
    fun uvTransformIdentityForMatchingAspect() {
        val m = RenderMath.buildUvTransform(1920f, 1080f, 1920f, 1080f, RenderConfig.DEFAULT)
        assertEquals(16, m.size)
        val (ox, oy) = apply(m, 0.25f, -0.25f)
        assertEquals(0.25f, ox, 1e-5f)
        assertEquals(-0.25f, oy, 1e-5f)
        val (cx, cy) = apply(m, 0f, 0f)
        assertEquals(0f, cx, 1e-5f); assertEquals(0f, cy, 1e-5f)
    }

    @Test
    fun uvTransformAspectFitLetterboxAndPillarbox() {
        // 2.39:1 视频进 16:9 视口（更宽的视频）→ 上下黑边：videoUV.y 边缘超出 [0,1]
        val cfg = RenderConfig.DEFAULT
        val wide = RenderMath.buildUvTransform(2390f, 1000f, 1600f, 900f, cfg)
        val (_, topY) = apply(wide, 0f, -0.5f) // 屏幕顶部（centered 坐标）
        val (_, bottomY) = apply(wide, 0f, 0.5f)
        assertEquals(-topY, bottomY, 1e-5f)
        val videoAspect = 2.39f
        val viewAspect = 1600f / 900f
        // videoUV.y = out + 0.5；屏幕最顶 videoUV.y < 0 → 上下黑边
        assertEquals(0.5f - 0.5f * (videoAspect / viewAspect), topY + 0.5f, 1e-4f)
        assertTrue(topY + 0.5f < 0f)
        val (leftX, _) = apply(wide, -0.5f, 0f)
        assertEquals(-0.5f, leftX, 1e-5f) // x 方向铺满

        // 4:3 视频进 16:9 视口（更窄的视频）→ 左右黑边
        val narrow = RenderMath.buildUvTransform(1600f, 1200f, 1600f, 900f, cfg)
        val (lx, _) = apply(narrow, -0.5f, 0f)
        val (rx, _) = apply(narrow, 0.5f, 0f)
        val viewAspect2 = 1600f / 900f
        val videoAspect2 = 4f / 3f
        assertEquals(-0.5f * (viewAspect2 / videoAspect2), lx, 1e-4f)
        assertEquals(0.5f * (viewAspect2 / videoAspect2), rx, 1e-4f)
    }

    @Test
    fun uvTransformZoomPanMirrorFlip() {
        val base = RenderConfig.DEFAULT
        val zoomed = RenderMath.buildUvTransform(1920f, 1080f, 1920f, 1080f, base.copy(zoomScale = 2f, panOffsetX = 0.2f, panOffsetY = -0.1f))
        val (x, y) = apply(zoomed, 0.25f, 0.25f)
        assertEquals(0.25f * 0.5f + 0.2f, x, 1e-5f)
        assertEquals(0.25f * 0.5f - 0.1f, y, 1e-5f)
        // zoom 越界钳制
        val lowZoom = RenderMath.buildUvTransform(100f, 100f, 100f, 100f, base.copy(zoomScale = 0.2f))
        assertEquals(base.zoomScale, 1f)
        val (zx, _) = apply(lowZoom, 0.5f, 0f)
        assertEquals(0.5f, zx, 1e-5f)
        val highZoom = RenderMath.buildUvTransform(100f, 100f, 100f, 100f, base.copy(zoomScale = 99f))
        val (hx, _) = apply(highZoom, 0.5f, 0f)
        assertEquals(0.5f * 0.25f, hx, 1e-5f)

        val mirror = RenderMath.buildUvTransform(1920f, 1080f, 1920f, 1080f, base.copy(mirrorHorizontal = true))
        val (mx, my) = apply(mirror, 0.25f, 0.25f)
        assertEquals(-0.25f, mx, 1e-5f)
        assertEquals(0.25f, my, 1e-5f)

        val flip = RenderMath.buildUvTransform(1920f, 1080f, 1920f, 1080f, base.copy(flipVertical = true))
        val (fx, fy) = apply(flip, 0.25f, 0.25f)
        assertEquals(0.25f, fx, 1e-5f)
        assertEquals(-0.25f, fy, 1e-5f)
    }

    @Test
    fun uvTransformRotation180And90() {
        val base = RenderConfig.DEFAULT
        val r180 = RenderMath.buildUvTransform(1920f, 1080f, 1920f, 1080f, base.copy(rotation = VideoRotation.ROTATION_180))
        val (x, y) = apply(r180, 0.25f, -0.25f)
        assertEquals(-0.25f, x, 1e-5f)
        assertEquals(0.25f, y, 1e-5f)

        // 90° 旋转：宽高交换参与 aspect fit；centered (dx,dy) → videoUV offset = (-dy*sy, dx*sx)
        val r90 = RenderMath.buildUvTransform(1920f, 1080f, 1080f, 1920f, base.copy(rotation = VideoRotation.ROTATION_90))
        // effVideo = 1080x1920, aspect 0.5625；view 1080x1920 aspect 0.5625 → sx=sy=1
        val (x9, y9) = apply(r90, 0.1f, 0.2f)
        // 90°: col0=(c*sx, s*sx)=(0,1), col1=(-s*sy, c*sy)=(-1,0) → out = (0*0.1 + -1*0.2, 1*0.1 + 0*0.2) = (-0.2, 0.1)
        assertEquals(-0.2f, x9, 1e-5f)
        assertEquals(0.1f, y9, 1e-5f)
    }

    @Test
    fun guideTrianglesEmptyAndCounts() {
        val d = RenderConfig.DEFAULT
        assertEquals(0, RenderMath.buildGuideTriangles(1000f, 600f, d, 2f).size)
        // 三分线：2 竖 + 6 横（横线在竖线处断开）= 8 矩形 = 8 × 6 顶点 × 2 坐标 = 96 floats
        val thirds = RenderMath.buildGuideTriangles(1000f, 600f, d.copy(ruleOfThirdsEnabled = true), 2f)
        assertEquals(96, thirds.size)
        // 中心十字：横线断开为 2 段 + 竖线 = 3 矩形 = 36 floats
        val cross = RenderMath.buildGuideTriangles(1000f, 600f, d.copy(centerCrossEnabled = true), 2f)
        assertEquals(36, cross.size)
        // 安全框：4 条边（tl/tr/bl/br + 左右内边高亮）= 4 个矩形 = 48 floats
        val safe = RenderMath.buildGuideTriangles(1000f, 600f, d.copy(safeAreaEnabled = true), 2f)
        assertEquals(48, safe.size)
        // 画幅框 2.39：48 floats
        val frame = RenderMath.buildGuideTriangles(1000f, 600f, d.copy(frameGuideAspect = FrameGuideAspect.RATIO_239), 2f)
        assertEquals(48, frame.size)
    }

    @Test
    fun guideGeometryCenterCrossAndSafeArea() {
        val d = RenderConfig.DEFAULT
        val cross = RenderMath.buildGuideTriangles(1000f, 600f, d.copy(centerCrossEnabled = true), 2f)
        var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE
        var minY = Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
        var i = 0
        while (i < cross.size) {
            minX = minOf(minX, cross[i]); maxX = maxOf(maxX, cross[i])
            minY = minOf(minY, cross[i + 1]); maxY = maxOf(maxY, cross[i + 1])
            i += 2
        }
        // 中心 (500,300) ± 14pt*2 = ±28（线宽 2px 沿垂直于臂长方向 ±1）
        assertEquals(472f, minX, 1e-3f)
        assertEquals(528f, maxX, 1e-3f)
        assertEquals(272f, minY, 1e-3f)
        assertEquals(328f, maxY, 1e-3f)

        val safe = RenderMath.buildGuideTriangles(1000f, 600f, d.copy(safeAreaEnabled = true), 2f)
        var sMinX = Float.MAX_VALUE; var sMaxX = -Float.MAX_VALUE
        var sMinY = Float.MAX_VALUE; var sMaxY = -Float.MAX_VALUE
        i = 0
        while (i < safe.size) {
            sMinX = minOf(sMinX, safe[i]); sMaxX = maxOf(sMaxX, safe[i])
            sMinY = minOf(sMinY, safe[i + 1]); sMaxY = maxOf(sMaxY, safe[i + 1])
            i += 2
        }
        // inset 5%：x 50..950，y 30..570，描边居中 ±1px
        assertEquals(49f, sMinX, 1e-3f)
        assertEquals(951f, sMaxX, 1e-3f)
        assertEquals(29f, sMinY, 1e-3f)
        assertEquals(571f, sMaxY, 1e-3f)
    }

    @Test
    fun guideGeometryFrameGuideRect() {
        val rect = RenderMath.frameGuideRect(1000f, 600f, FrameGuideAspect.RATIO_239)
        assertNotNull(rect)
        // target 2.39 > view 1.6667 → 上下裁剪：h = 1000/2.39
        val h = 1000f / 2.39f
        assertEquals(0f, rect!!.left, 1e-4f)
        assertEquals(1000f, rect.right, 1e-4f)
        assertEquals((600f - h) * 0.5f, rect.top, 1e-4f)
        assertEquals((600f + h) * 0.5f, rect.bottom, 1e-4f)

        // 9:16 竖屏进横屏视口 → 左右裁剪
        val vert = RenderMath.frameGuideRect(1000f, 600f, FrameGuideAspect.RATIO_916)
        assertNotNull(vert)
        val w = 600f * (9f / 16f)
        assertEquals((1000f - w) * 0.5f, vert!!.left, 1e-3f)
        assertEquals((1000f + w) * 0.5f, vert.right, 1e-3f)
        assertEquals(0f, vert.top, 1e-4f)
        assertEquals(600f, vert.bottom, 1e-4f)

        assertNull(RenderMath.frameGuideRect(1000f, 600f, FrameGuideAspect.NONE))
    }

    @Test
    fun clampedPanOffsetAndZoomThresholds() {
        val (x2, y2) = RenderMath.clampedPanOffset(0.9f, -0.9f, 2f)
        assertEquals(0.25f, x2, 1e-6f)
        assertEquals(-0.25f, y2, 1e-6f)
        val (x4, _) = RenderMath.clampedPanOffset(10f, 0f, 4f)
        assertEquals(0.375f, x4, 1e-6f)
        val (x1, _) = RenderMath.clampedPanOffset(0.3f, 0f, 1f)
        assertEquals(0f, x1, 1e-6f)
        assertFalse(RenderMath.isZoomed(1.0f))
        assertFalse(RenderMath.isZoomed(1.05f))
        assertTrue(RenderMath.isZoomed(1.0501f))
    }

    @Test
    fun doubleTapZoomMirrorsIos() {
        val z = RenderMath.doubleTapZoom(1.0f, 0.5f, 0.5f)
        assertEquals(2.0f, z.zoom, 0f); assertEquals(0f, z.panX, 0f); assertEquals(0f, z.panY, 0f)
        val off = RenderMath.doubleTapZoom(1.0f, 1.0f, 0.0f) // nx=0.5, ny=-0.5 → pan=(0.25,-0.25)
        assertEquals(2.0f, off.zoom, 0f)
        assertEquals(0.25f, off.panX, 1e-6f)
        assertEquals(-0.25f, off.panY, 1e-6f)
        val reset = RenderMath.doubleTapZoom(2.0f, 0.2f, 0.8f)
        assertEquals(1.0f, reset.zoom, 0f); assertEquals(0f, reset.panX, 0f); assertEquals(0f, reset.panY, 0f)
    }

    @Test
    fun pinchAndPanMirrorIos() {
        val mid = RenderMath.pinchUpdate(1.0f, 2.5f, 0.25f, -0.25f)
        assertEquals(2.5f, mid.zoom, 1e-5f)
        assertTrue(mid.panX <= 0.5f - 0.5f / 2.5f + 1e-6f)
        assertEquals(4.0f, RenderMath.pinchUpdate(2.0f, 3f, 0f, 0f).zoom, 0f)
        assertEquals(1.0f, RenderMath.pinchUpdate(2.0f, 0.1f, 0f, 0f).zoom, 0f)

        assertEquals(1.0f, RenderMath.pinchEnd(1.05f, 0.2f, 0.2f).zoom, 0f)
        assertEquals(0f, RenderMath.pinchEnd(1.05f, 0.2f, 0.2f).panX, 0f)
        val keep = RenderMath.pinchEnd(1.08f, 0.1f, 0.1f)
        assertEquals(1.08f, keep.zoom, 1e-6f)
        assertEquals(0.1f, keep.panX, 1e-6f)

        // zoom<=1.05 拖拽无效
        val noPan = RenderMath.panBy(0.1f, 0.1f, 50f, 50f, 1000f, 600f, 1.0f)
        assertEquals(0.1f, noPan.panX, 0f)
        // zoom=2：dx=-((100/1000)/2)=-0.05
        val p = RenderMath.panBy(0f, 0f, 100f, -60f, 1000f, 600f, 2f)
        assertEquals(-0.05f, p.panX, 1e-6f)
        assertEquals(0.05f, p.panY, 1e-6f)
        // 钳制：0.24 + 0.05 → 0.25（zoom=2 最大偏移 0.25）
        val clamped = RenderMath.panBy(0.24f, 0f, -100f, 0f, 1000f, 600f, 2f)
        assertEquals(0.25f, clamped.panX, 1e-6f)
    }

    @Test
    fun zoomPipBoxAndBadge() {
        val b = RenderMath.zoomPipBox(96f, 54f, 2f, 0f, 0f)
        assertEquals(24f, b.left, 1e-4f); assertEquals(13.5f, b.top, 1e-4f)
        assertEquals(48f, b.width, 1e-4f); assertEquals(27f, b.height, 1e-4f)
        val corner = RenderMath.zoomPipBox(96f, 54f, 2f, 0.25f, 0.25f)
        assertEquals(48f, corner.left, 1e-4f); assertEquals(27f, corner.top, 1e-4f)
        assertEquals(48f, corner.width, 1e-4f)
        // 极端 pan 钳制在容器内
        val clamped = RenderMath.zoomPipBox(96f, 54f, 2f, 5f, -5f)
        assertEquals(96f, clamped.right, 1e-4f)
        assertEquals(0f, clamped.top, 1e-4f)

        assertEquals("监看放大 2.0x", RenderMath.formatZoomBadge("监看放大 %.1fx", 2.0f))
        assertEquals("监看放大 2.5x", RenderMath.formatZoomBadge("监看放大 %.1fx", 2.46f))
        val (nx, ny) = RenderMath.normalizedTouch(150f, -20f, 1000f, 600f)
        assertEquals(0.15f, nx, 1e-6f)
        assertEquals(0f, ny, 1e-6f)
        val (cx, cy) = RenderMath.normalizedTouch(2000f, 800f, 1000f, 600f)
        assertEquals(1f, cx, 0f)
        assertEquals(1f, cy, 0f)
    }

    private fun assertArrayEqualsTol(expected: FloatArray, actual: FloatArray) {
        assertEquals(expected.size, actual.size)
        for (i in expected.indices) {
            assertTrue("idx $i expected=${expected[i]} actual=${actual[i]}", kotlin.math.abs(expected[i] - actual[i]) < 1e-4f)
        }
    }
}
