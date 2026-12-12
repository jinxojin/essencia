package dev.essencia.mobile

import dev.essencia.mobile.capture.litRecordingDots
import org.junit.Assert.assertEquals
import org.junit.Test

class RecordingLevelDotsTest {

    @Test
    fun silenceLightsNoDots() {
        assertEquals(0, litRecordingDots(0f))
        assertEquals(0, litRecordingDots(-0.5f))
    }

    @Test
    fun anySignalLightsAtLeastOneDot() {
        assertEquals(1, litRecordingDots(0.01f))
    }

    @Test
    fun levelScalesLinearlyAcrossDots() {
        assertEquals(3, litRecordingDots(0.25f))
        assertEquals(6, litRecordingDots(0.5f))
        assertEquals(9, litRecordingDots(0.75f))
    }

    @Test
    fun fullScaleLightsEveryDotAndClamps() {
        assertEquals(12, litRecordingDots(1f))
        assertEquals(12, litRecordingDots(1.5f))
    }

    @Test
    fun customCountIsHonoured() {
        assertEquals(2, litRecordingDots(0.5f, count = 4))
        assertEquals(0, litRecordingDots(0f, count = 4))
    }
}
