package dev.essencia.mobile.components

import androidx.compose.runtime.MonotonicFrameClock
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Regression coverage for [TabSwipeState]'s settle/pending-tab chaining
 * (2026-12-17): destination must update synchronously with
 * selectDestination so coalesced mid-settle taps compare against the tab
 * just landed on, and pendingTab must always be consumed at the end of a
 * settle (including snap-backs) so a stale tap cannot fire later.
 */
class TabSwipeStateTest {

    private class ManualDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.addLast(block)
        }

        fun runCurrent() {
            while (queue.isNotEmpty()) {
                queue.removeFirst().run()
            }
        }
    }

    private class ManualFrameClock : MonotonicFrameClock {
        private class FrameRequest(val deliver: (Long) -> Unit)

        private val awaiters = mutableListOf<FrameRequest>()
        private var timeNanos = 0L

        fun hasAwaiters(): Boolean = awaiters.isNotEmpty()

        override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R =
            suspendCoroutine { continuation ->
                awaiters.add(FrameRequest { time -> continuation.resume(onFrame(time)) })
            }

        fun tick(deltaNanos: Long = 16_000_000L) {
            timeNanos += deltaNanos
            val due = awaiters.toList()
            awaiters.clear()
            due.forEach { request -> request.deliver(timeNanos) }
        }
    }

    private class Harness {
        val dispatcher = ManualDispatcher()
        val clock = ManualFrameClock()
        val state = TabSwipeState(CoroutineScope(dispatcher + clock))
        val selected = mutableListOf<EssenciaDestination>()

        init {
            state.destination = EssenciaDestination.ForYou
            state.transitionWidthPx = 1000f
            state.tabGapPx = 0f
            // Mirrors ScaffoldScreen: selectDestination updates the host's
            // destination state, not TabSwipeState.destination directly.
            state.selectDestination = { tab -> selected.add(tab) }
        }

        fun runUntilIdle(maxFrames: Int = 200) {
            dispatcher.runCurrent()
            var frames = 0
            while (clock.hasAwaiters() && frames < maxFrames) {
                clock.tick()
                dispatcher.runCurrent()
                frames++
            }
            dispatcher.runCurrent()
        }
    }

    @Test
    fun swipeComplete_thenTapSourceMidSettle_chainsBackCleanly() {
        val harness = Harness()
        val state = harness.state

        state.dragTarget = EssenciaDestination.Library
        state.dragPx = -300f
        state.settleTransition(complete = true)
        // Mid-settle tap back to the source tab.
        state.selectDestinationAnimated(EssenciaDestination.ForYou)
        harness.runUntilIdle()

        assertEquals(
            listOf(EssenciaDestination.Library, EssenciaDestination.ForYou),
            harness.selected,
        )
        assertEquals(EssenciaDestination.ForYou, state.destination)
        assertNull(state.pendingTab)
    }

    @Test
    fun swipeComplete_thenTapTargetMidSettle_noRedundantSlide() {
        val harness = Harness()
        val state = harness.state

        state.dragTarget = EssenciaDestination.Library
        state.dragPx = -300f
        state.settleTransition(complete = true)
        // Mid-settle tap on the tab we are already landing on.
        state.selectDestinationAnimated(EssenciaDestination.Library)
        harness.runUntilIdle()

        assertEquals(listOf(EssenciaDestination.Library), harness.selected)
        assertEquals(EssenciaDestination.Library, state.destination)
        assertNull(state.pendingTab)
        assertFalse(state.dockSlideActive)
    }

    @Test
    fun snapBack_clearsPendingTabSoItCannotFireOnLaterSwipe() {
        val harness = Harness()
        val state = harness.state

        state.dragTarget = EssenciaDestination.Library
        state.dragPx = -50f
        state.settleTransition(complete = false)
        state.selectDestinationAnimated(EssenciaDestination.Settings)
        harness.runUntilIdle()

        // Snap-back consumed the pending tap immediately and cleared it.
        assertEquals(listOf(EssenciaDestination.Settings), harness.selected)
        assertNull(state.pendingTab)

        // A later completed swipe must not replay the stale pending tab.
        state.dragTarget = EssenciaDestination.Library
        state.dragPx = -300f
        state.settleTransition(complete = true)
        harness.runUntilIdle()

        assertEquals(
            listOf(EssenciaDestination.Settings, EssenciaDestination.Library),
            harness.selected,
        )
        assertEquals(EssenciaDestination.Library, state.destination)
        assertNull(state.pendingTab)
    }
}
