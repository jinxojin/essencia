package dev.essencia.mobile.sync

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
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

    // -- Listener generation: foreground/background bounce safety -----

    /**
     * The exact gate [AutoSync.pollInboundRevision] loops on:
     * `generation == gen && listenerStarted && isForeground`.
     */
    private fun sessionAlive(
        generation: AtomicLong,
        gen: Long,
        started: AtomicBoolean,
        counter: ResumedActivityCounter,
    ): Boolean = generation.get() == gen && started.get() && counter.isForeground

    @Test
    fun stopInvalidatesGenerationSoStaleWatchExitsInsteadOfStalling() {
        val counter = ResumedActivityCounter()
        val generation = AtomicLong(0L)
        val started = AtomicBoolean(false)

        // 0 -> 1: session gen starts.
        assertTrue(counter.increment())
        started.set(true)
        val gen = generation.incrementAndGet()
        assertTrue(sessionAlive(generation, gen, started, counter))

        // markBackground -> stopLanListener: clear flag, bump
        // generation (supersede), dispatch teardown.
        assertTrue(counter.decrement())
        started.set(false)
        generation.incrementAndGet()
        // The old loop gate now fails: the stale watcher exits instead
        // of holding listenerExecutor behind it.
        assertFalse(sessionAlive(generation, gen, started, counter))
        // Teardown ownership moved to stop's own dispatch: the stale
        // watcher's generation-guarded finally must NOT fire.
        assertFalse(generation.get() == gen)

        // Bounce back to foreground: a fresh generation starts cleanly
        // (nothing is stalled behind the superseded session).
        assertTrue(counter.increment())
        started.set(true)
        val gen2 = generation.incrementAndGet()
        assertTrue(sessionAlive(generation, gen2, started, counter))
        assertFalse(generation.get() == gen)
    }

    @Test
    fun interruptWakesSleepingWatchSoTheStopDispatchDrains() {
        val counter = ResumedActivityCounter()
        val generation = AtomicLong(0L)
        val started = AtomicBoolean(false)
        val sleeping = AtomicBoolean(false)
        var wokeByInterrupt = false

        assertTrue(counter.increment())
        started.set(true)
        val gen = generation.incrementAndGet()

        // Mirrors pollInboundRevision: sleep per poll, generation +
        // started + foreground gate on every iteration.
        val watcher = Thread {
            while (sessionAlive(generation, gen, started, counter)) {
                sleeping.set(true)
                try {
                    Thread.sleep(30_000)
                } catch (e: InterruptedException) {
                    wokeByInterrupt = true
                    break
                }
            }
        }.apply { isDaemon = true }
        watcher.start()

        // Wait for the poll sleep to actually be in progress: the
        // stopLanListener interrupt only targets a live sleeping
        // watcher (a loop that never slept would be a vacuous pass).
        val deadline = System.currentTimeMillis() + 2_000
        while (!sleeping.get() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertTrue("watch loop never reached its poll sleep", sleeping.get())

        // Bounce: stopLanListener bumps the generation and interrupts
        // the sleeping watcher instead of queueing teardown behind it.
        assertTrue(counter.decrement())
        started.set(false)
        generation.incrementAndGet()
        watcher.interrupt()

        watcher.join(2_000)
        assertFalse("watch loop must not survive the bounce", watcher.isAlive)
        assertTrue(wokeByInterrupt)
    }

    // -- Multi-peer sync & notification formatting ------------------

    @Test
    fun syncPairedPeersContinuesPastFailedPeerAndSumsCounts() {
        val dialed = mutableListOf<String>()
        val outcome = syncPairedPeers(
            peerNodeIds = listOf("peer-a", " ", "peer-a", "peer-b"),
            isCancelled = { false },
        ) { peerId ->
            dialed += peerId
            if (peerId == "peer-a") {
                PeerSyncAttempt(peerId, errorMessage = "unreachable")
            } else {
                PeerSyncAttempt(peerId, applied = 3L, blobsReceived = 2L)
            }
        }
        assertEquals(listOf("peer-a", "peer-b"), dialed)
        assertEquals(2, outcome.attemptedPeers)
        assertEquals(1, outcome.succeededPeers)
        assertEquals(3L, outcome.applied)
        assertEquals(2L, outcome.blobsReceived)
        assertFalse(outcome.cancelled)
        assertEquals("unreachable", outcome.lastError)
    }

    @Test
    fun syncPairedPeersReportsAllFailedWithLastError() {
        val outcome = syncPairedPeers(
            peerNodeIds = listOf("peer-a", "peer-b"),
            isCancelled = { false },
        ) { peerId ->
            PeerSyncAttempt(peerId, errorMessage = "timeout-$peerId")
        }
        assertEquals(2, outcome.attemptedPeers)
        assertEquals(0, outcome.succeededPeers)
        assertEquals(0L, outcome.applied)
        assertEquals(0L, outcome.blobsReceived)
        assertFalse(outcome.cancelled)
        assertEquals("timeout-peer-b", outcome.lastError)
    }

    @Test
    fun syncPairedPeersStopsEarlyOnCancel() {
        val dialed = mutableListOf<String>()
        var cancel = false
        val outcome = syncPairedPeers(
            peerNodeIds = listOf("peer-a", "peer-b", "peer-c"),
            isCancelled = { cancel },
        ) { peerId ->
            dialed += peerId
            cancel = true
            PeerSyncAttempt(peerId, applied = 1L, cancelled = true)
        }
        assertEquals(listOf("peer-a"), dialed)
        assertEquals(1, outcome.attemptedPeers)
        assertEquals(0, outcome.succeededPeers)
        assertEquals(1L, outcome.applied)
        assertTrue(outcome.cancelled)
    }

    @Test
    fun formatMultiPeerSyncNotificationCoversAllStates() {
        assertEquals(
            "Sync cancelled",
            formatMultiPeerSyncNotification(
                MultiPeerSyncOutcome(1, 0, 0, 0, cancelled = true, lastError = null),
            ),
        )
        assertEquals(
            "Sync failed: no paired device yet",
            formatMultiPeerSyncNotification(
                MultiPeerSyncOutcome(0, 0, 0, 0, cancelled = false, lastError = null),
            ),
        )
        assertEquals(
            "Sync failed: offline",
            formatMultiPeerSyncNotification(
                MultiPeerSyncOutcome(2, 0, 0, 0, cancelled = false, lastError = "offline"),
            ),
        )
        assertEquals(
            "Synced (1/2 peers): 3 applied, 2 blob(s) received",
            formatMultiPeerSyncNotification(
                MultiPeerSyncOutcome(2, 1, 3, 2, cancelled = false, lastError = "offline"),
            ),
        )
        assertEquals(
            "Up to date (1/2 peers)",
            formatMultiPeerSyncNotification(
                MultiPeerSyncOutcome(2, 1, 0, 0, cancelled = false, lastError = "offline"),
            ),
        )
        assertEquals(
            "Sync finished: 2 applied, 1 blob(s) received",
            formatMultiPeerSyncNotification(
                MultiPeerSyncOutcome(2, 2, 2, 1, cancelled = false, lastError = null),
            ),
        )
        assertEquals(
            "Up to date",
            formatMultiPeerSyncNotification(
                MultiPeerSyncOutcome(2, 2, 0, 0, cancelled = false, lastError = null),
            ),
        )
    }
}
