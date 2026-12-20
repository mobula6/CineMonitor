package com.dsh.cinemonitor.ui

import com.dsh.cinemonitor.protocol.CameraLens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 右轨纵向布局纯逻辑测试（契约 §2.4 / P1-12 验证数值）。
 * 公式：compact rulerStart=36、非 compact=147；bottomFixed=105(有 stops)/81(无 stops)；avail=midH-rulerStart-bottomFixed-4。
 */
class RailLayoutTest {
    @Test fun mainMarkerUsesAvailableRearLensAndCalibratedMagnification() {
        val main = CameraLens(cameraId="rear",lensType=5,opticalZoomFactor=1.2f)
        val others = listOf(main.copy(cameraId="wide", lensType=1),main.copy(cameraId="LensAuto"),
            main.copy(cameraId="front",lensType=4),main.copy(cameraId="off",isUnavailable=true))
        assertEquals(null,resolveMainLensStop(others,null,false))
        assertEquals(null,resolveMainLensStop(others+main,"front",true))
        assertEquals(1.2f,resolveMainLensStop(others+main,"wide",false))
        assertEquals(1.4f,resolveMainLensStop(others+main+main.copy(cameraId="rear2",opticalZoomFactor=1.4f),"rear2",false))
    }

    @Test fun balancedRulersAcrossSizes() {
        for (d in listOf(1f,1.5f,2f,2.625f)) for (h in 180..760) {
            val height = (h*d).roundToInt()
            val m = CameraRailMetrics.fit(height,d)
            assertEquals(m.content, 2*m.pad+m.readout+m.key+m.ruler+m.focus+3*m.gap)
            assertTrue(m.ruler >= (64*d).toInt() && m.focus-m.ruler in 0..1)
            assertEquals((44*d).roundToInt(),m.key)
            assertTrue(m.content >= height)
            if (h>=224) assertEquals(height,m.content)
        }
        assertEquals(146, CameraRailMetrics.fit(402,1f).ruler)
    }

    @Test
    fun compact_424_stops() {
        val l = RailLayoutMath.compute(424, 1000, hasStops = true, isFront = false, compactRail = true)
        assertEquals(106, l.rulerH)
        assertEquals(173, l.focusWheelH)
        assertFalse(l.scrollFallback)
        assertTrue(l.compact)
        assertEquals(106 + 173, l.rulerH + l.focusWheelH)
    }

    @Test
    fun compact_424_noStops() {
        val l = RailLayoutMath.compute(424, 1000, hasStops = false, isFront = false, compactRail = true)
        assertEquals(115, l.rulerH)
        assertEquals(188, l.focusWheelH)
        assertFalse(l.scrollFallback)
    }

    @Test
    fun compact_432_stops() {
        val l = RailLayoutMath.compute(432, 1000, hasStops = true, isFront = false, compactRail = true)
        assertEquals(109, l.rulerH)
        assertEquals(178, l.focusWheelH)
        assertFalse(l.scrollFallback)
    }

    @Test
    fun standard_468_stops_minClamp() {
        val l = RailLayoutMath.compute(468, 1000, hasStops = true, isFront = false, compactRail = false)
        assertEquals(72, l.rulerH)
        assertEquals(140, l.focusWheelH)
        assertFalse(l.scrollFallback)
        assertEquals(147, l.rulerTop)
    }

    @Test
    fun standard_492_stops() {
        val l = RailLayoutMath.compute(492, 1000, hasStops = true, isFront = false, compactRail = false)
        assertEquals(90, l.rulerH)
        assertEquals(146, l.focusWheelH)
        assertFalse(l.scrollFallback)
    }

    @Test
    fun standard_600_stops_cap() {
        val l = RailLayoutMath.compute(600, 1000, hasStops = true, isFront = false, compactRail = false)
        assertEquals(154, l.rulerH)
        assertEquals(190, l.focusWheelH)
        assertFalse(l.scrollFallback)
    }

    @Test
    fun tiny_344_compact_scrollFallback() {
        val l = RailLayoutMath.compute(344, 1000, hasStops = true, isFront = false, compactRail = true)
        assertTrue(l.scrollFallback)
        assertEquals(72, l.rulerH)
        assertEquals(140, l.focusWheelH)
        assertTrue(l.contentHeightDp > 344)
    }

    @Test
    fun compact_width_115_gives_inner_at_least_90() {
        val l = RailLayoutMath.compute(424, 115, hasStops = true, isFront = false, compactRail = true)
        assertEquals(93, l.focusWheelWidth)
        assertEquals(93, l.rulerWidth)
        assertTrue(l.focusWheelWidth >= 90)
        assertTrue(l.rulerWidth >= 90)
        assertEquals(97, l.innerWidth)
    }

    @Test
    fun full_width_88_keeps_legacy_inner_width() {
        val l = RailLayoutMath.compute(600, 88, hasStops = true, isFront = false, compactRail = false)
        assertEquals(70, l.innerWidth)
        assertEquals(66, l.focusWheelWidth)
        assertEquals(66, l.rulerWidth)
    }

    @Test
    fun bounds_hold_for_all_reasonable_heights() {
        for (mid in 300..800 step 4) {
            for (compact in booleanArrayOf(true, false)) {
                for (stops in booleanArrayOf(true, false)) {
                    val l = RailLayoutMath.compute(mid, 115, stops, isFront = false, compactRail = compact)
                    assertTrue("ruler ${l.rulerH} at mid=$mid compact=$compact stops=$stops", l.rulerH in 72..160)
                    assertTrue("wheel ${l.focusWheelH} at mid=$mid compact=$compact stops=$stops", l.focusWheelH in 140..190)
                    val avail = mid - (if (compact) 36 else 147) - (if (stops) 105 else 81) - 4
                    assertEquals(avail < 212, l.scrollFallback)
                    if (!l.scrollFallback) {
                        // 0.38:0.62 目标：未触上下限时 rulerH 取 round(avail*0.38)，wheelH = avail - rulerH
                        val r0 = Math.round(avail * 0.38f).coerceIn(72, 160)
                        val w0 = avail - r0
                        if (w0 in 140..190 && r0 in 73..160) {
                            assertEquals(r0, l.rulerH)
                            assertEquals(w0, l.focusWheelH)
                            assertEquals(avail, l.rulerH + l.focusWheelH)
                        }
                    }
                }
            }
        }
    }

    @Test
    fun front_camera_hides_stops() {
        val l = RailLayoutMath.compute(424, 115, hasStops = true, isFront = true, compactRail = true)
        assertEquals(0, l.quickStopsH)
        assertEquals(115, l.rulerH)
        assertEquals(188, l.focusWheelH)
    }
}

// Previous capped layout, kept only for comparisons.
data class RailLayout(
    val compact: Boolean,
    val rulerTop: Int,
    val rulerH: Int,
    val focusWheelH: Int,
    val quickStopsH: Int,
    val scrollFallback: Boolean,
    val rulerWidth: Int,
    val focusWheelWidth: Int,
    val innerWidth: Int,
    val contentHeightDp: Int,
)

object RailLayoutMath {
    const val PAD_DP = 9
    const val GAP_DP = 4
    const val RULER_MIN_DP = 72
    const val RULER_MAX_DP = 160
    const val WHEEL_MIN_DP = 140
    const val WHEEL_MAX_DP = 190
    const val RULER_TARGET_FRAC = 0.38f
    const val TOP_COMPACT_DP = 36
    const val TOP_FULL_DP = 147
    const val COMPACT_TOP_VALUE_Y_DP = 4
    const val COMPACT_TOP_VALUE_H_DP = 16
    const val COMPACT_TOP_BADGE_Y_DP = 20
    const val COMPACT_TOP_BADGE_H_DP = 12
    const val FULL_CLEAN_Y_DP = 8
    const val FULL_CLEAN_H_DP = 24
    const val FULL_REC_Y_DP = 36
    const val FULL_REC_SIZE_DP = 50
    const val FULL_FRONTRear_Y_DP = 90
    const val FULL_FRONTRear_H_DP = 24
    const val FULL_VALUE_Y_DP = 117
    const val FULL_VALUE_H_DP = 16
    const val FULL_BADGE_Y_DP = 133
    const val FULL_BADGE_H_DP = 12
    const val STOPS_H_DP = 20
    const val STOPS_GAP_DP = 4
    const val FOCUS_HEADER_H_DP = 11
    const val AFMF_H_DP = 22
    const val FOCUS_VALUE_H_DP = 12
    const val WHEEL_GAP_DP = 4
    const val FINE_H_DP = 22
    const val GUARD_DP = 6
    const val BOTTOM_SAFE_PAD_DP = 9

    /**
     * @param midHdp 轨道可用高度（dp）
     * @param widthDp 轨道宽（dp）
     * @param hasStops 是否存在光学变焦点快切（前摄或单点时为 false）
     * @param isFront 是否前摄（前摄不显示 quickStops）
     * @param compactRail 是否紧凑轨
     */
    fun compute(midHdp: Int, widthDp: Int, hasStops: Boolean, isFront: Boolean, compactRail: Boolean): RailLayout {
        val h = max(0, midHdp)
        val w = max(0, widthDp)
        val stops = hasStops && !isFront
        val pad = PAD_DP
        val innerW = max(0, w - pad * 2)
        // 紧凑轨：wheel/ruler 宽 = widthDp - 2*pad - 4 ≥ 90dp；完整轨沿用既有内宽（88dp → 66dp）。
        val itemW = if (compactRail) max(0, w - 2 * pad - 4) else max(0, innerW - 4)
        val rulerTop = if (compactRail) TOP_COMPACT_DP else TOP_FULL_DP
        val bottomFixed = WHEEL_GAP_DP + (if (stops) STOPS_H_DP + STOPS_GAP_DP else 0) +
            FOCUS_HEADER_H_DP + AFMF_H_DP + FOCUS_VALUE_H_DP + WHEEL_GAP_DP + FINE_H_DP + GUARD_DP
        val avail = h - rulerTop - bottomFixed - GAP_DP
        var rulerH: Int
        var wheelH: Int
        var fallback = false
        if (avail >= RULER_MIN_DP + WHEEL_MIN_DP) {
            val r0 = (avail * RULER_TARGET_FRAC).roundToInt().coerceIn(RULER_MIN_DP, RULER_MAX_DP)
            val w0 = avail - r0
            when {
                w0 > WHEEL_MAX_DP -> {
                    wheelH = WHEEL_MAX_DP
                    rulerH = min(RULER_MAX_DP, avail - WHEEL_MAX_DP)
                }
                w0 < WHEEL_MIN_DP -> {
                    wheelH = WHEEL_MIN_DP
                    rulerH = min(RULER_MAX_DP, avail - WHEEL_MIN_DP)
                }
                else -> {
                    rulerH = r0
                    wheelH = w0
                }
            }
        } else {
            rulerH = RULER_MIN_DP
            wheelH = WHEEL_MIN_DP
            fallback = true
        }
        rulerH = rulerH.coerceIn(RULER_MIN_DP, RULER_MAX_DP)
        wheelH = wheelH.coerceIn(WHEEL_MIN_DP, WHEEL_MAX_DP)
        val contentH = rulerTop + rulerH + WHEEL_GAP_DP + (if (stops) STOPS_H_DP + STOPS_GAP_DP else 0) +
            FOCUS_HEADER_H_DP + AFMF_H_DP + FOCUS_VALUE_H_DP + WHEEL_GAP_DP + wheelH + GUARD_DP + FINE_H_DP + BOTTOM_SAFE_PAD_DP
        return RailLayout(
            compact = compactRail,
            rulerTop = rulerTop,
            rulerH = rulerH,
            focusWheelH = wheelH,
            quickStopsH = if (stops) STOPS_H_DP else 0,
            scrollFallback = fallback,
            rulerWidth = itemW,
            focusWheelWidth = itemW,
            innerWidth = innerW,
            contentHeightDp = contentH,
        )
    }
}
