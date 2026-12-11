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
    fun essentialSinglePressIsIgnored() {
        val c = KeyGestureClassifier(KeySource.ESSENTIAL)
        assertTrue(c.onDown(0, 0)) // essential events always consumed
        assertTrue(c.onUp())
        assertNull(c.onDecisionTimeout())
    }

    @Test
    fun essentialDoublePressResolvesScreenshot() {
        val c = KeyGestureClassifier(KeySource.ESSENTIAL)
        press(c, 0, 100)
        press(c, 300, 400)
        assertEquals(GestureAction.SCREENSHOT, c.onDecisionTimeout())
    }

    @Test
    fun essentialTriplePressResolvesCompose() {
        val c = KeyGestureClassifier(KeySource.ESSENTIAL)
        press(c, 0, 100)
        press(c, 300, 400)
        press(c, 600, 700)
        assertEquals(GestureAction.COMPOSE, c.onDecisionTimeout())
    }

    @Test
    fun essentialLongPressResolvesVoiceAndSuppressesDecision() {
        val c = KeyGestureClassifier(KeySource.ESSENTIAL)
        c.onDown(0, 0)
        assertEquals(GestureAction.VOICE, c.onHoldTimeout(600))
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
    fun volumeDoublePressConsumesSecondPressAndScreenshots() {
        val c = KeyGestureClassifier(KeySource.VOLUME_DOWN)
        assertFalse(press(c, 0, 100))
        assertTrue(c.onDown(300, 0))
        assertTrue(c.onUp())
        assertEquals(GestureAction.SCREENSHOT, c.onDecisionTimeout())
    }

    @Test
    fun volumeLongPressResolvesVoice() {
        val c = KeyGestureClassifier(KeySource.VOLUME_DOWN)
        assertFalse(c.onDown(0, 0)) // first press still adjusts volume
        assertEquals(GestureAction.VOICE, c.onHoldTimeout(650))
        assertFalse(c.onUp()) // first-press release passes back through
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
            singleActionProvider = { GestureAction.COMPOSE },
        )
        press(c, 0, 100)
        assertEquals(GestureAction.COMPOSE, c.onDecisionTimeout())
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
    fun decisionWhileNextPressDownWaits() {
        val c = KeyGestureClassifier(KeySource.ESSENTIAL)
        press(c, 0, 100)
        c.onDown(500, 0) // second press begins before decision runs
        assertNull(c.onDecisionTimeout()) // held: not yet decidable
        c.onUp()
        assertEquals(GestureAction.SCREENSHOT, c.onDecisionTimeout())
    }
}
