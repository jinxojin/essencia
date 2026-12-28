package dev.essencia.mobile.essentialkey

import org.junit.Assert.assertEquals
import org.junit.Test

/** Meeting gesture normalization (ADR-0111 fast entry): the stored
 *  "meeting" value passes through unchanged, unknown values still
 *  fall back, and the picker label stays imperative 1-3 words. */
class CaptureAccessiblesTest {

    @Test
    fun meetingActionPassesThroughNormalization() {
        assertEquals(
            CaptureAccessibles.ACTION_MEETING,
            CaptureAccessibles.normalizeAction("meeting", CaptureAccessibles.ACTION_NONE),
        )
        // Existing vocabulary is untouched by the addition.
        assertEquals(
            CaptureAccessibles.ACTION_SCREENSHOT_VOICE,
            CaptureAccessibles.normalizeAction(
                "screenshot_voice",
                CaptureAccessibles.ACTION_NONE,
            ),
        )
        assertEquals(
            CaptureAccessibles.ACTION_NONE,
            CaptureAccessibles.normalizeAction("nonsense", CaptureAccessibles.ACTION_NONE),
        )
    }

    @Test
    fun meetingGestureHasAnImperativeLabel() {
        assertEquals(
            "Start meeting",
            dev.essencia.mobile.setup.essentialActionLabel(CaptureAccessibles.ACTION_MEETING),
        )
    }
}