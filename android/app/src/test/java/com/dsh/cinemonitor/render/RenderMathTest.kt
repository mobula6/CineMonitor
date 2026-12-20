package com.dsh.cinemonitor.render

import android.graphics.RectF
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
        // 契约 §1.4：视频尺寸未知（videoAspect=0）→ 可见区域 = 视口 1000×600；
        // 默认安全框 16:9 / 90%：base 内接 16:9 = 1000×562.5，×0.9 = 900×506.25 居中
        // x 50..950，y 46.875..553.125；描边居中 ±1px（density=2 → 线宽 2px）
        assertEquals(49f, sMinX, 1e-3f)
        assertEquals(951f, sMaxX, 1e-3f)
        assertEquals(45.875f, sMinY, 1e-3f)
        assertEquals(554.125f, sMaxY, 1e-3f)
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

    // ------------------------------------------------------------------
    // P1-9 纯净模式 contain 全屏视口 / P1-11 安全框几何（契约 §1.4 / §1.5 / §8）
    // ------------------------------------------------------------------

    private fun assertGuideRect(r: GuideRect, l: Float, t: Float, rgt: Float, b: Float, tol: Float = 0.05f) {
        assertEquals("left", l, r.left, tol)
        assertEquals("top", t, r.top, tol)
        assertEquals("right", rgt, r.right, tol)
        assertEquals("bottom", b, r.bottom, tol)
    }

    @Test
    fun cleanFeedContainFullscreenMatePadAndIpad() {
        // 纯净模式全屏视口矩形
        assertGuideRect(RenderMath.cleanFeedViewportRect(2000f, 1200f), 0f, 0f, 2000f, 1200f, 0f)
        assertGuideRect(RenderMath.cleanFeedViewportRect(1112f, 834f), 0f, 0f, 1112f, 834f, 0f)

        // MatePad 2000×1200px：16:9 可见 2000×1125 居中（上下各 37.5px 黑边，左右 0）
        val m16 = RenderMath.aspectFitGuideRect(2000f, 1200f, 16f / 9f)
        assertGuideRect(m16, 0f, 37.5f, 2000f, 1162.5f, 0.05f)
        assertEquals(2000f, m16.width, 0.05f)
        assertEquals(1125f, m16.height, 0.05f)

        // 2000×1200 下 2.39:1 可见 2000×836.8px
        val m239 = RenderMath.aspectFitGuideRect(2000f, 1200f, 2.39f)
        val h239 = 2000f / 2.39f
        assertGuideRect(m239, 0f, (1200f - h239) * 0.5f, 2000f, (1200f + h239) * 0.5f, 0.1f)
        assertEquals(836.8f, m239.height, 0.1f)

        // 2000×1200 下 9:16 竖屏 → 左右黑边：可见 675×1200
        val m916 = RenderMath.aspectFitGuideRect(2000f, 1200f, 9f / 16f)
        assertGuideRect(m916, 662.5f, 0f, 1337.5f, 1200f, 0.05f)

        // 2000×1200 下 4:3 → 可见 1600×1200
        val m43 = RenderMath.aspectFitGuideRect(2000f, 1200f, 4f / 3f)
        assertGuideRect(m43, 200f, 0f, 1800f, 1200f, 0.05f)

        // iPad 1112×834pt：16:9 可见 1112×625.5pt（上下各 104.25pt），左右 0
        val i16 = RenderMath.aspectFitGuideRect(1112f, 834f, 16f / 9f)
        assertGuideRect(i16, 0f, 104.25f, 1112f, 729.75f, 0.05f)
        assertEquals(625.5f, i16.height, 0.05f)

        // 1112×834pt 下 2.39:1 可见 1112×465.3pt
        val i239 = RenderMath.aspectFitGuideRect(1112f, 834f, 2.39f)
        val ih239 = 1112f / 2.39f
        assertGuideRect(i239, 0f, (834f - ih239) * 0.5f, 1112f, (834f + ih239) * 0.5f, 0.1f)
        assertEquals(465.3f, i239.height, 0.1f)

        // 1112×834pt 下 9:16 可见 469.125×834；4:3 恰好铺满 1112×834
        val i916 = RenderMath.aspectFitGuideRect(1112f, 834f, 9f / 16f)
        assertGuideRect(i916, 321.4375f, 0f, 790.5625f, 834f, 0.05f)
        val i43 = RenderMath.aspectFitGuideRect(1112f, 834f, 4f / 3f)
        assertGuideRect(i43, 0f, 0f, 1112f, 834f, 0.02f)

        // 视频尺寸未知（videoAspect <= 0 / NaN）→ 可见区域 = 整个视口
        assertGuideRect(RenderMath.aspectFitGuideRect(2000f, 1200f, 0f), 0f, 0f, 2000f, 1200f, 0f)
        assertGuideRect(RenderMath.aspectFitGuideRect(2000f, 1200f, Float.NaN), 0f, 0f, 2000f, 1200f, 0f)

        // 旋转 90° 交换有效宽高（9:16 视频旋转后变成 16:9 可见）
        assertEquals(9f / 16f, RenderMath.effectiveVideoAspect(1920f, 1080f, VideoRotation.ROTATION_90), 1e-5f)
        assertEquals(16f / 9f, RenderMath.effectiveVideoAspect(1920f, 1080f, VideoRotation.ROTATION_0), 1e-5f)
        val rotated = RenderMath.visibleVideoRect(2000f, 1200f, 1920f, 1080f, VideoRotation.ROTATION_90)
        assertGuideRect(rotated, 662.5f, 0f, 1337.5f, 1200f, 0.05f)
    }

    @Test
    fun cleanFeedConfigDisablesAuxAndKeepsLutAndTransform() {
        val full = RenderConfig(
            peakingEnabled = true,
            peakingMix = 0.75f,
            zebraEnabled = true,
            zebraMidEnabled = true,
            falseColorEnabled = true,
            frameGuideAspect = FrameGuideAspect.RATIO_239,
            frameMatteOpacity = 1f,
            ruleOfThirdsEnabled = true,
            centerCrossEnabled = true,
            safeAreaEnabled = true,
            safeAreaAspectNum = 4,
            safeAreaAspectDen = 3,
            safeAreaWidthPercent = 80f,
            lutEnabled = true,
            rotation = VideoRotation.ROTATION_90,
            mirrorHorizontal = true,
            flipVertical = true,
            zoomScale = 2f,
            panOffsetX = 0.1f,
            panOffsetY = -0.2f,
            scopeMode = ScopeMode.HISTOGRAM_RGB,
            isRecording = true,
            isFullRangeYuv = true,
        )
        val clean = RenderMath.cleanConfig(full)
        assertFalse(clean.peakingEnabled)
        assertFalse(clean.zebraEnabled)
        assertFalse(clean.zebraMidEnabled)
        assertFalse(clean.falseColorEnabled)
        assertEquals(FrameGuideAspect.NONE, clean.frameGuideAspect)
        assertFalse(clean.ruleOfThirdsEnabled)
        assertFalse(clean.centerCrossEnabled)
        assertFalse(clean.safeAreaEnabled)
        assertEquals(ScopeMode.OFF, clean.scopeMode)
        // 保留：LUT 与画面变换（旋转/镜像/翻转/缩放/平移）及瞬态状态
        assertTrue(clean.lutEnabled)
        assertEquals(VideoRotation.ROTATION_90, clean.rotation)
        assertTrue(clean.mirrorHorizontal)
        assertTrue(clean.flipVertical)
        assertEquals(2f, clean.zoomScale, 0f)
        assertEquals(0.1f, clean.panOffsetX, 0f)
        assertEquals(-0.2f, clean.panOffsetY, 0f)
        assertEquals(0.75f, clean.peakingMix, 0f)
        assertEquals(4, clean.safeAreaAspectNum)
        assertEquals(3, clean.safeAreaAspectDen)
        assertEquals(80f, clean.safeAreaWidthPercent, 0f)
        assertTrue(clean.isRecording)
        assertTrue(clean.isFullRangeYuv)
        // 原配置不被修改
        assertTrue(full.peakingEnabled)
        assertTrue(full.safeAreaEnabled)
        assertEquals(FrameGuideAspect.RATIO_239, full.frameGuideAspect)
    }

    @Test
    fun buildUvTransformForVideoSizeMatchesCleanContainAndZoomPan() {
        val m = RenderMath.buildUvTransformForVideoSize(2000f, 1200f, 1920f, 1080f)
        val direct = RenderMath.buildUvTransform(1920f, 1080f, 2000f, 1200f, RenderConfig.DEFAULT)
        assertEquals(direct.size, m.size)
        for (i in m.indices) assertEquals("m[$i]", direct[i], m[i], 1e-6f)

        // 16:9 视频进全屏 2000×1200：fitY = (16/9)/(5/3) = 16/15；
        // apply 返回 centered 输出（videoUV = out + 0.5）→ 屏幕顶部 videoUV.y = -0.5*fitY+0.5 = -1/30
        val (topX, topY) = apply(m, 0f, -0.5f)
        assertEquals(0f, topX, 1e-5f)
        assertEquals(-0.5f * (16f / 15f), topY, 1e-5f)
        assertEquals(-0.5f * (16f / 15f) + 0.5f, topY + 0.5f, 1e-5f)
        // 与 aspectFitGuideRect 的可见矩形上边 37.5px 一致：uv=0 处屏幕像素比例 = 0.5 - 0.5/fitY
        val visibleTopFrac = 0.5f - 0.5f / (16f / 15f)
        assertEquals(37.5f / 1200f, visibleTopFrac, 1e-5f)
        // 可见边界处 videoUV.y = 0：屏幕 y（centered）= -0.5/fitY → 像素比例 = 0.5 + (-0.5/fitY) = 37.5/1200
        assertEquals(37.5f / 1200f, 0.5f + (-0.5f / (16f / 15f)), 1e-5f)
        assertTrue("屏幕顶部 videoUV.y < 0 → 上下黑边", topY + 0.5f < 0f)

        // 叠加 zoom/pan（5 参重载）：AspectFit 后缩放 2x 与平移
        val cfg = RenderConfig.DEFAULT.copy(zoomScale = 2f, panOffsetX = 0.1f, panOffsetY = -0.2f)
        val mz = RenderMath.buildUvTransformForVideoSize(2000f, 1200f, 1920f, 1080f, cfg)
        val (cx, cy) = apply(mz, 0f, 0f)
        assertEquals(0.1f, cx, 1e-5f)
        assertEquals(-0.2f, cy, 1e-5f)
        val (px, py) = apply(mz, 0.25f, 0.25f)
        // fitX=1（view 更窄/等宽），zoom=2 → sx=0.5；fitY=16/15 → sy=0.53333
        assertEquals(0.25f * 0.5f + 0.1f, px, 1e-5f)
        assertEquals(0.25f * (16f / 15f) * 0.5f - 0.2f, py, 1e-5f)
    }

    @Test
    fun safeAreaRectContractExamples() {
        // 视口 1112×626，视频 16:9 → visibleRect = 1112×625.5（居中，上下各 0.25）
        val visible16 = RenderMath.aspectFitGuideRect(1112f, 626f, 16f / 9f)
        assertEquals(0.25f, visible16.top, 1e-4f)
        assertEquals(625.5f, visible16.height, 0.05f)

        // 默认 16:9 / 90% → 1000.8×562.95 居中（水平边距 55.6pt，垂直边距 31.525pt）
        val safe = RenderMath.safeAreaGuideRect(visible16, 16, 9, 90f)
        assertEquals(1000.8f, safe.width, 0.02f)
        assertEquals(562.95f, safe.height, 0.02f)
        assertGuideRect(safe, 55.6f, 31.525f, 1056.4f, 594.475f, 0.02f)
        assertEquals(55.6f, safe.left, 0.02f)
        assertEquals(1112f - safe.right, 55.6f, 0.02f)

        // 视频 2.39 → visibleRect = 1112×465.3；安全框 16:9 → base 827.2×465.3 → ×0.9 = 744.5×418.8
        val visible239 = RenderMath.aspectFitGuideRect(1112f, 626f, 2.39f)
        assertEquals(465.3f, visible239.height, 0.1f)
        val safe239 = RenderMath.safeAreaGuideRect(visible239, 16, 9, 90f)
        assertEquals(744.5f, safe239.width, 0.15f)
        assertEquals(418.8f, safe239.height, 0.15f)
        assertEquals(1112f * 0.5f, safe239.left + safe239.width * 0.5f, 0.05f)
        assertEquals(626f * 0.5f, safe239.top + safe239.height * 0.5f, 0.05f)
        // 安全框不超出视频可见区域
        assertTrue(safe239.left >= visible239.left - 0.01f)
        assertTrue(safe239.right <= visible239.right + 0.01f)
        assertTrue(safe239.top >= visible239.top - 0.01f)
        assertTrue(safe239.bottom <= visible239.bottom + 0.01f)

        // 跟随画面（num=0, den=1）→ 可见区域 × 0.9
        val follow16 = RenderMath.safeAreaGuideRect(visible16, 0, 1, 90f)
        assertEquals(1000.8f, follow16.width, 0.05f)
        assertEquals(562.95f, follow16.height, 0.05f)
        val follow239 = RenderMath.safeAreaGuideRect(visible239, 0, 1, 90f)
        assertEquals(1112f * 0.9f, follow239.width, 0.15f)
        assertEquals(465.3f * 0.9f, follow239.height, 0.15f)

        // 宽度 50% / 100% 边界（16:9 视频，默认 16:9 比例）
        val half = RenderMath.safeAreaGuideRect(visible16, 16, 9, 50f)
        assertEquals(556f, half.width, 0.05f)
        assertEquals(312.75f, half.height, 0.05f)
        assertGuideRect(half, 278f, 156.625f, 834f, 469.375f, 0.05f)
        val full = RenderMath.safeAreaGuideRect(visible16, 16, 9, 100f)
        assertEquals(1112f, full.width, 0.05f)
        assertEquals(625.5f, full.height, 0.05f)
        assertEquals(0.25f, full.top, 0.05f)

        // 越界宽度规整：<50 → 50；>100 → 100；NaN → 90
        assertGuideRect(RenderMath.safeAreaGuideRect(visible16, 16, 9, 10f), half.left, half.top, half.right, half.bottom, 0.05f)
        assertGuideRect(RenderMath.safeAreaGuideRect(visible16, 16, 9, 150f), full.left, full.top, full.right, full.bottom, 0.05f)
        assertGuideRect(RenderMath.safeAreaGuideRect(visible16, 16, 9, Float.NaN), safe.left, safe.top, safe.right, safe.bottom, 0.05f)

        // Android RectF 冻结签名与纯 Kotlin 版本一致（仅读取字段，可在 JVM mockable android.jar 运行）
        val visibleRf = RenderMath.aspectFitRect(1112f, 626f, 16f / 9f)
        assertEquals(0f, visibleRf.left, 1e-4f)
        assertEquals(0.25f, visibleRf.top, 1e-4f)
        assertEquals(1112f, visibleRf.right, 1e-4f)
        assertEquals(625.75f, visibleRf.bottom, 1e-4f)
        val safeRf = RenderMath.safeAreaRect(visibleRf, 16, 9, 90f)
        assertEquals(55.6f, safeRf.left, 0.02f)
        assertEquals(31.525f, safeRf.top, 0.02f)
        assertEquals(1056.4f, safeRf.right, 0.02f)
        assertEquals(594.475f, safeRf.bottom, 0.02f)
    }

    @Test
    fun safeAreaRectPresetsAndSanitize() {
        val visible = RenderMath.aspectFitGuideRect(1112f, 626f, 16f / 9f) // 1112×625.5

        // 1:1 → base 625.5×625.5 × 0.9
        val sq = RenderMath.safeAreaGuideRect(visible, 1, 1, 90f)
        assertEquals(562.95f, sq.width, 0.05f)
        assertEquals(562.95f, sq.height, 0.05f)

        // 4:3 → base 834×625.5 × 0.9
        val r43 = RenderMath.safeAreaGuideRect(visible, 4, 3, 90f)
        assertEquals(750.6f, r43.width, 0.05f)
        assertEquals(562.95f, r43.height, 0.05f)

        // 9:16 → base 351.84×625.5 × 0.9
        val r916 = RenderMath.safeAreaGuideRect(visible, 9, 16, 90f)
        assertEquals(625.5f * 9f / 16f * 0.9f, r916.width, 0.05f)
        assertEquals(562.95f, r916.height, 0.05f)

        // 2.39:1 (239,100) → base 1112×465.27 × 0.9
        val r239 = RenderMath.safeAreaGuideRect(visible, 239, 100, 90f)
        assertEquals(1000.8f, r239.width, 0.05f)
        assertEquals(1112f / 2.39f * 0.9f, r239.height, 0.1f)

        // 2.00:1 / 1.85:1
        val r200 = RenderMath.safeAreaGuideRect(visible, 2, 1, 90f)
        assertEquals(1000.8f, r200.width, 0.05f)
        assertEquals(1112f / 2f * 0.9f, r200.height, 0.1f)
        val r185 = RenderMath.safeAreaGuideRect(visible, 185, 100, 90f)
        assertEquals(1000.8f, r185.width, 0.05f)
        assertEquals(1112f / 1.85f * 0.9f, r185.height, 0.1f)

        // 自定义 5:4 → base 781.875×625.5 × 0.9
        val r54 = RenderMath.safeAreaGuideRect(visible, 5, 4, 90f)
        assertEquals(625.5f * 5f / 4f * 0.9f, r54.width, 0.05f)
        assertEquals(562.95f, r54.height, 0.05f)

        // 合法性规整：num < 0 → 0（跟随画面）；den <= 0 → 1；num > 0 && den <= 0 时 den=1
        val negNum = RenderMath.safeAreaGuideRect(visible, -3, 0, 90f)
        assertEquals(1000.8f, negNum.width, 0.05f)
        assertEquals(562.95f, negNum.height, 0.05f)
        val zeroDen = RenderMath.safeAreaGuideRect(visible, 16, 0, 90f)
        assertEquals(1000.8f, zeroDen.width, 0.05f)
        assertEquals(1112f / 16f * 0.9f, zeroDen.height, 0.05f)
        val negDen = RenderMath.safeAreaGuideRect(visible, 16, -2, 90f)
        assertEquals(zeroDen.width, negDen.width, 1e-4f)
        assertEquals(zeroDen.height, negDen.height, 1e-4f)

        // 退化可见区域（0 宽/高）→ 安全框退化为 0 尺寸，不产生 NaN/负尺寸
        val degenerate = RenderMath.safeAreaGuideRect(GuideRect(10f, 10f, 10f, 10f), 16, 9, 90f)
        assertEquals(0f, degenerate.width, 1e-5f)
        assertEquals(0f, degenerate.height, 1e-5f)
        assertFalse(degenerate.left.isNaN())
        assertFalse(degenerate.top.isNaN())
    }

    @Test
    fun buildGuideTrianglesSafeAreaUsesVisibleVideoRect() {
        val cfg = RenderConfig.DEFAULT.copy(safeAreaEnabled = true) // 16:9 / 90%
        // 1112×626 视口 + 16:9 视频 → 安全框 1000.8×562.95 居中；1px 描边向外扩 0.5（density=1）
        val tris16 = RenderMath.buildGuideTriangles(1112f, 626f, cfg, 1f, videoAspect = 16f / 9f)
        assertEquals(48, tris16.size)
        val b16 = bounds(tris16)
        assertEquals(55.1f, b16[0], 0.05f)
        assertEquals(31.025f, b16[1], 0.05f)
        assertEquals(1056.9f, b16[2], 0.05f)
        assertEquals(594.975f, b16[3], 0.05f)

        // 2.39:1 视频 → 安全框基于可见 1112×465.3，不超出可见区域
        val tris239 = RenderMath.buildGuideTriangles(1112f, 626f, cfg, 1f, videoAspect = 2.39f)
        val b239 = bounds(tris239)
        assertEquals(1112f / 2.39f * 16f / 9f * 0.9f, b239[2] - b239[0] - 1f, 0.2f)
        assertEquals(1112f / 2.39f * 0.9f, b239[3] - b239[1] - 1f, 0.2f)
        assertEquals(556f, (b239[0] + b239[2]) * 0.5f, 0.05f)
        assertEquals(313f, (b239[1] + b239[3]) * 0.5f, 0.05f)

        // 未知视频尺寸（默认 videoAspect=0）→ 可见区域 = 视口
        val trisUnknown = RenderMath.buildGuideTriangles(1112f, 626f, cfg, 1f)
        val bUnknown = bounds(trisUnknown)
        assertEquals(1112f * 0.9f, bUnknown[2] - bUnknown[0] - 1f, 0.1f)

        // 跟随画面（0/1）+ 宽度 50%：基于可见 1112×625.5 × 0.5 = 556×312.75
        val followCfg = cfg.copy(safeAreaAspectNum = 0, safeAreaAspectDen = 1, safeAreaWidthPercent = 50f)
        val bFollow = bounds(RenderMath.buildGuideTriangles(1112f, 626f, followCfg, 1f, videoAspect = 16f / 9f))
        assertEquals(556f, bFollow[2] - bFollow[0] - 1f, 0.1f)
        assertEquals(312.75f, bFollow[3] - bFollow[1] - 1f, 0.1f)
    }

    /** 返回三角形顶点包围盒 [minX, minY, maxX, maxY]。 */
    private fun bounds(tris: FloatArray): FloatArray {
        var minX = Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        var i = 0
        while (i < tris.size) {
            minX = minOf(minX, tris[i]); maxX = maxOf(maxX, tris[i])
            minY = minOf(minY, tris[i + 1]); maxY = maxOf(maxY, tris[i + 1])
            i += 2
        }
        return floatArrayOf(minX, minY, maxX, maxY)
    }

    private fun assertArrayEqualsTol(expected: FloatArray, actual: FloatArray) {
        assertEquals(expected.size, actual.size)
        for (i in expected.indices) {
            assertTrue("idx $i expected=${expected[i]} actual=${actual[i]}", kotlin.math.abs(expected[i] - actual[i]) < 1e-4f)
        }
    }
}
