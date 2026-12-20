package com.dsh.cinemonitor.ui

import com.dsh.cinemonitor.media.AudioLevels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.exp

/**
 * 音频电平表平滑器纯 JVM 单测（契约 §2.5 / §7 P2-3 / §8）。
 * 覆盖：attack 70ms / release 150ms / 峰值保持 900ms + 18dB/s / dt clamp 1..200 /
 * 静默 >300ms 回 -60 / clipped 1000ms / dt 与静默边界 / reset / snapshot / 相同值不重复输出。
 */
class AudioMeterSmootherTest {

    private fun rms(l: Float, r: Float, ts: Long = 0L) = AudioLevels(
        leftRmsDb = l, rightRmsDb = r, leftPeakDb = l, rightPeakDb = r, timestampMs = ts,
    )

    @Test
    fun attackTimeConstantIsAbout70ms() {
        val s = AudioMeterSmoother()
        val lvl = rms(0f, 0f)
        // 首次 dt=1ms，之后 10ms 步进到 70ms → 累计等效 71ms
        s.feed(lvl.copy(timestampMs = 1000L), 1000L)
        var t = 1000L
        for (i in 1..7) {
            t += 10L
            s.feed(lvl.copy(timestampMs = t), t)
        }
        val expected = -60f + 60f * (1f - exp(-71.0 / 70.0).toFloat()) // ≈ -21.75 dB（63.7% 到达）
        assertEquals(expected, s.snapshot().leftDb, 0.3f)
        assertEquals(expected, s.snapshot().rightDb, 0.3f)
    }

    @Test
    fun releaseTimeConstantIsAbout150ms() {
        val s = AudioMeterSmoother()
        val full = rms(0f, 0f)
        var t = 1000L
        s.feed(full.copy(timestampMs = t), t)
        // 预热到接近 0 dBFS
        for (i in 0 until 150) {
            t += 10L
            s.feed(full.copy(timestampMs = t), t)
        }
        assertTrue("warmup left=${s.snapshot().leftDb}", s.snapshot().leftDb > -0.5f)

        val silence = rms(-60f, -60f)
        s.feed(silence.copy(timestampMs = t), t)
        for (i in 1..15) { // 150ms
            t += 10L
            s.feed(silence.copy(timestampMs = t), t)
        }
        // 从 0 dBFS 释放：剩余 exp(-150/150) ≈ 0.3679 → 电平 = -60*(1-exp(-1)) ≈ -37.93 dB
        val expected = -60f * (1f - exp(-1.0).toFloat())
        assertEquals(expected, s.snapshot().leftDb, 0.6f)
    }

    @Test
    fun peakHolds900msThenDecays18DbPerSecond() {
        val s = AudioMeterSmoother()
        s.feed(rms(-60f, -60f).copy(leftPeakDb = 0f, rightPeakDb = 0f, timestampMs = 1000L), 1000L)
        assertEquals(0f, s.snapshot().peakLeftDb, 1e-3f)
        assertEquals(0f, s.snapshot().peakRightDb, 1e-3f)

        s.tick(1900L) // hold 到 1000+900=1900 仍保持
        assertEquals(0f, s.snapshot().peakLeftDb, 1e-3f)

        s.tick(2900L) // 保持结束后 1s → -18 dB
        assertEquals(-18f, s.snapshot().peakLeftDb, 0.05f)
        assertEquals(-18f, s.snapshot().peakRightDb, 0.05f)

        s.tick(3900L) // 再 1s → -36 dB
        assertEquals(-36f, s.snapshot().peakLeftDb, 0.05f)

        s.tick(5500L) // 超过 0→-60 所需 3.33s → 钳制下限 -60
        assertEquals(-60f, s.snapshot().peakLeftDb, 1e-3f)
    }

    @Test
    fun dtIsClampedTo1Through200Ms() {
        val s = AudioMeterSmoother()
        // 首次 feed dt=1ms
        s.feed(rms(0f, 0f), 1000L)
        val afterFirst = s.snapshot().leftDb
        assertEquals(-60f + 60f * (1f - exp(-1.0 / 70.0).toFloat()), afterFirst, 0.05f)
        assertTrue("首次 dt=1 不应立即到达 0", afterFirst < -55f)

        // 巨大时间差被 clamp 到 200ms（不是 5000ms，也不到 0）
        val s2 = AudioMeterSmoother()
        s2.feed(rms(0f, 0f), 0L)
        s2.feed(rms(0f, 0f).copy(timestampMs = 5000L), 5000L)
        val db = s2.snapshot().leftDb
        // 首次 dt=1 后再以 200ms 推进：剩余 60*exp(-1/70)*exp(-200/70) ≈ 3.40 dB → ≈ -3.40 dB（若未 clamp 会直接到 0）
        val expected = -60f + 60f * (1f - exp(-1.0 / 70.0).toFloat() * exp(-200.0 / 70.0).toFloat())
        assertEquals(expected, db, 0.5f)
        assertTrue("dt 应被 clamp 到 200ms（db=$db）", db > -6f && db < -1f)

        // 相同时间戳再次 feed → dt clamp 下限 1ms（推进极小）
        val before = s2.snapshot().leftDb
        s2.feed(rms(0f, 0f).copy(timestampMs = 5000L), 5000L)
        val delta = s2.snapshot().leftDb - before
        assertTrue("dt 下限 1ms 的推进应很小（delta=$delta）", delta > 0.01f && delta < 0.5f)
    }

    @Test
    fun silenceTimeoutFadesToFloorAfter300ms() {
        val s = AudioMeterSmoother()
        val lvl = rms(0f, 0f)
        var t = 1000L
        s.feed(lvl.copy(timestampMs = t), t)
        // 预热到 0 dBFS（同时刷新峰值保持）
        while (t < 3000L) {
            t += 10L
            s.feed(lvl.copy(timestampMs = t), t)
        }
        assertTrue(s.snapshot().leftDb > -0.5f)

        // 静默开始（最后一次样本 t=3000）
        t = 3080L
        s.tick(t) // 80ms 未超时 → 不衰减
        assertTrue("300ms 内不应衰减", s.snapshot().leftDb > -0.5f)

        t = 3300L
        s.tick(t) // 300ms（不大于 300）→ 仍不衰减
        assertTrue("恰 300ms 不应衰减", s.snapshot().leftDb > -0.5f)

        t = 3366L
        s.tick(t) // 366ms → 开始向 -60 平滑
        assertTrue("超过 300ms 后应开始衰减（db=${s.snapshot().leftDb}）", s.snapshot().leftDb < -5f)

        while (t < 7500L) {
            t += 66L
            s.tick(t)
        }
        assertEquals(-60f, s.snapshot().leftDb, 0.5f)
        assertEquals(-60f, s.snapshot().rightDb, 0.5f)
        assertEquals("峰值最终同样回落到 -60", -60f, s.snapshot().peakLeftDb, 0.01f)
    }

    @Test
    fun clippedHolds1000msAndDrivesTargetToFullScale() {
        val s = AudioMeterSmoother()
        val clipped = AudioLevels(
            leftRmsDb = -30f, rightRmsDb = -30f, leftPeakDb = -30f, rightPeakDb = -30f,
            leftClipped = true, rightClipped = false, timestampMs = 1000L,
        )
        val out = s.feed(clipped, 1000L)
        assertNotNull(out)
        assertTrue(out!!.clippedLeft)
        assertFalse(out.clippedRight)

        // 不再 clipped 的新样本不取消保持（保持到 last clipped + 1000ms）
        s.feed(AudioLevels(leftRmsDb = -60f, rightRmsDb = -60f, leftPeakDb = -60f, rightPeakDb = -60f, timestampMs = 1500L), 1500L)
        s.tick(1999L)
        assertTrue(s.snapshot().clippedLeft)
        s.tick(2000L)
        assertFalse(s.snapshot().clippedLeft)

        // clipped 通道目标按 0 dBFS（峰值 0）；未 clipped 通道保持自身电平
        val s2 = AudioMeterSmoother()
        var t = 1000L
        s2.feed(clipped.copy(timestampMs = t), t)
        for (i in 0 until 200) {
            t += 10L
            s2.feed(clipped.copy(timestampMs = t), t)
        }
        assertEquals(0f, s2.snapshot().leftDb, 0.25f)
        assertEquals(0f, s2.snapshot().peakLeftDb, 0.01f)
        assertEquals(-30f, s2.snapshot().rightDb, 0.3f)
    }

    @Test
    fun resetAndSnapshotReturnFloorState() {
        val s = AudioMeterSmoother()
        val initial = s.snapshot()
        assertEquals(-60f, initial.leftDb, 0f)
        assertEquals(-60f, initial.rightDb, 0f)
        assertEquals(-60f, initial.peakLeftDb, 0f)
        assertEquals(-60f, initial.peakRightDb, 0f)
        assertFalse(initial.clippedLeft)
        assertFalse(initial.clippedRight)

        val lvl = AudioLevels(
            leftRmsDb = 0f, rightRmsDb = 0f, leftPeakDb = 0f, rightPeakDb = 0f,
            leftClipped = true, rightClipped = true, timestampMs = 1000L,
        )
        s.feed(lvl, 1000L)
        assertTrue(s.snapshot().leftDb > -59.5f)
        assertTrue(s.snapshot().clippedLeft)

        s.reset()
        val after = s.snapshot()
        assertEquals(-60f, after.leftDb, 0f)
        assertEquals(-60f, after.rightDb, 0f)
        assertEquals(-60f, after.peakLeftDb, 0f)
        assertEquals(-60f, after.peakRightDb, 0f)
        assertFalse(after.clippedLeft)
        assertFalse(after.clippedRight)
        assertNull("reset 后无变化 tick 不输出", s.tick(2000L))
    }

    @Test
    fun identicalValuesDoNotRepeatOutput() {
        // 初始静音电平与初始状态相同 → 不输出
        val s = AudioMeterSmoother()
        assertNull(s.feed(AudioLevels(), 1000L))
        assertNull(s.feed(AudioLevels(), 1066L))
        assertNull(s.tick(1100L))

        // 稳定在目标电平后，重复相同值不再输出（避免无效 invalidate）
        val lvl = AudioLevels(leftRmsDb = -20f, rightRmsDb = -20f, leftPeakDb = -10f, rightPeakDb = -10f, timestampMs = 1000L)
        assertNotNull(s.feed(lvl, 1000L))
        var ts = 1000L
        var nullCount = 0
        for (i in 0 until 60) {
            ts += 100L
            val out = s.feed(lvl.copy(timestampMs = ts), ts)
            if (out == null) nullCount++
        }
        assertTrue("收敛后重复相同值应大量返回 null（nullCount=$nullCount）", nullCount > 40)
    }
}
