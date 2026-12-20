package com.dsh.cinemonitor.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 共享渲染配置新字段/常量/规整逻辑单测（契约 §2.1 / §1.4）。 */
class RenderTypesTest {

    @Test
    fun defaultValuesMatchContract() {
        val d = RenderConfig.DEFAULT
        assertEquals(1.0f, d.peakingMix, 0f)
        assertEquals(16, d.safeAreaAspectNum)
        assertEquals(9, d.safeAreaAspectDen)
        assertEquals(90.0f, d.safeAreaWidthPercent, 0f)
        assertEquals(0.5f, d.frameMatteOpacity, 0f)
        assertFalse(d.safeAreaEnabled)
        assertFalse(d.ruleOfThirdsEnabled)
        assertFalse(d.centerCrossEnabled)
        assertEquals(FrameGuideAspect.NONE, d.frameGuideAspect)
        assertFalse(d.peakingEnabled)
        assertFalse(d.zebraEnabled)
        assertFalse(d.falseColorEnabled)
        assertEquals(VideoRotation.ROTATION_0, d.rotation)
        assertEquals(1.0f, d.zoomScale, 0f)
    }

    @Test
    fun sharedConstantsMatchContract() {
        assertEquals(0.5f, RenderConfig.GUIDE_DEFAULT_MATTE_OPACITY, 0f)
        assertEquals(0.50f, RenderConfig.GUIDE_MATTE_LIGHT, 0f)
        assertEquals(0.75f, RenderConfig.GUIDE_MATTE_MEDIUM, 0f)
        assertEquals(1.00f, RenderConfig.GUIDE_MATTE_DEEP, 0f)
        assertEquals(16, RenderConfig.SAFE_AREA_DEFAULT_ASPECT_NUM)
        assertEquals(9, RenderConfig.SAFE_AREA_DEFAULT_ASPECT_DEN)
        assertEquals(90.0f, RenderConfig.SAFE_AREA_DEFAULT_WIDTH_PERCENT, 0f)
        assertEquals(50.0f, RenderConfig.SAFE_AREA_MIN_WIDTH_PERCENT, 0f)
        assertEquals(100.0f, RenderConfig.SAFE_AREA_MAX_WIDTH_PERCENT, 0f)
        assertEquals(14.0f, RenderConfig.SAFE_AREA_CENTER_CROSS_ARM_DP, 0f)
    }

    @Test
    fun sanitizedClampsAndNormalizesOutOfRangeValues() {
        val raw = RenderConfig(
            peakingMix = 3f,
            safeAreaAspectNum = -2,
            safeAreaAspectDen = 0,
            safeAreaWidthPercent = 20f,
            frameMatteOpacity = 0.8f,
        ).sanitized()
        assertEquals(1f, raw.peakingMix, 0f)
        assertEquals(0, raw.safeAreaAspectNum)
        assertEquals(1, raw.safeAreaAspectDen)
        assertEquals(50f, raw.safeAreaWidthPercent, 0f)
        assertEquals(0.75f, raw.frameMatteOpacity, 0f)

        val high = RenderConfig(
            peakingMix = -1f,
            safeAreaAspectNum = 239,
            safeAreaAspectDen = 100,
            safeAreaWidthPercent = 150f,
            frameMatteOpacity = 0.6f,
        ).sanitized()
        assertEquals(0f, high.peakingMix, 0f)
        assertEquals(239, high.safeAreaAspectNum)
        assertEquals(100, high.safeAreaAspectDen)
        assertEquals(100f, high.safeAreaWidthPercent, 0f)
        assertEquals(0.5f, high.frameMatteOpacity, 0f)

        // 合法值保持不变
        val legal = RenderConfig(safeAreaAspectNum = 0, safeAreaAspectDen = 1, safeAreaWidthPercent = 85f, frameMatteOpacity = 1f, peakingMix = 0.5f).sanitized()
        assertEquals(0, legal.safeAreaAspectNum)
        assertEquals(1, legal.safeAreaAspectDen)
        assertEquals(85f, legal.safeAreaWidthPercent, 0f)
        assertEquals(1f, legal.frameMatteOpacity, 0f)
        assertEquals(0.5f, legal.peakingMix, 0f)
        assertTrue(legal == RenderConfig(safeAreaAspectNum = 0, safeAreaAspectDen = 1, safeAreaWidthPercent = 85f, frameMatteOpacity = 1f, peakingMix = 0.5f))
    }

    @Test
    fun matteOpacityNormalizesToFrozenSteps() {
        assertEquals(0.5f, RenderConfig.normalizeMatteOpacity(0.4f), 0f)
        assertEquals(0.5f, RenderConfig.normalizeMatteOpacity(0.5f), 0f)
        assertEquals(0.75f, RenderConfig.normalizeMatteOpacity(0.75f), 0f)
        assertEquals(1.0f, RenderConfig.normalizeMatteOpacity(1.0f), 0f)
        assertEquals(0.5f, RenderConfig.normalizeMatteOpacity(Float.NaN), 0f)
    }

    @Test
    fun cleanFeedConfigCopyPreservesTransformAndLut() {
        // P1-9 clean 副本契约：关闭辅助层，保留 LUT/transform/zoom/pan
        val full = RenderConfig(
            peakingEnabled = true,
            zebraEnabled = true,
            zebraMidEnabled = true,
            falseColorEnabled = true,
            frameGuideAspect = FrameGuideAspect.RATIO_239,
            ruleOfThirdsEnabled = true,
            centerCrossEnabled = true,
            safeAreaEnabled = true,
            lutEnabled = true,
            rotation = VideoRotation.ROTATION_90,
            mirrorHorizontal = true,
            flipVertical = true,
            zoomScale = 2f,
            panOffsetX = 0.1f,
            panOffsetY = -0.2f,
            scopeMode = ScopeMode.HISTOGRAM_LUMA,
        )
        val clean = full.copy(
            peakingEnabled = false,
            zebraEnabled = false,
            zebraMidEnabled = false,
            falseColorEnabled = false,
            frameGuideAspect = FrameGuideAspect.NONE,
            ruleOfThirdsEnabled = false,
            centerCrossEnabled = false,
            safeAreaEnabled = false,
            scopeMode = ScopeMode.OFF,
        )
        assertFalse(clean.peakingEnabled)
        assertFalse(clean.zebraEnabled)
        assertFalse(clean.zebraMidEnabled)
        assertFalse(clean.falseColorEnabled)
        assertEquals(FrameGuideAspect.NONE, clean.frameGuideAspect)
        assertFalse(clean.ruleOfThirdsEnabled)
        assertFalse(clean.centerCrossEnabled)
        assertFalse(clean.safeAreaEnabled)
        assertEquals(ScopeMode.OFF, clean.scopeMode)
        assertTrue(clean.lutEnabled)
        assertEquals(VideoRotation.ROTATION_90, clean.rotation)
        assertTrue(clean.mirrorHorizontal)
        assertTrue(clean.flipVertical)
        assertEquals(2f, clean.zoomScale, 0f)
        assertEquals(0.1f, clean.panOffsetX, 0f)
        assertEquals(-0.2f, clean.panOffsetY, 0f)
        // 原配置不被修改
        assertTrue(full.peakingEnabled)
        assertTrue(full.safeAreaEnabled)
    }
}
