package dev.essencia.mobile.components

import org.junit.Assert.assertTrue
import org.junit.Test

/** Motion-token sanity (2026-12-24 micro-interactions handout): the
 *  shared scale keeps exits snappier than entrances, and the task
 *  check-off beat stays inside a visible-but-brief window. The
 *  composer's ADR-owned EXIT_* timings are covered unchanged by
 *  OverlayComposeHostTest (exitWindowMs). */
class EssenciaMotionTest {

    @Test
    fun exitsAreSnappierThanEntrances() {
        assertTrue(EssenciaMotion.EXIT_MS < EssenciaMotion.ENTER_MS)
    }

    @Test
    fun checkBeatIsBrief() {
        assertTrue(EssenciaMotion.CHECK_BEAT_MS in 120L..250L)
    }

    @Test
    fun pressIsFastestBeat() {
        assertTrue(EssenciaMotion.PRESS_MS <= EssenciaMotion.MORPH_MS)
        assertTrue(EssenciaMotion.MORPH_MS < EssenciaMotion.ENTER_MS)
    }
}