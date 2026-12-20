package com.dsh.cinemonitor.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class IsoScaleTest {
    @Test fun crosses800OnAbsoluteGrid() {
        val values = (780..820).map { IsoScale.snap(it.toDouble(),34.0,1360.0,10.0) }
        assertEquals(listOf(780.0,790.0,800.0,810.0,820.0),values.distinct())
    }

    @Test fun keepsBothHardwareLimitsAndMonotonicity() {
        for (step in listOf(10.0,25.0,50.0)) {
            val values = (30..1370).map { IsoScale.snap(it.toDouble(),34.0,1363.0,step) }
            assertEquals(34.0,values.first(),0.0)
            assertEquals(1363.0,values.last(),0.0)
            assertTrue(values.zipWithNext().all { (a,b) -> a <= b })
            assertTrue(values.all { it == 34.0 || it == 1363.0 || it % step == 0.0 })
        }
    }
}
