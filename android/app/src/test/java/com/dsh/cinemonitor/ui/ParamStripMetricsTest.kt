package com.dsh.cinemonitor.ui

import kotlin.math.roundToInt

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 参数条宿主几何契约测试。
 *
 * 只验证布局不变量，不绑定某一台设备的像素坐标；完整宽高/比例/密度矩阵见
 * [AdaptiveLayoutTest]。Rect 仅读取公共字段，可在普通 JVM 单测运行。
 */
class ParamStripMetricsTest {

    private fun requireValidLayout(
        requestedW: Int,
        requestedH: Int,
        m: ViewportMetrics,
        railExpanded: Boolean,
        sourceAspect: Float,
    ) {
        val w = requestedW.coerceAtLeast(0)
        val h = requestedH.coerceAtLeast(0)

        assertTrue("topBarH must be non-negative", m.topBarH >= 0)
        assertTrue("telemetryH must be non-negative", m.telemetryH >= 0)
        assertTrue("paramRowY must be non-negative", m.paramRowY >= 0)
        assertTrue("paramRowH must be non-negative", m.paramRowH >= 0)
        assertTrue("bottomBarH must be non-negative", m.bottomBarH >= 0)
        assertTrue("midY must be non-negative", m.midY >= 0)
        assertTrue("midH must be non-negative", m.midH >= 0)
        assertTrue("railW must be non-negative", m.railW >= 0)
        assertTrue("dockWidth must be non-negative", m.dockWidth >= 0)
        assertTrue("top/parameter row must stay inside top bar", m.paramRowY + m.paramRowH <= m.topBarH)
        assertTrue("telemetry must stay inside top bar", m.telemetryH <= m.topBarH)
        assertEquals("top, middle and bottom regions must partition the height", h, m.midY + m.midH + m.bottomBarH)

        val r = m.vpRect
        assertTrue("viewport left must be inside screen", r.left >= 0)
        assertTrue("viewport top must be below top bar", r.top >= m.midY)
        assertTrue("viewport right must be inside screen", r.right <= w)
        assertTrue("viewport bottom must stay above bottom bar", r.bottom <= m.midY + m.midH)
        assertTrue("viewport must not cross top/bottom bars", r.top >= m.topBarH && r.bottom <= h - m.bottomBarH)

        if (m.sideDock) {
            assertEquals("side-dock mode must not reserve a bottom bar", 0, m.bottomBarH)
            assertTrue("side dock must fit inside the screen", m.dockWidth <= w)
            assertTrue("viewport must not overlap right-side dock", r.right <= w - m.dockWidth)
        }

        if (railExpanded && m.railW > 0 && m.railW <= w) {
            val railRight = if (m.sideDock) w - m.dockWidth else w
            val railLeft = railRight - m.railW
            assertTrue("rail must stay beside the dock", railLeft >= 0)
            assertFalse("viewport must not overlap expanded rail", r.right > railLeft)
        }

        val vpW = r.right - r.left
        val vpH = r.bottom - r.top
        if (w >= 320 && h >= 240 && vpW > 0 && vpH > 0) {
            val actualAspect = vpW.toDouble() / vpH.toDouble()
            val tolerance = 0.03 + 3.0 / vpW + 3.0 * sourceAspect / vpH
            assertEquals(
                "viewport must preserve source aspect within pixel-rounding tolerance",
                sourceAspect.toDouble(),
                actualAspect,
                tolerance,
            )
        }
    }

    @Test
    fun metricFieldsAndVerticalPartitionRemainStable() {
        val samples = listOf(
            Sample(2000, 1200, 2f, false, 16f / 9f),
            Sample(2000, 1200, 2f, true, 16f / 9f),
            Sample(2400, 1080, 2.75f, true, 20f / 9f),
            Sample(1080, 2400, 2.75f, true, 16f / 9f),
            Sample(1600, 1200, 2f, true, 4f / 3f),
        )
        samples.forEach { s ->
            val m = LegacyChrome.compute(s.w, s.h, s.density, railExpanded = s.expanded, sourceAspect = s.aspect)
            requireValidLayout(s.w, s.h, m, s.expanded, s.aspect)
            assertTrue("regular screens must produce a visible middle region", m.midH > 0)
            assertTrue("regular screens must produce a visible viewport", m.vpRect.right > m.vpRect.left && m.vpRect.bottom > m.vpRect.top)
        }
    }

    @Test
    fun shortTierBoundaryUsesHeightInDp() {
        for (density in listOf(1.5f, 2f, 2.75f, 3f)) {
            val exact = (640f * density).toInt()
            val below = (640f * density - 1f).toInt()
            val lower = LegacyChrome.compute(2000, below, density, railExpanded = false)
            val edge = LegacyChrome.compute(2000, exact, density, railExpanded = false)
            assertTrue("below 640dp must be short tier at density=$density", lower.shortTier)
            assertFalse("640dp itself must be normal tier at density=$density", edge.shortTier)
        }
    }

    @Test
    fun expandedRailIsPlacedInFreeSpaceBesideDockOrEdge() {
        val samples = listOf(
            Sample(2560, 1600, 2f, true, 4f / 3f),
            Sample(2400, 1080, 2.75f, true, 20f / 9f),
            Sample(1600, 1200, 2f, true, 16f / 9f),
            Sample(1080, 2400, 2.75f, true, 16f / 9f),
        )
        samples.forEach { s ->
            val m = LegacyChrome.compute(s.w, s.h, s.density, railExpanded = true, sourceAspect = s.aspect)
            requireValidLayout(s.w, s.h, m, true, s.aspect)
            assertTrue("expanded rail must have positive width", m.railW > 0)
            if (m.sideDock) {
                assertTrue("rail and dock together must fit in screen", m.dockWidth + m.railW <= s.w)
            }
        }
    }

    @Test
    fun sideDockModeExercisesZeroBottomBarAndAvoidsDock() {
        val landscape = listOf(
            Sample(2560, 1600, 2f, true, 16f / 9f),
            Sample(2400, 1080, 2.75f, true, 20f / 9f),
            Sample(1280, 720, 1f, true, 16f / 9f),
        )
        var sawSideDock = false
        landscape.forEach { s ->
            val m = LegacyChrome.compute(s.w, s.h, s.density, railExpanded = s.expanded, sourceAspect = s.aspect)
            requireValidLayout(s.w, s.h, m, s.expanded, s.aspect)
            if (m.sideDock) {
                sawSideDock = true
                assertEquals(0, m.bottomBarH)
                assertTrue("side dock must have positive width", m.dockWidth > 0)
                assertTrue("viewport must end before dock", m.vpRect.right <= s.w - m.dockWidth)
            }
        }
        assertTrue("landscape matrix must exercise side-dock layout", sawSideDock)
    }

    @Test
    fun defaultSourceAspectIsSixteenByNine() {
        val implicit = LegacyChrome.compute(2400, 1080, 2.75f, railExpanded = true)
        val explicit = LegacyChrome.compute(2400, 1080, 2.75f, railExpanded = true, sourceAspect = 16f / 9f)
        assertEquals(explicit.topBarH, implicit.topBarH)
        assertEquals(explicit.telemetryH, implicit.telemetryH)
        assertEquals(explicit.paramRowY, implicit.paramRowY)
        assertEquals(explicit.paramRowH, implicit.paramRowH)
        assertEquals(explicit.bottomBarH, implicit.bottomBarH)
        assertEquals(explicit.midY, implicit.midY)
        assertEquals(explicit.midH, implicit.midH)
        assertEquals(explicit.shortTier, implicit.shortTier)
        assertEquals(explicit.compactRail, implicit.compactRail)
        assertEquals(explicit.sideDock, implicit.sideDock)
        assertEquals(explicit.dockWidth, implicit.dockWidth)
        assertEquals(explicit.railW, implicit.railW)
        assertEquals(explicit.viewportShiftedByRail, implicit.viewportShiftedByRail)
        assertEquals(explicit.vpRect.left, implicit.vpRect.left)
        assertEquals(explicit.vpRect.top, implicit.vpRect.top)
        assertEquals(explicit.vpRect.right, implicit.vpRect.right)
        assertEquals(explicit.vpRect.bottom, implicit.vpRect.bottom)
    }

    @Test
    fun sourceAspectControlsViewportShapeWithoutEscapingAvailableRegion() {
        val aspects = listOf(4f / 3f, 3f / 2f, 16f / 10f, 16f / 9f, 18f / 9f, 19.5f / 9f, 20f / 9f, 21f / 9f)
        aspects.forEach { aspect ->
            for (expanded in listOf(false, true)) {
                val m = LegacyChrome.compute(2560, 1440, 2f, railExpanded = expanded, sourceAspect = aspect)
                requireValidLayout(2560, 1440, m, expanded, aspect)
                val actual = (m.vpRect.right - m.vpRect.left).toDouble() / (m.vpRect.bottom - m.vpRect.top).toDouble()
                assertTrue("aspect=$aspect expanded=$expanded actual=$actual", abs(actual - aspect) < 0.035)
            }
        }
    }

    @Test
    fun invalidOrTinyDimensionsNeverProduceOutOfBoundsViewport() {
        val sizes = listOf(
            0 to 0, 1 to 1, 2 to 2, 16 to 9, 319 to 239, 321 to 241,
            -100 to 720, 1280 to -1, 4097 to 2303,
        )
        sizes.forEach { (w, h) ->
            for (expanded in listOf(false, true)) {
                val m = LegacyChrome.compute(w, h, 2f, railExpanded = expanded, sourceAspect = 4f / 3f)
                requireValidLayout(w, h, m, expanded, 4f / 3f)
            }
        }
    }

    private data class Sample(val w: Int, val h: Int, val density: Float, val expanded: Boolean, val aspect: Float)
}

// Previous fixed strips and side dock, retained for historical layout tests only.
internal object LegacyChrome {
    const val TOP_BAR_NORMAL_H = 124f
    const val TELEMETRY_NORMAL_H = 48f
    const val PARAM_ROW_NORMAL_Y = 48f
    const val PARAM_ROW_NORMAL_H = 76f
    const val TOP_BAR_SHORT_H = 110f
    const val TELEMETRY_SHORT_H = 48f
    const val PARAM_ROW_SHORT_Y = 48f
    const val PARAM_ROW_SHORT_H = 62f
    const val BOTTOM_BAR_NORMAL_H = 84f
    const val BOTTOM_BAR_SHORT_H = 66f
    const val SHORT_TIER_HEIGHT_THRESHOLD_DP = 640f

    const val COMPACT_RAIL_MIN_MID_H_DP = 468f
    const val RAIL_FULL_W_DP = 88f
    const val RAIL_COMPACT_MAX_W_DP = 128f
    const val RAIL_COMPACT_MIN_W_DP = 108f
    const val RAIL_GAP_DP = 8f

    const val STACK_WIDTH = 660f
    const val READOUT_H = 46f
    const val MIN_TARGET = 48f
    const val GRID_GAP = 4f
    const val EDGE = 6f
    fun columns(heightDp: Float) = when {
        heightDp >= 368f -> 2
        heightDp >= 266f -> 3
        else -> 4
    }
    fun compute(Wpx: Int, Hpx: Int, density: Float, railExpanded: Boolean,
                sourceAspect: Float = 16f / 9f): ViewportMetrics {
        val d = density.takeIf { it.isFinite() && it > 0f } ?: 1f
        fun px(v: Float) = (v * d).roundToInt()
        val w = Wpx.coerceAtLeast(0)
        val h = Hpx.coerceAtLeast(0)
        val width = w / d
        val height = h / d
        val aspect = sourceAspect.takeIf { it.isFinite() && it > 0f } ?: (16f / 9f)
        val short = height < SHORT_TIER_HEIGHT_THRESHOLD_DP
        val telemetry = px(TELEMETRY_NORMAL_H).coerceAtMost(h)
        val stacked = width < STACK_WIDTH && height >= 425f
        val paramY = (telemetry + if (stacked) px(READOUT_H) else 0).coerceAtMost(h)
        val top = (paramY + px(if (short) PARAM_ROW_SHORT_H else PARAM_ROW_NORMAL_H)).coerceAtMost(h)
        val space = h - top
        val rowHeight = when {
            width < STACK_WIDTH && height < 425f -> BOTTOM_BAR_SHORT_H
            width < 426f -> 174f
            width < STACK_WIDTH -> 120f
            short -> BOTTOM_BAR_SHORT_H
            else -> BOTTOM_BAR_NORMAL_H
        }
        val row = kotlin.math.min(px(rowHeight), (space * .72f).roundToInt())
        val cols = columns(space / d)
        val minDock = px(cols * (MIN_TARGET + GRID_GAP) + 8f)
        val maxDock = px(cols * 68f + 8f)
        val compact = short || space - row < px(COMPACT_RAIL_MIN_MID_H_DP)
        val rail = kotlin.math.min(px(if (compact) RAIL_COMPACT_MIN_W_DP else RAIL_FULL_W_DP), w / 3)
        val usable = w - if (railExpanded) rail else 0
        fun fitWidth(limit: Int, availableH: Int) = kotlin.math.min(limit.coerceAtLeast(0).toFloat(), availableH * aspect)
        // Choose the dock before reserving the folding rail. Otherwise a second tap
        // on the rail toggle may hit REC after the controls change edges.
        val base = fitWidth(w, space - row)
        val side = fitWidth(w - minDock, space)
        val useSide = space >= px(210f) && w >= minDock + px(216f) && usable >= minDock + px(96f) &&
            (side > base * 1.035f || (space < px(230f) && side >= base))
        // Ten fixed targets in one column, with meter and record hosted in the
        // status row. Decide using both rail states so REC never swaps with the toggle.
        val slimRail = (w - px(60f) - (space * aspect).roundToInt())
            .coerceIn(px(80f), px(RAIL_FULL_W_DP))
        // Spend up to four dp of horizontal padding to preserve the last scanline.
        val slimDock = (w - slimRail - (px(480f) * aspect).roundToInt()).coerceIn(px(56f), px(60f))
        val singleFit = fitWidth(w - slimDock - slimRail, space)
        val doubleFit = fitWidth(w - minDock - rail, space)
        if (width >= 880 && space >= px(480f) &&
            singleFit > maxOf(doubleFit, fitWidth(w - slimRail, space - row)) * 1.025f &&
            fitWidth(w - slimDock, space) >= base) {
            val reserve = if (railExpanded) slimRail else 0
            val available = w - slimDock - reserve
            // Resolve both states from the expanded fit. A different top height
            // would move every button and remeasure the strip on each reversal.
            val expandedH = (singleFit / aspect).roundToInt()
            val extra = (space - expandedH).coerceIn(0, kotlin.math.min(px(14f),space-px(480f)))
            val head = top + extra
            val pw = fitWidth(available, h - head).roundToInt()
            val ph = kotlin.math.min(h - head, (pw / aspect).roundToInt())
            val ox = minOf((w - slimDock - pw)/2, available-pw)
            val oy = head + (h-head-ph)/2
            val frame = android.graphics.Rect().apply { left=ox; this.top=oy; right=ox+pw; bottom=oy+ph }
            return ViewportMetrics(head, telemetry, paramY, head-paramY, 0, head, h-head,
                short, true, slimRail, reserve>0, frame, true, slimDock, singleColumn=true)
        }
        val dock = if (useSide) (w - space * aspect).roundToInt().coerceIn(minDock, maxDock) else 0
        val bottom = if (useSide) 0 else row
        val midH = space - bottom
        val fullHeight = (w / aspect).roundToInt()
        val surplus = midH - fullHeight
        if (railExpanded && !useSide && width >= 420 && fullHeight > 0 && surplus >= px(164f)) {
            val tray = kotlin.math.min(surplus, px(216f))
            val remaining = surplus - tray
            val origin = top + if (remaining >= px(144f)) kotlin.math.min(remaining / 2, remaining - px(144f)) else remaining / 2
            val rect = android.graphics.Rect().apply { left = 0; this.top = origin; right = w; this.bottom = origin + fullHeight }
            return ViewportMetrics(top, telemetry, paramY, top - paramY, bottom, top, midH,
                short, false, 0, false, rect, false, 0, tray)
        }
        val pictureW = fitWidth(usable - dock, midH)
        val pw = pictureW.roundToInt()
        val ph = kotlin.math.min(midH, (pictureW / aspect).roundToInt())
        val center = (w - dock - pw) / 2
        val x = kotlin.math.min(center, usable - dock - pw)
        val y = top + (midH - ph) / 2
        val rect = android.graphics.Rect().apply { left = x; this.top = y; right = x + pw; this.bottom = y + ph }
        // Use only real fit margins, keeping camera framing and scope coordinates intact.
        val gap = midH - ph
        if (width >= STACK_WIDTH && ph > 0 && gap in 1..px(if (useSide) 12f else 64f) && (!useSide || columns(ph / d) == cols)) {
            val growth = gap // Extend only the top surface. Keep the bottom targets stationary.
            rect.top = top + growth
            rect.bottom = rect.top + ph
            return ViewportMetrics(top + growth, telemetry, paramY, top + growth - paramY,
                bottom + gap - growth, top + growth, ph, short, compact, rail, x != center, rect, useSide, dock)
        }
        return ViewportMetrics(top, telemetry, paramY, top - paramY, bottom, top, midH,
            short, compact, rail, x != center, rect, useSide, dock)
    }
}
