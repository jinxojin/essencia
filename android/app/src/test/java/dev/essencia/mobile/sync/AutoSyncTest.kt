package dev.essencia.mobile.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AutoSync refcount + inbound-callback logic (pure helpers — the
 * Android `AutoSync` object itself needs a Looper, so the decision
 * logic lives in Android-free helpers the object delegates to).
 */
class AutoSyncTest {

    // -- ResumedActivityCounter: the activity-transition bug --------

    @Test
    fun transitionToZeroOnlyWhenLastResumedActivityPauses() {
        val counter = ResumedActivityCounter()
        // Cold open: MainActivity resumes (0 -> 1, foreground pull).
        assertTrue(counter.increment())
        assertEquals(1, counter.resumedCount)
        assertTrue(counter.isForeground)

        // CaptureComposerActivity resumes over MainActivity (1 -> 2):
        // not a foreground transition, no extra pull.
        assertFalse(counter.increment())
        assertEquals(2, counter.resumedCount)

        // Composer closes back to MainActivity (2 -> 1): NOT the last
        // activity, so a pending debounce must survive (previously a
        // single boolean cancelled it here).
        assertFalse(counter.decrement())
        assertEquals(1, counter.resumedCount)
        assertTrue(counter.isForeground)

        // MainActivity resumes again on top (1 -> 2) — still no 0 -> 1.
        assertFalse(counter.increment())

        // App actually backgrounds: last pause reaches 0.
        assertFalse(counter.decrement())
        assertTrue(counter.decrement())
        assertEquals(0, counter.resumedCount)
        assertFalse(counter.isForeground)
    }

    @Test
    fun decrementIsClampedAtZero() {
        val counter = ResumedActivityCounter()
        // Unbalanced pauses (e.g. pause without resume) never go
        // negative and never report a spurious transition.
        assertTrue(counter.decrement())
        assertEquals(0, counter.resumedCount)
        assertTrue(counter.decrement())
        assertEquals(0, counter.resumedCount)

        // A later genuine resume is still a clean 0 -> 1.
        assertTrue(counter.increment())
        assertEquals(1, counter.resumedCount)
        assertTrue(counter.decrement())
        assertEquals(0, counter.resumedCount)
    }

    @Test
    fun foregroundPullFiresOncePerBackgroundToForegroundCycle() {
        val counter = ResumedActivityCounter()
        var pulls = 0
        fun resume() {
            if (counter.increment()) pulls += 1
        }
        fun pause() {
            counter.decrement()
        }

        resume() // cold open
        resume() // composer over main
        pause() // composer closes
        resume() // main again — no new pull
        assertEquals(1, pulls)

        pause() // main pauses (composer still counted)
        pause() // composer pauses — backgrounded
        resume() // reopened — exactly one new pull
        assertEquals(2, pulls)
    }

    // -- Inbound-change predicate + notifier ------------------------

    @Test
    fun inboundChangesRequireAppliedOrBlobsReceived() {
        assertFalse(syncHasInboundChanges(0, 0))
        assertFalse(syncHasInboundChanges(-1, 0))
        assertTrue(syncHasInboundChanges(1, 0))
        assertTrue(syncHasInboundChanges(0, 1))
        assertTrue(syncHasInboundChanges(3, 2))
    }

    @Test
    fun notifierInvokesListenerOnlyOnInboundChanges() {
        val notifier = InboundUpdateNotifier()
        var calls = 0
        notifier.setListener { calls += 1 }

        assertFalse(notifier.notifyIfInbound(0, 0))
        assertEquals(0, calls)

        assertTrue(notifier.notifyIfInbound(1, 0))
        assertEquals(1, calls)

        assertTrue(notifier.notifyIfInbound(0, 5))
        assertEquals(2, calls)
    }

    @Test
    fun inboundRevisionAdvancesOnlyWhenGreater() {
        assertFalse(inboundRevisionAdvanced(0uL, 0uL))
        assertFalse(inboundRevisionAdvanced(3uL, 2uL))
        assertFalse(inboundRevisionAdvanced(3uL, 3uL))
        assertTrue(inboundRevisionAdvanced(0uL, 1uL))
        assertTrue(inboundRevisionAdvanced(3uL, 4uL))
    }

    @Test
    fun notifierInvokesListenerOnlyOnRevisionAdvance() {
        val notifier = InboundUpdateNotifier()
        var calls = 0
        notifier.setListener { calls += 1 }

        assertFalse(notifier.notifyIfRevisionAdvanced(2uL, 2uL))
        assertFalse(notifier.notifyIfRevisionAdvanced(2uL, 1uL))
        assertEquals(0, calls)

        assertTrue(notifier.notifyIfRevisionAdvanced(2uL, 3uL))
        assertEquals(1, calls)
    }

    @Test
    fun notifierWithNoListenerIsNoOp() {
        val notifier = InboundUpdateNotifier()
        // Inbound changes but nobody registered: no crash, false.
        assertFalse(notifier.notifyIfInbound(2, 2))
    }

    @Test
    fun notifierReplaceAndClear() {
        val notifier = InboundUpdateNotifier()
        var first = 0
        var second = 0
        notifier.setListener { first += 1 }
        notifier.setListener { second += 1 }

        assertTrue(notifier.notifyIfInbound(1, 0))
        assertEquals(0, first)
        assertEquals(1, second)

        // Clearing (DisposableEffect onDispose) stops all callbacks.
        notifier.setListener(null)
        assertFalse(notifier.notifyIfInbound(1, 0))
        assertEquals(1, second)
    }
}
