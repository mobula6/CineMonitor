package com.dsh.cinemonitor.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2-2 渲染动效时基 + 着色器 uniform 单测（契约 §2.5 / §7 P2-2）。
 * 覆盖：uPeakingMix 180ms / 120ms、uReveal 220ms / 120ms、伪色/斑马 160ms / 120ms、
 * peakingMix 强度 50%/100%、关闭先动画 mix→0 再撤销 flag、打断续播、动画结束停止调度、shader 源断言。
 */
class RenderFxAnimatorTest {

    private fun cfg(
        peaking: Boolean = false,
        mix: Float = 1f,
        falseColor: Boolean = false,
        zebra: Boolean = false,
        zebraMid: Boolean = false,
    ) = RenderConfig.DEFAULT.copy(
        peakingEnabled = peaking,
        peakingMix = mix,
        falseColorEnabled = falseColor,
        zebraEnabled = zebra,
        zebraMidEnabled = zebraMid,
    )

    @Test
    fun defaultTimingMatchesContractTokens() {
        val t = RenderFxAnimator.Timing()
        assertEquals(180L, t.peakMixInMs)
        assertEquals(120L, t.peakMixOutMs)
        assertEquals(220L, t.revealInMs)
        assertEquals(120L, t.revealOutMs)
        assertEquals(160L, t.fxFadeInMs)
        assertEquals(120L, t.fxFadeOutMs)
    }

    @Test
    fun peakingEnableAnimatesMix180msAndReveal220msThenStops() {
        val a = RenderFxAnimator()
        val on = cfg(peaking = true, mix = 1f)
        val s0 = a.update(on, 0L)
        assertEquals(0f, s0.peakingMix, 1e-5f)
        assertEquals(0f, s0.reveal, 1e-5f)
        assertTrue(s0.peakingActive)
        assertTrue(s0.animating)

        val s90 = a.update(on, ms(90))
        assertEquals(0.5f, s90.peakingMix, 0.01f)
        assertEquals(90f / 220f, s90.reveal, 0.01f)
        assertTrue(s90.animating)

        val s180 = a.update(on, ms(180))
        assertEquals(1f, s180.peakingMix, 1e-4f)
        assertEquals(180f / 220f, s180.reveal, 0.01f)
        assertTrue("峰值完成但 reveal 仍在进行", s180.animating)

        val s220 = a.update(on, ms(220))
        assertEquals(1f, s220.peakingMix, 1e-4f)
        assertEquals(1f, s220.reveal, 1e-4f)
        assertFalse("220ms 后动画结束（渲染器停止自调度）", s220.animating)
        assertTrue(s220.peakingActive)

        val s1000 = a.update(on, ms(1000))
        assertEquals(1f, s1000.peakingMix, 1e-4f)
        assertFalse(s1000.animating)
    }

    @Test
    fun peakingMixIntensity50And100Percent() {
        val half = cfg(peaking = true, mix = 0.5f)
        val a = RenderFxAnimator()
        a.update(half, 0L)
        val mid = a.update(half, ms(90))
        assertEquals(0.25f, mid.peakingMix, 0.01f)
        val done = a.update(half, ms(500))
        assertEquals(0.5f, done.peakingMix, 1e-4f)
        assertFalse(done.animating)

        val full = cfg(peaking = true, mix = 1f)
        val b = RenderFxAnimator()
        b.update(full, 0L)
        assertEquals(1f, b.update(full, ms(500)).peakingMix, 1e-4f)

        // 强度位非法值规整到 0..1
        val clamp = cfg(peaking = true, mix = 3f)
        val c = RenderFxAnimator()
        c.update(clamp, 0L)
        assertEquals(1f, c.update(clamp, ms(500)).peakingMix, 1e-4f)
    }

    @Test
    fun disableFadesMixToZeroBeforeClearingActiveFlag() {
        val a = RenderFxAnimator()
        val on = cfg(peaking = true, mix = 1f)
        val off = cfg(peaking = false)
        a.update(on, ms(1000))
        val settled = a.update(on, ms(1500))
        assertEquals(1f, settled.peakingMix, 1e-4f)
        assertTrue(settled.peakingActive)

        // 关闭：启动 120ms 淡出，flag 仍保持（shader 变体不清）
        val d0 = a.update(off, ms(2000))
        assertTrue(d0.animating)
        assertTrue("淡出期间特性 flag 仍保持", d0.peakingActive)
        assertEquals(1f, d0.peakingMix, 1e-4f)

        val d60 = a.update(off, ms(2060))
        assertEquals(0.5f, d60.peakingMix, 0.01f)
        assertTrue(d60.peakingActive)
        assertTrue(d60.animating)

        val d120 = a.update(off, ms(2120))
        assertEquals(0f, d120.peakingMix, 1e-5f)
        assertFalse("淡出完成才撤销 flag", d120.peakingActive)
        assertFalse(d120.animating)
        assertEquals(0f, d120.reveal, 1e-5f)
    }

    @Test
    fun falseColorAndZebraFadeIn160msWith220msReveal() {
        val a = RenderFxAnimator()
        val fc = cfg(falseColor = true)
        a.update(fc, 0L)
        val fc80 = a.update(fc, ms(80))
        assertEquals(0.5f, fc80.falseColorMix, 0.01f)
        assertEquals(80f / 220f, fc80.reveal, 0.01f)
        assertTrue(fc80.falseColorActive)
        assertTrue(fc80.animating)
        val fc160 = a.update(fc, ms(160))
        assertEquals(1f, fc160.falseColorMix, 1e-4f)
        assertTrue(fc160.animating)
        val fc220 = a.update(fc, ms(220))
        assertEquals(1f, fc220.reveal, 1e-4f)
        assertFalse(fc220.animating)

        // 斑马（高阈值 + 中阈值）160ms 淡入
        val b = RenderFxAnimator()
        val zb = cfg(zebra = true, zebraMid = true)
        b.update(zb, 0L)
        val zb80 = b.update(zb, ms(80))
        assertEquals(0.5f, zb80.zebraMix, 0.01f)
        assertTrue(zb80.zebraActive)
        assertTrue(zb80.zebraMidActive)
        val zb220 = b.update(zb, ms(220))
        assertEquals(1f, zb220.zebraMix, 1e-4f)
        assertEquals(1f, zb220.reveal, 1e-4f)
        assertFalse(zb220.animating)

        // 关闭斑马：120ms 淡出后撤销 flag
        val zbOff = cfg()
        b.update(zbOff, ms(1000))
        val zbOff60 = b.update(zbOff, ms(1060))
        assertEquals(0.5f, zbOff60.zebraMix, 0.01f)
        assertTrue(zbOff60.zebraActive)
        val zbOff120 = b.update(zbOff, ms(1120))
        assertEquals(0f, zbOff120.zebraMix, 1e-5f)
        assertFalse(zbOff120.zebraActive)
        assertFalse(zbOff120.zebraMidActive)
        assertFalse(zbOff120.animating)
    }

    @Test
    fun retargetingMidAnimationContinuesFromCurrentValue() {
        val a = RenderFxAnimator()
        val on = cfg(peaking = true, mix = 1f)
        val off = cfg(peaking = false)
        a.update(on, 0L)
        val half = a.update(on, ms(90))
        assertEquals(0.5f, half.peakingMix, 0.01f)
        // 在 0.5 处关闭：从当前值 120ms 淡出，不跳回 1/0
        val d0 = a.update(off, ms(90))
        assertTrue(d0.peakingActive)
        val d60 = a.update(off, ms(150))
        assertEquals(0.25f, d60.peakingMix, 0.01f)
        assertTrue(d60.peakingActive)
        val d120 = a.update(off, ms(210))
        assertEquals(0f, d120.peakingMix, 1e-5f)
        assertFalse(d120.peakingActive)
        assertFalse(d120.animating)
    }

    @Test
    fun reEnablingAfterFadeOutRestartsReveal() {
        val a = RenderFxAnimator()
        val on = cfg(peaking = true, mix = 1f)
        val off = cfg(peaking = false)
        a.update(on, ms(0))
        a.update(on, ms(300))
        a.update(off, ms(1000))
        val offSettled = a.update(off, ms(1120))
        assertFalse(offSettled.animating)
        assertEquals(0f, offSettled.reveal, 1e-5f)
        // 重新开启 → reveal/peakingMix 重新从 0 动画
        val re0 = a.update(on, ms(2000))
        assertEquals(0f, re0.reveal, 1e-5f)
        assertEquals(0f, re0.peakingMix, 1e-5f)
        assertTrue(re0.animating)
        val re110 = a.update(on, ms(2110))
        assertEquals(0.5f, re110.reveal, 0.01f)
        val re220 = a.update(on, ms(2220))
        assertEquals(1f, re220.reveal, 1e-4f)
        assertFalse(re220.animating)
    }

    @Test
    fun resetClearsAllState() {
        val a = RenderFxAnimator()
        a.update(cfg(peaking = true, falseColor = true, zebra = true, zebraMid = true), ms(0))
        a.update(cfg(peaking = true, falseColor = true, zebra = true, zebraMid = true), ms(300))
        a.reset()
        val st = a.state
        assertEquals(0f, st.peakingMix, 0f)
        assertEquals(0f, st.reveal, 0f)
        assertEquals(0f, st.falseColorMix, 0f)
        assertEquals(0f, st.zebraMix, 0f)
        assertFalse(st.peakingActive)
        assertFalse(st.falseColorActive)
        assertFalse(st.zebraActive)
        assertFalse(st.zebraMidActive)
        assertFalse(st.animating)
    }

    @Test
    fun shaderSourceContainsP22MixAndRevealUniforms() {
        val base = MonitorShaders.fragmentSource(oes = false, lut = false, falseColor = false, zebra = false, peaking = false)
        assertTrue(base.contains("uniform float uPeakingMix;"))
        assertTrue(base.contains("uniform float uReveal;"))
        assertTrue(base.contains("uniform float uFalseColorMix;"))
        assertTrue(base.contains("uniform float uZebraMix;"))
        assertFalse("基础变体不生成 revealMask 代码", base.contains("revealMask"))

        val fc = MonitorShaders.fragmentSource(oes = false, lut = false, falseColor = true, zebra = false, peaking = false)
        assertTrue(fc.contains("length(vScreenUV - vec2(0.5)) / 0.70710678"))
        assertTrue(fc.contains("clamp((uReveal * 1.35 - revealDist) * 10.0, 0.0, 1.0)"))
        assertTrue(fc.contains("rgb = mix(rgb, fcResult, uFalseColorMix * revealMask);"))

        val zb = MonitorShaders.fragmentSource(oes = false, lut = false, falseColor = false, zebra = true, peaking = false)
        assertTrue(zb.contains("vec3 stripeResult = hitHigh"))
        assertTrue(zb.contains("rgb = mix(rgb, stripeResult, uZebraMix * revealMask);"))

        // 伪色开启时屏蔽斑马（不编译斑马块）
        val both = MonitorShaders.fragmentSource(oes = false, lut = false, falseColor = true, zebra = true, peaking = false)
        assertTrue(both.contains("FLAG_FALSE_COLOR"))
        assertFalse(both.contains("stripeResult"))

        val pk = MonitorShaders.fragmentSource(oes = false, lut = false, falseColor = false, zebra = false, peaking = true)
        assertTrue(pk.contains("float strength = clamp((edge - uPeakingThreshold) * 3.0, 0.0, 1.0);"))
        assertTrue(pk.contains("rgb = mix(rgb, uPeakingColor, strength * uPeakingMix * revealMask);"))
        assertTrue(pk.contains("rgb = mix(rgb, vec3(luma * 0.42), uPeakingMix);"))
        assertTrue(pk.contains("uPeakingMix > 0.01"))

        val pkOes = MonitorShaders.fragmentSource(oes = true, lut = false, falseColor = false, zebra = false, peaking = true)
        assertTrue(pkOes.contains("float cm_luma_at(vec2 uv)"))
        assertTrue(pkOes.contains("strength * uPeakingMix * revealMask"))
    }

    private fun ms(v: Long): Long = v * 1_000_000L
}
