package com.dsh.cinemonitor.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThreeFingerDoubleTapTest {
    private val gesture = ThreeFingerDoubleTap(12f,80f,300L)

    private fun tap(down: Long, fingers: Int = 3, x: Float = 10f, hold: Long = 90L): Boolean {
        gesture.begin(down, 7, x, 60f)
        if (fingers >= 2) gesture.add(5,x+120,80f)
        if (fingers >= 3) gesture.add(9,x+270,56f)
        if (fingers >= 4) gesture.add(4,x+345,61f)
        repeat(fingers-1) { gesture.lift() }
        return gesture.finish(down+hold)
    }

    @Test fun twoNearbyTapsCommitOnlyOnce() {
        assertFalse(tap(0))
        assertTrue(tap(210, x=42f))
        assertFalse(tap(410))
    }

    @Test fun secondHoldNeverTurnsIntoARecordGesture() {
        assertFalse(tap(0))
        assertFalse(tap(230, hold=410))
        assertFalse(tap(730))
    }

    @Test fun extraOrMissingContactBreaksPair() {
        for (n in listOf(1,2,4)) {
            gesture.reset()
            assertFalse(tap(0))
            assertFalse(tap(180, n))
            assertFalse(tap(365))
        }
    }

    @Test fun dragAndReplacementContactInvalidateTap() {
        assertFalse(tap(0))
        gesture.begin(200,3,10f,60f)
        gesture.add(4,130f,80f)
        gesture.add(7,280f,56f)
        gesture.sample(4,130f,110f)
        gesture.sample(4,130f,80f)
        assertFalse(gesture.finish(280))
        assertFalse(tap(400))
        gesture.begin(590,3,10f,60f)
        gesture.add(4,130f,80f)
        gesture.lift()
        gesture.add(9,130f,80f)
        gesture.add(7,280f,56f)
        assertFalse(gesture.finish(680))
    }

    @Test fun gapDistanceAndCancellationBreakPair() {
        assertFalse(tap(0))
        assertFalse(tap(430))
        assertFalse(tap(620,x=300f))
        gesture.reset()
        assertFalse(tap(800,x=300f))
    }
}
