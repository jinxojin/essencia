package dev.essencia.mobile.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The ongoing meeting notification's pure spec (2026-12-28 handout):
 *  active recording ticks via the native SystemUI chronometer (zero
 *  service wakeups), pause freezes "Paused · MM:SS", resume rebases the
 *  chronometer so the paused gap never counts. */
class MeetingNotificationSpecTest {

    @Test
    fun startingDisablesChronometerAndShowWhen() {
        val spec = meetingNotificationSpec(
            starting = true,
            paused = false,
            elapsedMs = 0L,
            markerCount = 0,
            nowWallMs = 1_000_000L,
        )
        assertEquals("Starting…", spec.contentText)
        assertFalse(spec.usesChronometer)
        assertFalse(spec.showWhen)
        assertFalse(spec.isPaused)
    }

    @Test
    fun activeRecordingTicksWithRebasedChronometer() {
        // Seeded start (~5 s of audio already on disk): the chronometer
        // must begin at 00:05, so whenMs is the wall-clock rebase.
        val spec = meetingNotificationSpec(
            starting = false,
            paused = false,
            elapsedMs = 5_000L,
            markerCount = 0,
            nowWallMs = 1_000_000L,
        )
        assertTrue(spec.usesChronometer)
        assertTrue(spec.showWhen)
        assertFalse(spec.isPaused)
        assertEquals(995_000L, spec.whenMs)
        // 2026-12-28 bundle: no duplicate "Recording" body — the
        // chronometer alone carries the active state.
        assertEquals("", spec.contentText)
    }

    @Test
    fun markerCountsFormatCleanly() {
        assertEquals(
            "",
            meetingNotificationSpec(
                starting = false, paused = false, elapsedMs = 0L,
                markerCount = 0, nowWallMs = 1_000_000L,
            ).contentText,
        )
        assertEquals(
            "1 marker",
            meetingNotificationSpec(
                starting = false, paused = false, elapsedMs = 0L,
                markerCount = 1, nowWallMs = 1_000_000L,
            ).contentText,
        )
        assertEquals(
            "3 markers",
            meetingNotificationSpec(
                starting = false, paused = false, elapsedMs = 0L,
                markerCount = 3, nowWallMs = 1_000_000L,
            ).contentText,
        )
    }

    @Test
    fun pausedFreezesTheTimerAndHidesTheChronometer() {
        val spec = meetingNotificationSpec(
            starting = false,
            paused = true,
            elapsedMs = 90_000L,
            markerCount = 0,
            nowWallMs = 1_000_000L,
        )
        assertTrue(spec.isPaused)
        assertFalse(spec.usesChronometer)
        assertFalse(spec.showWhen)
        assertEquals("Paused · 01:30", spec.contentText)
    }

    @Test
    fun pausedKeepsTheMarkerSuffix() {
        val spec = meetingNotificationSpec(
            starting = false,
            paused = true,
            elapsedMs = 90_000L,
            markerCount = 2,
            nowWallMs = 1_000_000L,
        )
        assertEquals("Paused · 01:30 · 2 markers", spec.contentText)
        assertFalse(spec.usesChronometer)
        assertFalse(spec.showWhen)
    }
}