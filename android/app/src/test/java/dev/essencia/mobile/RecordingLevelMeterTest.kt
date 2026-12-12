package dev.essencia.mobile

import dev.essencia.mobile.capture.RECORDING_LEVEL_GAIN
import dev.essencia.mobile.capture.litRecordingSegments
import org.junit.Assert.assertEquals
import org.junit.Test

class RecordingLevelMeterTest {

    @Test
    fun silenceLightsNoSegments() {
        assertEquals(0, litRecordingSegments(0f))
        assertEquals(0, litRecordingSegments(-0.5f))
    }

    @Test
    fun anySignalLightsAtLeastOneDot() {
        assertEquals(1, litRecordingSegments(0.01f))
    }

    @Test
    fun levelScalesLinearlyAcrossSegments() {
        assertEquals(3, litRecordingSegments(0.25f))
        assertEquals(6, litRecordingSegments(0.5f))
        assertEquals(9, litRecordingSegments(0.75f))
    }

    @Test
    fun fullScaleLightsEveryDotAndClamps() {
        assertEquals(12, litRecordingSegments(1f))
        assertEquals(12, litRecordingSegments(1.5f))
    }

    @Test
    fun displayGainDoublesSensitivity() {
        // ADR-0055: level 0.25 lights 6 segments through the 2x gain,
        // and anything at/above half-scale saturates the meter.
        assertEquals(2f, RECORDING_LEVEL_GAIN, 0f)
        assertEquals(6, litRecordingSegments(0.25f * RECORDING_LEVEL_GAIN))
        assertEquals(12, litRecordingSegments(0.5f * RECORDING_LEVEL_GAIN))
        assertEquals(12, litRecordingSegments(0.9f * RECORDING_LEVEL_GAIN))
    }

    @Test
    fun customCountIsHonoured() {
        assertEquals(2, litRecordingSegments(0.5f, count = 4))
        assertEquals(0, litRecordingSegments(0f, count = 4))
    }
}
