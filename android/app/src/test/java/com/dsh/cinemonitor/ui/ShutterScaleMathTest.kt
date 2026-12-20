package com.dsh.cinemonitor.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** 快门连续标尺映射测试（契约 P1-7）：角度 11.25–360 步进 0.5°；速度 1..8000 对数连续。 */
class ShutterScaleMathTest {

    @Test
    fun angleBoundsAndStep() {
        assertEquals(11.25, ShutterScaleMath.quantizeAngle(0.0, 11.25, 360.0), 1e-9)
        assertEquals(11.25, ShutterScaleMath.quantizeAngle(11.25, 11.25, 360.0), 1e-9)
        assertEquals(180.0, ShutterScaleMath.quantizeAngle(180.2, 11.25, 360.0), 1e-9)
        assertEquals(360.0, ShutterScaleMath.quantizeAngle(999.0, 11.25, 360.0), 1e-9)
        // 步进 0.5
        for (a in listOf(11.5, 45.0, 90.0, 144.0, 172.8, 270.0)) {
            val q = ShutterScaleMath.quantizeAngle(a, 11.25, 360.0)
            assertTrue("quantized $a -> $q", abs(q * 2.0 - Math.round(q * 2.0)) < 1e-9)
        }
        // 1 位小数显示
        assertEquals("11.3°", ShutterScaleMath.formatAngle(11.25))
        assertEquals("45.0°", ShutterScaleMath.formatAngle(45.0))
        assertEquals("180.0°", ShutterScaleMath.formatAngle(180.0))
        assertEquals("360.0°", ShutterScaleMath.formatAngle(360.0))
    }

    @Test
    fun angleFeasibleClamp() {
        assertEquals(90.0, ShutterScaleMath.quantizeAngle(45.0, 90.0, 180.0), 1e-9)
        assertEquals(180.0, ShutterScaleMath.quantizeAngle(270.0, 90.0, 180.0), 1e-9)
        assertEquals(135.0, ShutterScaleMath.quantizeAngle(134.8, 90.0, 180.0), 1e-9)
    }

    @Test
    fun speedLogMappingRoundTrip() {
        assertEquals(0.0, ShutterScaleMath.denNorm(1.0, 1.0, 8000.0), 1e-9)
        assertEquals(1.0, ShutterScaleMath.denNorm(8000.0, 1.0, 8000.0), 1e-9)
        assertEquals(0.5, ShutterScaleMath.denNorm(Math.sqrt(8000.0), 1.0, 8000.0), 1e-6)
        for (den in listOf(1.0, 2.0, 4.0, 15.0, 24.0, 48.0, 60.0, 250.0, 1000.0, 8000.0)) {
            val t = ShutterScaleMath.denNorm(den, 1.0, 8000.0)
            val back = ShutterScaleMath.denForNorm(t, 1.0, 8000.0)
            assertEquals(den, back, den * 1e-4)
        }
        assertEquals(1.0, ShutterScaleMath.denForNorm(0.0, 1.0, 8000.0), 1e-9)
        assertEquals(8000.0, ShutterScaleMath.denForNorm(1.0, 1.0, 8000.0), 1e-6)
        // 对数单调：中点几何平均
        val mid = ShutterScaleMath.denForNorm(0.5, 24.0, 8000.0)
        assertEquals(Math.sqrt(24.0 * 8000.0), mid, 1e-4)
        // 实时显示 1/x（提交取 round）
        assertEquals("1/1", ShutterScaleMath.formatDen(1.0))
        assertEquals("1/250", ShutterScaleMath.formatDen(249.6))
        assertEquals("1/8000", ShutterScaleMath.formatDen(7999.7))
        // clamp
        assertEquals(1.0, ShutterScaleMath.clampDen(0.1, 1.0, 8000.0), 1e-9)
        assertEquals(8000.0, ShutterScaleMath.clampDen(99999.0, 1.0, 8000.0), 1e-9)
    }

    @Test
    fun speedTicksCoverContractList() {
        val expected = listOf(1, 2, 4, 8, 15, 24, 30, 48, 50, 60, 100, 120, 250, 500, 1000, 2000, 4000, 8000)
        assertEquals(expected, ShutterScaleMath.SPEED_TICKS.toList())
    }
}
