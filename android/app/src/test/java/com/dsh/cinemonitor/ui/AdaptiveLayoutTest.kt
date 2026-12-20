package com.dsh.cinemonitor.ui

import kotlin.math.abs
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 独立布局回归矩阵：横竖屏、常见屏比、源比例、密度、临界尺寸与特殊尺寸。
 *
 * 所有断言都从输出字段推导可用区域并检查不相交/不越界，不复刻实现中的像素常量。
 */
class AdaptiveLayoutTest {
    @Test fun floatingControlsRespectPictureAndTouchArea() {
        val windows = listOf(1112 to 834,1000 to 600,900 to 600,960 to 540,800 to 400,
            780 to 360,880 to 396,840 to 360,772 to 480,392 to 850,569 to 419,
            570 to 420,320 to 668,699 to 519,700 to 520,571 to 527)
        for ((x,y) in windows + windows.map { it.second to it.first })
        for (d in listOf(1f,1.5f,2f,2.625f))
        for (a in listOf(16f/9,4f/3,1f,2.39f,9f/16,Float.NaN))
        for (open in listOf(false,true)) {
            val w = (x*d).roundToInt()
            val h = (y*d).roundToInt()
            val m = ParamStripMetrics.preview(w,h,d,open,a)
            val v = m.vpRect
            val ratio = if (a.isNaN()) 16f/9 else a
            assertTrue(v.left>=0 && v.right<=w && v.top>=m.topBarH && v.bottom<=h)
            assertTrue(abs((v.right-v.left)/ratio-(v.bottom-v.top)) <= 1.1f)
            assertTrue(m.bottomBarH>=55*d && m.topBarH>=55*d)
            if (open && m.trayH==0) assertTrue(v.right<=w-m.railW)
            if (m.trayH>0) {
                assertEquals(w,v.right-v.left)
                assertTrue(v.bottom<=h-m.trayH-m.bottomBarH+1)
            }
        }
    }

    @Test fun cameraTrayAndRecordingKeyRemainSeparate() {
        val phone = ParamStripMetrics.preview(784,1700,2f,true)
        assertTrue(phone.trayH>0 && phone.railW==0)
        val tablet = ParamStripMetrics.preview(2000,1200,2f,true)
        assertEquals(1792,tablet.vpRect.right-tablet.vpRect.left)
        assertEquals(1008,tablet.vpRect.bottom-tablet.vpRect.top)
        assertEquals(128,tablet.topBarH)
        assertEquals(192,tablet.vpRect.top)
        assertEquals(1200,tablet.vpRect.bottom)
        assertTrue(tablet.stackedKeys)
        assertEquals(268,tablet.cornerH)
        assertEquals(1200,tablet.topBarH + tablet.midH + tablet.cornerH)
        assertFalse(ParamStripMetrics.preview(1760,792,2f,true).stackedKeys)
        for ((w,h) in listOf(1760 to 792, 2000 to 1200, 1138 to 1830, 784 to 1700)) {
            val open = ParamStripMetrics.preview(w,h,2f,true)
            val folded = ParamStripMetrics.preview(w,h,2f,false)
            assertEquals(open.cornerH,folded.cornerH)
            assertEquals(open.stackedKeys,folded.stackedKeys)
        }
        assertEquals(0,tablet.trayH)
    }

    @Test fun trayUsesExistingGutterWithoutCroppingOrOcclusion() {
        for ((w,h,d) in listOf(Triple(720,1158,1.5f), Triple(1668,2224,2f), Triple(1080,2400,2.4f))) {
            val open = LegacyChrome.compute(w,h,d,true)
            val folded = LegacyChrome.compute(w,h,d,false)
            assertTrue(open.trayH >= 164 * d - 1)
            assertEquals(0, open.railW)
            assertEquals(w, open.vpRect.right - open.vpRect.left)
            assertEquals(folded.vpRect.right - folded.vpRect.left,open.vpRect.right - open.vpRect.left)
            assertTrue(open.vpRect.bottom <= h - open.bottomBarH - open.trayH)
            assertEquals((w*9f/16f).roundToInt(),open.vpRect.bottom - open.vpRect.top)
        }
    }
    @Test fun railReversalPreservesToolTargetsAndCleanFeedFitsTheSource() {
        for ((w,h,d) in listOf(Triple(2000,1200,2f), Triple(1158,720,1.5f))) {
            val folded = LegacyChrome.compute(w,h,d,false)
            val open = LegacyChrome.compute(w,h,d,true)
            assertEquals(folded.singleColumn,open.singleColumn)
            assertEquals(folded.topBarH,open.topBarH)
            assertEquals(folded.dockWidth,open.dockWidth)
            val full = ParamStripMetrics.fullPicture(w,h,16f/9f)
            assertEquals(w,full.right-full.left)
            assertEquals((w*9f/16f).roundToInt(),full.bottom-full.top)
            assertTrue(abs(full.top-(h-full.bottom)) <= 1)
            assertTrue(open.vpRect.right-open.vpRect.left <= folded.vpRect.right-folded.vpRect.left)
            if (open.singleColumn) {
                assertTrue(open.midH >= 480*d)
                assertTrue(open.dockWidth >= 56*d)
                assertTrue(open.vpRect.right-open.vpRect.left >= w*.85)
            }
        }
    }

    @Test fun tabletSeamsAreContinuous() {
        val m = LegacyChrome.compute(2000,1200,2f,true)
        assertEquals(m.topBarH,m.vpRect.top)
        assertEquals(2000-m.dockWidth-m.railW,m.vpRect.right)
        assertEquals(1200-m.bottomBarH,m.vpRect.bottom)
    }


    @Test
    fun openingRailCannotPutRecordAtFormerTogglePosition() {
        for ((w, h) in listOf(2000 to 1200, 1600 to 720, 2048 to 1536)) {
            val base = LegacyChrome.compute(w, h, 2f, false)
            val opened = LegacyChrome.compute(w, h, 2f, true)
            assertEquals(base.sideDock, opened.sideDock)
            assertEquals(base.dockWidth, opened.dockWidth)
            assertEquals(base.bottomBarH, opened.bottomBarH)
        }
    }

    private val sourceAspects = listOf(
        Aspect("4:3", 4f / 3f),
        Aspect("3:2", 3f / 2f),
        Aspect("16:10", 16f / 10f),
        Aspect("16:9", 16f / 9f),
        Aspect("18:9", 18f / 9f),
        Aspect("19.5:9", 19.5f / 9f),
        Aspect("20:9", 20f / 9f),
        Aspect("21:9", 21f / 9f),
    )

    private val screenSizes = listOf(
        Screen("4:3 tablet", 2048, 1536, 2f),
        Screen("3:2 tablet", 3000, 2000, 2.75f),
        Screen("16:10 tablet", 2560, 1600, 2f),
        Screen("16:9 FHD", 1920, 1080, 3f),
        Screen("18:9 phone", 2160, 1080, 2.75f),
        Screen("19.5:9 phone", 2532, 1170, 3f),
        Screen("20:9 phone", 2400, 1080, 2.75f),
        Screen("21:9 phone", 2520, 1080, 2.625f),
        Screen("portrait 16:9", 1080, 1920, 3f),
        Screen("portrait 20:9", 1080, 2400, 2.75f),
        Screen("portrait tablet", 1200, 1600, 2f),
    )

    private val densities = listOf(0.75f, 1f, 1.25f, 1.5f, 2f, 2.625f, 2.75f, 3f, 3.5f)

    @Test
    fun completeDeviceAndSourceAspectMatrixHasNoOverlap() {
        for (screen in screenSizes) {
            for (source in sourceAspects) {
                for (expanded in listOf(false, true)) {
                    val m = LegacyChrome.compute(
                        screen.w, screen.h, screen.density,
                        railExpanded = expanded,
                        sourceAspect = source.ratio,
                    )
                    assertInvariants(screen.w, screen.h, m, expanded, source.ratio)
                    assertTrue("${screen.name} ${source.name}: viewport must be non-empty", m.vpRect.right > m.vpRect.left && m.vpRect.bottom > m.vpRect.top)
                    assertAspectInsideActiveRegion(screen.w, screen.h, m, source.ratio)
                }
            }
        }
    }

    @Test
    fun landscapeBottomBarAndSideDockBothRespectViewportExclusion() {
        val landscape = screenSizes.filter { it.w >= it.h }
        var sideDockCount = 0
        landscape.forEach { screen ->
            val m = LegacyChrome.compute(screen.w, screen.h, screen.density, railExpanded = true, sourceAspect = 16f / 9f)
            assertInvariants(screen.w, screen.h, m, true, 16f / 9f)
            if (m.sideDock) {
                sideDockCount++
                assertEquals("${screen.name}: side dock removes bottom bar", 0, m.bottomBarH)
                assertTrue("${screen.name}: viewport ends before dock", m.vpRect.right <= screen.w - m.dockWidth)
                assertEquals("${screen.name}: middle fills remaining height", screen.h - m.topBarH, m.midH)
            } else {
                assertTrue("${screen.name}: bottom layout keeps a bottom bar", m.bottomBarH > 0)
                assertTrue("${screen.name}: viewport ends above bottom bar", m.vpRect.bottom <= screen.h - m.bottomBarH)
            }
        }
        assertTrue("at least one landscape size must select side dock", sideDockCount > 0)
    }

    @Test
    fun portraitAndLandscapeOfSamePixelsBothStayInBounds() {
        val pairs = listOf(
            Triple(2400, 1080, 2.75f),
            Triple(2560, 1600, 2f),
            Triple(1920, 1200, 2f),
        )
        pairs.forEach { (longSide, shortSide, density) ->
            for ((w, h) in listOf(longSide to shortSide, shortSide to longSide)) {
                for (source in listOf(4f / 3f, 16f / 9f, 21f / 9f, 3f / 4f, 9f / 16f)) {
                    val m = LegacyChrome.compute(w, h, density, railExpanded = true, sourceAspect = source)
                    assertInvariants(w, h, m, true, source)
                }
            }
        }
    }

    @Test
    fun densityChangesPreserveDpGeometry() {
        val baseW = 1000f
        val baseH = 700f
        val base = LegacyChrome.compute(
            (baseW * 2f).roundToInt(), (baseH * 2f).roundToInt(), 2f,
            railExpanded = true, sourceAspect = 16f / 9f,
        )
        for (density in densities) {
            val m = LegacyChrome.compute(
                (baseW * density).roundToInt(), (baseH * density).roundToInt(), density,
                railExpanded = true, sourceAspect = 16f / 9f,
            )
            assertInvariants((baseW * density).roundToInt(), (baseH * density).roundToInt(), m, true, 16f / 9f)
            assertEquals("shortTier density=$density", base.shortTier, m.shortTier)
            assertEquals("compactRail density=$density", base.compactRail, m.compactRail)
            assertEquals("sideDock density=$density", base.sideDock, m.sideDock)
            assertEquals("midH in dp density=$density", base.midH / 2.0, m.midH / density.toDouble(), 2.0)
            assertEquals("railW in dp density=$density", base.railW / 2.0, m.railW / density.toDouble(), 1.5)
            assertEquals("dockWidth in dp density=$density", base.dockWidth / 2.0, m.dockWidth / density.toDouble(), 1.5)
            assertNearDp("left", base.vpRect.left, 2f, m.vpRect.left, density, 3.0)
            assertNearDp("top", base.vpRect.top, 2f, m.vpRect.top, density, 3.0)
            assertNearDp("right", base.vpRect.right, 2f, m.vpRect.right, density, 3.0)
            assertNearDp("bottom", base.vpRect.bottom, 2f, m.vpRect.bottom, density, 3.0)
        }
    }

    @Test
    fun widthAndHeightSweepCrossesLayoutThresholdsSafely() {
        // 宽度扫描覆盖底栏→侧栏/紧凑轨等所有内部临界点，不预设阈值位置。
        for (widthDp in 360..1600 step 8) {
            for (expanded in listOf(false, true)) {
                val pxW = (widthDp * 1.5f).roundToInt()
                val pxH = (700 * 1.5f).roundToInt()
                val m = LegacyChrome.compute(pxW, pxH, 1.5f, railExpanded = expanded, sourceAspect = 16f / 9f)
                assertInvariants(pxW, pxH, m, expanded, 16f / 9f)
            }
        }

        // 高度扫描覆盖 640dp 档位边界及上下相邻值。
        for (heightDp in 480..820 step 4) {
            val m = LegacyChrome.compute(2000, heightDp, 1f, railExpanded = true, sourceAspect = 16f / 9f)
            assertInvariants(2000, heightDp, m, true, 16f / 9f)
            assertEquals("640dp tier boundary at height=$heightDp", heightDp < 640, m.shortTier)
        }
    }

    @Test
    fun oddTinyLargeAndSquareSizesRemainBounded() {
        val sizes = listOf(
            1 to 1, 3 to 2, 16 to 9, 240 to 240, 319 to 239, 320 to 240,
            639 to 479, 641 to 481, 1080 to 1080, 1367 to 767,
            3839 to 2159, 7680 to 4320,
        )
        for ((w, h) in sizes) {
            for (density in listOf(1f, 2f, 3.5f)) {
                for (expanded in listOf(false, true)) {
                    val m = LegacyChrome.compute(w, h, density, railExpanded = expanded, sourceAspect = 19.5f / 9f)
                    assertInvariants(w, h, m, expanded, 19.5f / 9f)
                }
            }
        }
    }

    @Test
    fun expandedRailAlwaysPrecedesDockAndNeverIntrudesIntoViewport() {
        val widths = listOf(320, 400, 600, 720, 800, 840, 960, 1024, 1280, 1440, 1600)
        widths.forEach { w ->
            listOf(480, 600, 640, 700, 800, 900).forEach { h ->
                val m = LegacyChrome.compute(w, h, 1f, railExpanded = true, sourceAspect = 16f / 9f)
                assertInvariants(w, h, m, true, 16f / 9f)
                if (m.railW > 0 && m.railW <= w) {
                    val railRight = if (m.sideDock) w - m.dockWidth else w
                    val railLeft = railRight - m.railW
                    assertTrue("rail/dock must fit: ${w}x$h", railLeft >= 0)
                    assertTrue("viewport must clear rail at ${w}x$h", m.vpRect.right <= railLeft)
                }
            }
        }
    }

    private fun assertInvariants(w: Int, h: Int, m: ViewportMetrics, expanded: Boolean, sourceAspect: Float) {
        assertTrue("topBarH >= 0", m.topBarH >= 0)
        assertTrue("bottomBarH >= 0", m.bottomBarH >= 0)
        assertTrue("midH >= 0", m.midH >= 0)
        assertEquals("screen height partition ${w}x$h", h, m.midY + m.midH + m.bottomBarH)
        assertTrue("param row inside top bar ${w}x$h", m.paramRowY >= 0 && m.paramRowH >= 0 && m.paramRowY + m.paramRowH <= m.topBarH)
        assertTrue("telemetry inside top bar ${w}x$h", m.telemetryH >= 0 && m.telemetryH <= m.topBarH)

        val r = m.vpRect
        assertTrue("viewport horizontal bounds ${w}x$h", r.left >= 0 && r.right <= w && r.right >= r.left)
        assertTrue("viewport vertical bounds ${w}x$h", r.top >= m.midY && r.bottom <= m.midY + m.midH && r.bottom >= r.top)
        assertTrue("viewport overlaps top bar ${w}x$h", r.top >= m.topBarH)
        assertTrue("viewport overlaps bottom bar ${w}x$h", r.bottom <= h - m.bottomBarH)

        if (m.sideDock) {
            assertEquals("side dock has no bottom bar ${w}x$h", 0, m.bottomBarH)
            assertTrue("side dock width non-positive ${w}x$h", m.dockWidth > 0)
            assertTrue("side dock exceeds screen ${w}x$h", m.dockWidth <= w)
            assertTrue("viewport overlaps side dock ${w}x$h", r.right <= w - m.dockWidth)
        }

        if (expanded && m.railW > 0 && m.railW <= w) {
            val railRight = if (m.sideDock) w - m.dockWidth else w
            val railLeft = railRight - m.railW
            assertFalse("expanded rail crosses dock at ${w}x$h", railLeft < 0)
            assertFalse("viewport overlaps expanded rail at ${w}x$h railLeft=$railLeft", r.right > railLeft)
        }

        val vpW = r.right - r.left
        val vpH = r.bottom - r.top
        if (w >= 320 && h >= 240 && vpW > 0 && vpH > 0) {
            val actual = vpW.toDouble() / vpH.toDouble()
            val tolerance = 0.035 + 3.0 / vpW + 3.0 * sourceAspect / vpH
            assertEquals("source aspect ${w}x$h aspect=$sourceAspect", sourceAspect.toDouble(), actual, tolerance)
        }
    }

    private fun assertAspectInsideActiveRegion(w: Int, h: Int, m: ViewportMetrics, sourceAspect: Float) {
        val availableW = w - if (m.sideDock) m.dockWidth else 0
        val availableH = h - m.topBarH - m.bottomBarH
        val r = m.vpRect
        assertTrue("viewport exceeds active width", r.left >= 0 && r.right <= availableW)
        assertTrue("viewport exceeds active height", r.top >= m.topBarH && r.bottom <= m.topBarH + availableH)
        if (r.bottom > r.top && r.right > r.left) {
            val actual = (r.right - r.left).toDouble() / (r.bottom - r.top).toDouble()
            assertTrue("aspect $sourceAspect rendered as $actual at ${w}x$h", abs(actual - sourceAspect) < 0.045)
        }
    }

    private fun assertNearDp(
        field: String,
        basePx: Int,
        baseDensity: Float,
        actualPx: Int,
        density: Float,
        toleranceDp: Double,
    ) {
        assertEquals(field, basePx / baseDensity.toDouble(), actualPx / density.toDouble(), toleranceDp)
    }

    private data class Aspect(val name: String, val ratio: Float)
    private data class Screen(val name: String, val w: Int, val h: Int, val density: Float)
}
