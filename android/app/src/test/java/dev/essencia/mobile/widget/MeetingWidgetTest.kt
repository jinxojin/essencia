package dev.essencia.mobile.widget

import dev.essencia.mobile.R
import dev.essencia.mobile.theme.EssenciaIconPack
import dev.essencia.mobile.theme.EssenciaIcons
import dev.essencia.mobile.theme.UiIcon
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.hypot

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

    // Orthogonal dot-matrix reels (2026-12-30 Pass 1 handout): the
    // idle-row emblem is exactly 51 dots on one uniform 3.00dp
    // Cartesian grid inside the 72x32 viewport — two 20-dot rings
    // centred at (18,16)/(54,16), two r=1.15 axles, and a 9-dot
    // bridge on row 8 (y=28). The XML is parsed straight from res/
    // (JVM test, working dir = android/app): each dot is one
    // `M{x},{y}a{r},{r} 0 1,0 {2r},0…` arc pair whose center is
    // (x + r, y).
    @Test
    fun dotMatrixReelsHave51SymmetricGridDots() {
        val xml = File("src/main/res/drawable/widget_tape_reels_dot.xml").readText()
        val arc = Regex("""M([-\d.]+),([-\d.]+)a([-\d.]+),""").findAll(xml)
        val dots = arc.map { m ->
            Triple(
                m.groupValues[1].toFloat() + m.groupValues[3].toFloat(),
                m.groupValues[2].toFloat(),
                m.groupValues[3].toFloat(),
            )
        }.toList()
        assertEquals(51, dots.size)
        // Exact horizontal mirror across x=36 (left ring <-> right ring,
        // axles and bridge symmetric about the midpoint).
        dots.forEach { (cx, cy, _) ->
            assertTrue(
                "missing horizontal mirror for ($cx,$cy)",
                dots.any { abs(it.first - (72f - cx)) < 0.01f && abs(it.second - cy) < 0.01f },
            )
        }
        // Exact vertical mirror across y=16 for every dot except the
        // 9 bridge dots, which sit on row 8 only by design.
        dots.filterNot { (cx, cy, _) -> abs(cy - 28f) < 0.01f && cx in 23.99f..48.01f }
            .forEach { (cx, cy, _) ->
                assertTrue(
                    "missing vertical mirror for ($cx,$cy)",
                    dots.any { abs(it.first - cx) < 0.01f && abs(it.second - (32f - cy)) < 0.01f },
                )
            }
        // Grid floor: no two centers closer than one 3.00dp grid step.
        for (i in dots.indices) {
            for (j in i + 1 until dots.size) {
                val d = hypot(
                    (dots[i].first - dots[j].first).toDouble(),
                    (dots[i].second - dots[j].second).toDouble(),
                )
                assertTrue("dots $i and $j are $d apart", d >= 2.99)
            }
        }
    }
}
