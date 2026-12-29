package dev.essencia.mobile.widget

import dev.essencia.mobile.R
import dev.essencia.mobile.theme.EssenciaIconPack
import dev.essencia.mobile.theme.EssenciaIcons
import dev.essencia.mobile.theme.UiIcon
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure unit tests for [MeetingWidgetProvider] rendering rules. */
class MeetingWidgetTest {

    @Test
    fun idleStateShowsOnlyStart() {
        val state = meetingWidgetState(active = false, paused = false, elapsedMs = 0, markerCount = 0)
        assertFalse(state.showsStatusDot)
        assertFalse(state.showsRecordingDot)
        assertFalse(state.showsLiveTimer)
        assertFalse(state.showsPausedTimer)
        assertFalse(state.showsMarkerCount)
    }

    @Test
    fun recordingStateShowsDotLiveTimerAndPause() {
        val state = meetingWidgetState(active = true, paused = false, elapsedMs = 65_000, markerCount = 2)
        assertTrue(state.showsStatusDot)
        assertTrue(state.showsRecordingDot)
        assertTrue(state.showsLiveTimer)
        assertFalse(state.showsPausedTimer)
        assertTrue(state.showsMarkerCount)
        assertEquals("Pause", state.toggleLabel)
        assertFalse(state.showsPlayIcon)
    }

    @Test
    fun pausedStateDimsDotFreezesTimerAndShowsResume() {
        val state = meetingWidgetState(active = true, paused = true, elapsedMs = 90_000, markerCount = 0)
        assertTrue(state.showsStatusDot)
        assertFalse(state.showsRecordingDot)
        assertFalse(state.showsLiveTimer)
        assertTrue(state.showsPausedTimer)
        assertFalse(state.showsMarkerCount)
        assertEquals("Resume", state.toggleLabel)
        assertTrue(state.showsPlayIcon)
    }

    @Test
    fun recordStartsDirectlyOnlyWithMicPermission() {
        assertTrue(meetingWidgetRecordStartsDirectly(true))
        assertFalse(meetingWidgetRecordStartsDirectly(false))
    }

    @Test
    fun statusLabelCoversAllPausedAndMarkerCombinations() {
        assertEquals("REC", meetingWidgetStatusLabel(paused = false, markerCount = 0))
        assertEquals("1 MARK", meetingWidgetStatusLabel(paused = false, markerCount = 1))
        assertEquals("3 MARKS", meetingWidgetStatusLabel(paused = false, markerCount = 3))
        assertEquals("PAUSED", meetingWidgetStatusLabel(paused = true, markerCount = 0))
        assertEquals("PAUSED · 1 MARK", meetingWidgetStatusLabel(paused = true, markerCount = 1))
        assertEquals("PAUSED · 4 MARKS", meetingWidgetStatusLabel(paused = true, markerCount = 4))
        assertEquals("01:05", meetingTimerLabel(65_000))
    }

    @Test
    fun tintColorResourcesMatchStateAndAdr0097() {
        assertEquals(R.color.widget_due_error, meetingWidgetDotColorRes(paused = false))
        assertEquals(R.color.widget_muted, meetingWidgetDotColorRes(paused = true))
        assertEquals(R.color.widget_title, meetingWidgetTimerColorRes(paused = false))
        assertEquals(R.color.widget_muted, meetingWidgetTimerColorRes(paused = true))
        assertEquals(R.color.widget_muted, meetingWidgetStatusColorRes(paused = false, markerCount = 0))
        assertEquals(
            R.color.widget_marker_accent,
            meetingWidgetStatusColorRes(paused = false, markerCount = 2),
        )
        assertEquals(R.color.widget_muted, meetingWidgetStatusColorRes(paused = true, markerCount = 2))
        assertEquals(
            R.color.widget_voice_icon,
            meetingWidgetHighlightColorRes(paused = false, alreadyMarkedAtCurrentSecond = true),
        )
        assertEquals(
            R.color.widget_voice_icon,
            meetingWidgetHighlightColorRes(paused = true, alreadyMarkedAtCurrentSecond = false),
        )
        assertEquals(
            R.color.widget_muted,
            meetingWidgetHighlightColorRes(paused = true, alreadyMarkedAtCurrentSecond = true),
        )
        assertEquals(R.color.widget_title, meetingWidgetReelsColorRes(paused = false))
        assertEquals(R.color.widget_muted, meetingWidgetReelsColorRes(paused = true))
    }

    @Test
    fun tickRunsOnlyWhileRecordingWithAWidgetOnScreen() {
        assertTrue(meetingWidgetTickAllowed(true, false, true, true))
        assertFalse(meetingWidgetTickAllowed(true, true, true, true))
        assertFalse(meetingWidgetTickAllowed(true, false, false, true))
        assertFalse(meetingWidgetTickAllowed(true, false, true, false))
        assertFalse(meetingWidgetTickAllowed(false, false, true, true))
    }

    @Test
    fun glyphsFollowTheSavedIconPack() {
        assertEquals(
            R.drawable.widget_tape_reels,
            meetingWidgetGlyphResource(EssenciaIconPack.Classic, MeetingWidgetGlyph.Reels),
        )
        assertEquals(
            R.drawable.widget_tape_reels_dot,
            meetingWidgetGlyphResource(EssenciaIconPack.DotMatrix, MeetingWidgetGlyph.Reels),
        )
        assertEquals(
            R.drawable.widget_meeting_mark,
            meetingWidgetGlyphResource(EssenciaIconPack.Classic, MeetingWidgetGlyph.Mark),
        )
        assertEquals(
            R.drawable.widget_meeting_stop_dot,
            meetingWidgetGlyphResource(EssenciaIconPack.DotMatrix, MeetingWidgetGlyph.Stop),
        )
        assertEquals(
            EssenciaIcons.resource(EssenciaIconPack.Classic, UiIcon.Play),
            meetingWidgetGlyphResource(EssenciaIconPack.Classic, MeetingWidgetGlyph.Play),
        )
        assertEquals(
            EssenciaIcons.resource(EssenciaIconPack.DotMatrix, UiIcon.Pause),
            meetingWidgetGlyphResource(EssenciaIconPack.DotMatrix, MeetingWidgetGlyph.Pause),
        )
    }
}
