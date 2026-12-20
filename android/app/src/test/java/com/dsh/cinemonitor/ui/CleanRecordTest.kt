package com.dsh.cinemonitor.ui

import com.dsh.cinemonitor.protocol.*
import org.junit.Assert.assertEquals
import org.junit.Test

class CleanRecordTest {
    @Test fun secondsKeepRunningOverMinuteAndHourBoundaries() {
        assertEquals("00:00:00", recordingClockText(0, false))
        assertEquals("00:00:59", recordingClockText(59_999, false))
        assertEquals("00:01:00", recordingClockText(60_000, false))
        assertEquals("01:01:01", recordingClockText(3_661_012, false))
        assertEquals("Ⅱ 00:00:09", recordingClockText(9_000, true))
    }

    @Test fun cameraOriginAndMonotonicFallback() {
        val c = CameraState(isRecording=true, recordingStartSystemSeconds=1700000000L,localRecordStartedMonotonicMs=3000L)
        assertEquals(67_123L, c.recordingElapsedMs(1700000067123L, 4400L))
        assertEquals(1400L, c.recordingElapsedMs(1699999999999L,4400L))
        assertEquals(0L, c.copy(isRecording=false).recordingElapsedMs(1700000067123L,4400L))
    }

    @Test fun newTakeCannotInheritPreviousTimecode() {
        val prev = CameraState(recordingStartSystemSeconds=1700000000L)
        val take = CameraStateReducer.apply(prev,PbProperty(id=PropId.RECORDING_STATE,hasValue=true,isRecording=true),9000L)
        assertEquals(350L,take.recordingElapsedMs(1700000067123L,9350L))
    }

    @Test fun fractionalFrameRateDoesNotLoseSeconds() {
        val c = CameraState(isRecording=true, fpsNum=30000, fpsDen=1001,localRecordStartedMonotonicMs=1000L)
        assertEquals("01:00:00:00",c.formattedTimecode(0,3601000L))
    }
}
