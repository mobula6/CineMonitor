package com.dsh.cinemonitor.ui

import com.dsh.cinemonitor.render.FrameGuideAspect
import com.dsh.cinemonitor.render.RenderConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 辅助线与安全框面板纯逻辑测试（契约 §1.4 / P1-10 / P1-11）。 */
class GuideConfigMathTest {

    @Test
    fun aspectAndOverlayTransitions() {
        var c = RenderConfig.DEFAULT
        assertEquals(FrameGuideAspect.NONE, c.frameGuideAspect)
        assertFalse(c.ruleOfThirdsEnabled)
        c = GuideConfigMath.withAspect(c, FrameGuideAspect.RATIO_239)
        assertEquals(FrameGuideAspect.RATIO_239, c.frameGuideAspect)
        c = GuideConfigMath.withOverlay(c, thirds = true)
        assertTrue(c.ruleOfThirdsEnabled)
        assertFalse(c.centerCrossEnabled)
        c = GuideConfigMath.withOverlay(c, centerCross = true, safeArea = true)
        assertTrue(c.ruleOfThirdsEnabled)
        assertTrue(c.centerCrossEnabled)
        assertTrue(c.safeAreaEnabled)
        c = GuideConfigMath.withAspect(c, FrameGuideAspect.NONE)
        assertEquals(FrameGuideAspect.NONE, c.frameGuideAspect)
        // 数值保留
        assertTrue(c.ruleOfThirdsEnabled)
        assertTrue(c.safeAreaEnabled)
    }

    @Test
    fun matteSemantics() {
        var c = RenderConfig.DEFAULT
        assertEquals(0.50f, c.frameMatteOpacity, 1e-6f)
        c = GuideConfigMath.withMatte(c, 0.50f)
        assertEquals(RenderConfig.GUIDE_MATTE_LIGHT, c.frameMatteOpacity, 1e-6f)
        c = GuideConfigMath.withMatte(c, 0.75f)
        assertEquals(RenderConfig.GUIDE_MATTE_MEDIUM, c.frameMatteOpacity, 1e-6f)
        c = GuideConfigMath.withMatte(c, 1.0f)
        assertEquals(RenderConfig.GUIDE_MATTE_DEEP, c.frameMatteOpacity, 1e-6f)
    }

    @Test
    fun safeAreaPresets() {
        var c = RenderConfig.DEFAULT
        assertEquals(16, c.safeAreaAspectNum)
        assertEquals(9, c.safeAreaAspectDen)
        assertEquals(90f, c.safeAreaWidthPercent, 1e-6f)
        assertEquals(1, GuideConfigMath.safePresetIndex(c)) // 16:9

        c = GuideConfigMath.withSafePreset(c, 0)
        assertEquals(0, c.safeAreaAspectNum)
        assertEquals(1, c.safeAreaAspectDen)
        assertEquals(0, GuideConfigMath.safePresetIndex(c))

        val expected = listOf(0 to 1, 16 to 9, 4 to 3, 1 to 1, 239 to 100, 9 to 16)
        for (i in 0 until 6) {
            val next = GuideConfigMath.withSafePreset(RenderConfig.DEFAULT, i)
            assertEquals(expected[i].first, next.safeAreaAspectNum)
            assertEquals(expected[i].second, next.safeAreaAspectDen)
            assertEquals(i, GuideConfigMath.safePresetIndex(next))
        }
        // 从 2.39:1 (239,100) 切自定义保持 239/100 可编辑
        val r239 = GuideConfigMath.withSafePreset(RenderConfig.DEFAULT, 4)
        val custom = GuideConfigMath.withSafePreset(r239, GuideConfigMath.CUSTOM_INDEX)
        assertEquals(239, custom.safeAreaAspectNum)
        assertEquals(100, custom.safeAreaAspectDen)
        // 数值 239/100 与 2.39:1 等价；自定义编辑态由 displayPresetIndex 保持自定义选中
        assertEquals(4, GuideConfigMath.safePresetIndex(custom))
        assertEquals(GuideConfigMath.CUSTOM_INDEX, GuideConfigMath.displayPresetIndex(custom, customMode = true))
        assertEquals(4, GuideConfigMath.displayPresetIndex(custom, customMode = false))
        assertEquals(GuideConfigMath.CUSTOM_INDEX, GuideConfigMath.displayPresetIndex(GuideConfigMath.withCustomNum(custom, 5), customMode = true))
        // 跟随画面恒为 0（即使 customMode=true 也不显示自定义）
        val followCfg = GuideConfigMath.withSafePreset(RenderConfig.DEFAULT, 0)
        assertEquals(0, GuideConfigMath.displayPresetIndex(followCfg, customMode = false))
        assertEquals(0, GuideConfigMath.displayPresetIndex(followCfg, customMode = true))
        assertEquals(1, GuideConfigMath.displayPresetIndex(RenderConfig.DEFAULT, customMode = false))
        // 从跟随画面切自定义 → 16:9 种子
        val fromFollow = GuideConfigMath.withSafePreset(RenderConfig.DEFAULT, 0)
        val custom2 = GuideConfigMath.withSafePreset(fromFollow, GuideConfigMath.CUSTOM_INDEX)
        assertEquals(16, custom2.safeAreaAspectNum)
        assertEquals(9, custom2.safeAreaAspectDen)
        // 自定义比例 1..300 规整
        c = GuideConfigMath.withCustomNum(custom2, 0)
        assertEquals(1, c.safeAreaAspectNum)
        c = GuideConfigMath.withCustomNum(c, 301)
        assertEquals(300, c.safeAreaAspectNum)
        c = GuideConfigMath.withCustomDen(c, 0)
        assertEquals(1, c.safeAreaAspectDen)
        c = GuideConfigMath.withCustomDen(c, 999)
        assertEquals(300, c.safeAreaAspectDen)
    }

    @Test
    fun safeAreaWidthStep() {
        var c = RenderConfig.DEFAULT
        assertEquals(90f, c.safeAreaWidthPercent, 1e-6f)
        c = GuideConfigMath.stepSafeWidth(c, -1)
        assertEquals(85f, c.safeAreaWidthPercent, 1e-6f)
        c = GuideConfigMath.stepSafeWidth(c, -20)
        assertEquals(50f, c.safeAreaWidthPercent, 1e-6f)
        c = GuideConfigMath.stepSafeWidth(c, 30)
        assertEquals(100f, c.safeAreaWidthPercent, 1e-6f)
        // 非 5 对齐值规整
        assertEquals(90f, GuideConfigMath.roundWidthPercent(88f), 1e-6f)
        assertEquals(95f, GuideConfigMath.roundWidthPercent(93f), 1e-6f)
        assertEquals(50f, GuideConfigMath.roundWidthPercent(10f), 1e-6f)
        assertEquals(100f, GuideConfigMath.roundWidthPercent(250f), 1e-6f)
    }
}
