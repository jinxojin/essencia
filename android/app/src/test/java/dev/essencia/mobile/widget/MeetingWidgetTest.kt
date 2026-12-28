package dev.essencia.mobile.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-0111 fast entry: the Meeting widget's pure rendering rules —
 *  idle/recording/paused state mapping, the frozen paused timer label,
 *  the plural-aware marker count line, and the Record-tap routing
 *  (direct service start only with the mic grant). No Robolectric: the
 *  provider itself only reads companion state and sets RemoteViews. */
class MeetingWidgetTest {

    @Test
    fun idleStateShowsOnlyTheRecordPill() {
        val state = meetingWidgetState(active = false, paused = false, elapsedMs = 0, markerCount = 0)
        assertFalse(state.showsRecordingDot)
        assertFalse(state.showsLiveTimer)
        assertFalse(state.showsPausedTimer)
        assertFalse(state.showsMarkerCount)
        assertEquals("Pause", state.toggleLabel)
        assertFalse(state.showsPlayIcon)
    }

    @Test
    fun recordingStateLightsDotAndRunsTheLiveTimer() {
        val state = meetingWidgetState(active = true, paused = false, elapsedMs = 65_000, markerCount = 2)
        assertTrue(state.showsRecordingDot)
        assertTrue(state.showsLiveTimer)
        assertFalse(state.showsPausedTimer)
        assertTrue(state.showsMarkerCount)
        assertEquals("Pause", state.toggleLabel)
        assertFalse(state.showsPlayIcon)
        assertEquals("2 markers", meetingMarkerCountLabel(2))
        assertEquals("1 marker", meetingMarkerCountLabel(1))
        assertEquals("", meetingMarkerCountLabel(0))
    }

    @Test
    fun pausedStateFreezesTheTimerAndFlipsTheToggle() {
        val state = meetingWidgetState(active = true, paused = true, elapsedMs = 90_000, markerCount = 0)
        // No dot while paused: the live indicator never misleads.
        assertFalse(state.showsRecordingDot)
        assertFalse(state.showsLiveTimer)
        assertTrue(state.showsPausedTimer)
        assertFalse(state.showsMarkerCount)
        assertEquals("Resume", state.toggleLabel)
        assertTrue(state.showsPlayIcon)
        assertEquals("01:30 Paused", meetingPausedTimerLabel(90_000))
    }

    @Test
    fun recordTapStartsTheServiceDirectlyOnlyWithTheMicGrant() {
        // The grant check is unconditional (minSdk 31): a denied grant
        // routes the tap to the app, which asks and then starts.
        assertTrue(meetingWidgetRecordStartsDirectly(true))
        assertFalse(meetingWidgetRecordStartsDirectly(false))
    }
}