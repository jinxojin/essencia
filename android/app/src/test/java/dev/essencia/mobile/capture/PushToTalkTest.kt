package dev.essencia.mobile.capture

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-0065: the process-global hold-to-talk latch. */
class PushToTalkTest {

    @After
    fun reset() {
        val armed = PushToTalk.state.value.sessionId
        if (armed != 0L) PushToTalk.disarm(armed)
    }

    @Test
    fun matchingSourceReleaseLatches() {
        PushToTalk.arm(11L, PushToTalkSource.ESSENTIAL_KEY)
        assertFalse(PushToTalk.isReleased(11L))
        PushToTalk.release(PushToTalkSource.ESSENTIAL_KEY)
        assertTrue(PushToTalk.isReleased(11L))
    }

    @Test
    fun otherSourceReleaseIsIgnored() {
        PushToTalk.arm(12L, PushToTalkSource.POWER_BUTTON)
        PushToTalk.release(PushToTalkSource.ESSENTIAL_KEY)
        PushToTalk.release(PushToTalkSource.VOLUME_DOWN)
        assertFalse(PushToTalk.isReleased(12L))
        PushToTalk.release(PushToTalkSource.POWER_BUTTON)
        assertTrue(PushToTalk.isReleased(12L))
    }

    @Test
    fun releaseBeforeArmDoesNotLatchNextSession() {
        PushToTalk.release(PushToTalkSource.ESSENTIAL_KEY)
        PushToTalk.arm(13L, PushToTalkSource.ESSENTIAL_KEY)
        assertFalse(PushToTalk.isReleased(13L))
    }

    @Test
    fun rearmResetsReleasedLatch() {
        PushToTalk.arm(14L, PushToTalkSource.ESSENTIAL_KEY)
        PushToTalk.release(PushToTalkSource.ESSENTIAL_KEY)
        assertTrue(PushToTalk.isReleased(14L))
        PushToTalk.arm(15L, PushToTalkSource.ESSENTIAL_KEY)
        assertFalse(PushToTalk.isReleased(14L))
        assertFalse(PushToTalk.isReleased(15L))
    }

    @Test
    fun disarmEndsSessionAndIgnoresLateRelease() {
        PushToTalk.arm(16L, PushToTalkSource.VOLUME_DOWN)
        PushToTalk.disarm(16L)
        assertFalse(PushToTalk.isReleased(16L))
        PushToTalk.release(PushToTalkSource.VOLUME_DOWN)
        PushToTalk.arm(17L, PushToTalkSource.VOLUME_DOWN)
        assertFalse(PushToTalk.isReleased(17L))
    }

    @Test
    fun disarmOfOtherSessionLeavesArmIntact() {
        PushToTalk.arm(18L, PushToTalkSource.ESSENTIAL_KEY)
        PushToTalk.disarm(999L)
        assertFalse(PushToTalk.isReleased(18L))
        PushToTalk.release(PushToTalkSource.ESSENTIAL_KEY)
        assertTrue(PushToTalk.isReleased(18L))
    }
}
