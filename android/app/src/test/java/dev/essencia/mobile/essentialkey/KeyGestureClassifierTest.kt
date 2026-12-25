package dev.essencia.mobile.essentialkey

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-0012 gesture sequences replayed with injected timestamps. */
class KeyGestureClassifierTest {

    private fun press(
        classifier: KeyGestureClassifier,
        downAt: Long,
        upAt: Long,
    ): Boolean {
        classifier.onDown(downAt, 0)
        return classifier.onUp()
    }

    @Test
    fun unrelatedSystemActionsSurviveNormalization() {
        // Camera/flashlight/sound-mode (2026-12-14) are current
        // vocabulary: stored values pass through unchanged,
        // unknown values still fall back.
        assertEquals(
            CaptureAccessibles.ACTION_CAMERA,
            CaptureAccessibles.normalizeAction("camera", CaptureAccessibles.ACTION_NONE),
        )
        assertEquals(
            CaptureAccessibles.ACTION_FLASHLIGHT,
            CaptureAccessibles.normalizeAction(
                "flashlight",
                CaptureAccessibles.ACTION_NONE,
            ),
        )
        assertEquals(
            CaptureAccessibles.ACTION_SOUND_MODE,
            CaptureAccessibles.normalizeAction(
                CaptureAccessibles.ACTION_SOUND_MODE,
                CaptureAccessibles.ACTION_NONE,
            ),
        )
        assertEquals(
            CaptureAccessibles.ACTION_DND,
            CaptureAccessibles.normalizeAction(
                CaptureAccessibles.ACTION_DND,
                CaptureAccessibles.ACTION_NONE,
            ),
        )
        assertEquals(
            CaptureAccessibles.ACTION_OPEN_CUSTOM_APP,
            CaptureAccessibles.normalizeAction(
                CaptureAccessibles.ACTION_OPEN_CUSTOM_APP,
                CaptureAccessibles.ACTION_NONE,
            ),
        )
        // The brief split values from the first build of these
        // actions normalize back to the combined cycle.
        assertEquals(
            CaptureAccessibles.ACTION_SOUND_MODE,
            CaptureAccessibles.normalizeAction("sound_on", CaptureAccessibles.ACTION_NONE),
        )
        assertEquals(
            CaptureAccessibles.ACTION_SOUND_MODE,
            CaptureAccessibles.normalizeAction("vibration", CaptureAccessibles.ACTION_NONE),
        )
        assertEquals(
            CaptureAccessibles.ACTION_NONE,
            CaptureAccessibles.normalizeAction("bogus", CaptureAccessibles.ACTION_NONE),
        )
    }

    @Test
    fun gestureDefaultsMatchUpdatedMapping() {
        assertEquals(
            CaptureAccessibles.ACTION_SCREENSHOT_TEXT,
            CaptureAccessibles.gestureDefault(CaptureAccessibles.GESTURE_SINGLE),
        )
        assertEquals(
            CaptureAccessibles.ACTION_SCREENSHOT_VOICE,
            CaptureAccessibles.gestureDefault(CaptureAccessibles.GESTURE_HOLD),
        )
        assertEquals(
            CaptureAccessibles.ACTION_OPEN_APP,
            CaptureAccessibles.gestureDefault(CaptureAccessibles.GESTURE_DOUBLE),
        )
        assertEquals(
            CaptureAccessibles.ACTION_NONE,
            CaptureAccessibles.gestureDefault(CaptureAccessibles.GESTURE_TRIPLE),
        )
        assertEquals(
            CaptureAccessibles.ACTION_NONE,
            CaptureAccessibles.gestureDefault("unknown"),
        )
    }

    @Test
    fun essentialSinglePressIsIgnored() {
        val c = KeyGestureClassifier(KeySource.ESSENTIAL)
        assertTrue(c.onDown(0, 0)) // essential events always consumed
        assertTrue(c.onUp())
        assertNull(c.onDecisionTimeout())
    }

    @Test
    fun essentialDoublePressResolvesScreenshotText() {
        val c = KeyGestureClassifier(KeySource.ESSENTIAL)
        press(c, 0, 100)
        press(c, 300, 400)
        assertEquals(GestureAction.SCREENSHOT_TEXT, c.onDecisionTimeout())
    }

    @Test
    fun essentialTriplePressResolvesOpenApp() {
        val c = KeyGestureClassifier(KeySource.ESSENTIAL)
        press(c, 0, 100)
        press(c, 300, 400)
        press(c, 600, 700)
        assertEquals(GestureAction.OPEN_APP, c.onDecisionTimeout())
    }

    @Test
    fun essentialLongPressResolvesScreenshotVoiceAndSuppressesDecision() {
        val c = KeyGestureClassifier(KeySource.ESSENTIAL)
        c.onDown(0, 0)
        assertEquals(GestureAction.SCREENSHOT_VOICE, c.onHoldTimeout(600))
        assertTrue(c.onUp())
        assertNull(c.onDecisionTimeout())
    }

    @Test
    fun holdTimeoutBeforeDeadlineDoesNotFire() {
        val c = KeyGestureClassifier(KeySource.ESSENTIAL)
        c.onDown(0, 0)
        assertNull(c.onHoldTimeout(300))
        c.onUp()
    }

    @Test
    fun volumeSinglePressPassesThroughToVolume() {
        val c = KeyGestureClassifier(KeySource.VOLUME_DOWN)
        assertFalse(c.onDown(0, 0))
        assertFalse(c.onUp())
        assertNull(c.onDecisionTimeout())
    }

    @Test
    fun volumeDoublePressConsumesSecondPressAndScreenshotsText() {
        val c = KeyGestureClassifier(KeySource.VOLUME_DOWN)
        assertFalse(press(c, 0, 100))
        assertTrue(c.onDown(300, 0))
        assertTrue(c.onUp())
        assertEquals(GestureAction.SCREENSHOT_TEXT, c.onDecisionTimeout())
    }

    @Test
    fun volumeLongPressResolvesScreenshotVoice() {
        val c = KeyGestureClassifier(KeySource.VOLUME_DOWN)
        assertFalse(c.onDown(0, 0)) // first press still adjusts volume
        assertEquals(GestureAction.SCREENSHOT_VOICE, c.onHoldTimeout(650))
        assertFalse(c.onUp()) // first-press release passes back through
    }

    @Test
    fun volumeTapThenHoldSwallowsTheRelease() {
        // Regression (2026-12-16): onHoldTimeout used to reset
        // candidateCount, so onUp evaluated candidateCount > 1 as
        // false and leaked the second press's KEY_UP to the system —
        // the volume stepped *after* the hold action fired.
        val c = KeyGestureClassifier(KeySource.VOLUME_DOWN)
        assertFalse(press(c, 0, 100)) // tap 1: passes through to volume
        assertTrue(c.onDown(300, 0)) // tap 2 begins held: consumed
        assertEquals(GestureAction.SCREENSHOT_VOICE, c.onHoldTimeout(900))
        assertTrue(c.onUp()) // release consumed, not leaked to volume
        assertNull(c.onDecisionTimeout()) // hold consumed the gesture
    }

    @Test
    fun repeatsDoNotDoubleCount() {
        val c = KeyGestureClassifier(KeySource.ESSENTIAL)
        c.onDown(0, 0)
        c.onDown(50, 1)
        c.onDown(100, 2)
        c.onUp()
        assertNull(c.onDecisionTimeout()) // still a single press
    }

    @Test
    fun singlePressUsesProviderWhenFreed() {
        val c = KeyGestureClassifier(
            KeySource.ESSENTIAL,
            singleActionProvider = { GestureAction.OPEN_APP },
        )
        press(c, 0, 100)
        assertEquals(GestureAction.OPEN_APP, c.onDecisionTimeout())
    }

    @Test
    fun singlePressProviderNullStaysIgnored() {
        val c = KeyGestureClassifier(
            KeySource.ESSENTIAL,
            singleActionProvider = { null },
        )
        press(c, 0, 100)
        assertNull(c.onDecisionTimeout())
    }

    @Test
    fun customHoldProviderOverridesVoiceAndNoneSwallows() {
        val screenshotHold = KeyGestureClassifier(
            KeySource.ESSENTIAL,
            holdActionProvider = { GestureAction.SCREENSHOT_TEXT },
        )
        screenshotHold.onDown(0, 0)
        assertEquals(GestureAction.SCREENSHOT_TEXT, screenshotHold.onHoldTimeout(600))

        val noneHold = KeyGestureClassifier(
            KeySource.ESSENTIAL,
            holdActionProvider = { null },
        )
        noneHold.onDown(0, 0)
        assertNull(noneHold.onHoldTimeout(600)) // configured "none"
        assertTrue(noneHold.onUp())
        assertNull(noneHold.onDecisionTimeout()) // hold consumed the gesture
    }

    @Test
    fun customMultiPressProviderRemapsCounts() {
        val c = KeyGestureClassifier(
            KeySource.ESSENTIAL,
            multiPressActionProvider = { count ->
                if (count >= 3) GestureAction.SCREENSHOT_VOICE else GestureAction.OPEN_APP
            },
        )
        press(c, 0, 100)
        press(c, 300, 400)
        assertEquals(GestureAction.OPEN_APP, c.onDecisionTimeout())
        press(c, 1000, 1100)
        press(c, 1300, 1400)
        press(c, 1600, 1700)
        assertEquals(GestureAction.SCREENSHOT_VOICE, c.onDecisionTimeout())
    }

    @Test
    fun customMultiPressProviderNoneSwallowsDouble() {
        val c = KeyGestureClassifier(
            KeySource.ESSENTIAL,
            multiPressActionProvider = { null },
        )
        press(c, 0, 100)
        press(c, 300, 400)
        assertNull(c.onDecisionTimeout())
    }

    @Test
    fun decisionWhileNextPressDownWaits() {
        val c = KeyGestureClassifier(KeySource.ESSENTIAL)
        press(c, 0, 100)
        c.onDown(500, 0) // second press begins before decision runs
        assertNull(c.onDecisionTimeout()) // held: not yet decidable
        c.onUp()
        assertEquals(GestureAction.SCREENSHOT_TEXT, c.onDecisionTimeout())
    }
}
