package dev.essencia.mobile.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure marker formatting/parsing (ADR-0111 Phase 1 Slice B): the
 *  `[MM:SS] label` sidecar/body format, the MM:SS vs H:MM:SS rollover,
 *  and the tolerant line parser the inspector rows use. */
class TapeMarkersTest {

    @Test
    fun timestampRollsOverAtOneHour() {
        assertEquals("00:00", formatTapeTimestamp(0))
        assertEquals("00:27", formatTapeTimestamp(27_999))
        assertEquals("01:05", formatTapeTimestamp(65_000))
        assertEquals("59:59", formatTapeTimestamp(3_599_000))
        // One hour and above: H:MM:SS, hours not zero-padded.
        assertEquals("1:00:00", formatTapeTimestamp(3_600_000))
        assertEquals("1:01:01", formatTapeTimestamp(3_661_000))
        assertEquals("2:30:00", formatTapeTimestamp(9_000_000))
        // Negative clocks clamp to zero, never render "-" signs.
        assertEquals("00:00", formatTapeTimestamp(-5_000))
    }

    @Test
    fun markerLineRendersStampAndLabel() {
        assertEquals(
            "[01:05] Ship Phase 1",
            formatMarkerLine(TapeMarker("m0", 65_000, "Ship Phase 1")),
        )
        // Blank labels keep the bare stamp (no trailing space).
        assertEquals(
            "[00:00]",
            formatMarkerLine(TapeMarker("m1", 0, "   ")),
        )
    }

    @Test
    fun bodyJoinsOneLinePerMarker() {
        val body = formatMarkersBody(
            listOf(
                TapeMarker("m0", 65_000, "Ship Phase 1"),
                TapeMarker("m1", 3_661_000, "Follow up"),
            ),
        )
        assertEquals("[01:05] Ship Phase 1\n[1:01:01] Follow up", body)
        assertEquals("", formatMarkersBody(emptyList()))
    }

    @Test
    fun parserReadsBothStampShapesAndSkipsOtherLines() {
        val markers = parseTimestampMarkers(
            """
            [01:05] Ship Phase 1
            free prose stays skipped
            [1:01:01] Follow up
            [00:00]
            """.trimIndent(),
        )
        assertEquals(3, markers.size)
        assertEquals(65_000, markers[0].timestampMs)
        assertEquals("Ship Phase 1", markers[0].label)
        assertEquals(3_661_000, markers[1].timestampMs)
        assertEquals("Follow up", markers[1].label)
        assertEquals(0, markers[2].timestampMs)
        assertEquals("", markers[2].label)
        // Ids are positional per line index, stable for list keys.
        assertEquals(listOf("m0", "m2", "m3"), markers.map { it.id })
    }

    @Test
    fun parseRoundTripsFormattedBody() {
        val markers = listOf(
            TapeMarker("m0", 0, "Kick-off"),
            TapeMarker("m1", 754_000, "Budget review"),
            TapeMarker("m2", 7_265_000, "Wrap up"),
        )
        val body = formatMarkersBody(markers)
        val reparsed = parseTimestampMarkers(body)
        assertEquals(markers.map { it.timestampMs to it.label }, reparsed.map { it.timestampMs to it.label })
        assertTrue(reparsed.all { it.label.isNotBlank() })
    }

    @Test
    fun bodyRenderSkipsMarkerLines() {
        // 2026-12-28 on-device handout: the inspector shows the takes
        // as time pills, so the body render drops the plain marker
        // lines while every other line survives untouched.
        val body = """
            Key decisions:
            - None
            [00:41] Marker
            [01:02:03] Music
            Open items:
            - Review the draft
        """.trimIndent()
        assertEquals(
            """
                Key decisions:
                - None
                Open items:
                - Review the draft
            """.trimIndent(),
            bodyWithoutMarkerLines(body),
        )
        // A body with no marker lines renders unchanged.
        assertEquals("Plain note.", bodyWithoutMarkerLines("Plain note."))
        // All-marker body renders empty (the pills carry everything).
        assertEquals("", bodyWithoutMarkerLines("[00:41] Marker\n[00:44] Marker"))
    }
}