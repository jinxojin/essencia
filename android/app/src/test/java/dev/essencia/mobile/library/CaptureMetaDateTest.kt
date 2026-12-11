package dev.essencia.mobile.library

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

/** Card meta stamp: capture time within 24h, date beyond it; ISO
 *  created_at preferred, HLC epoch-ms fallback. Expected strings are
 *  built in the system zone, matching the production formatter. */
class CaptureMetaDateTest {

    private val zone: ZoneId = ZoneId.systemDefault()
    private val captured: Instant =
        LocalDateTime.of(2026, 12, 11, 9, 5).atZone(zone).toInstant()

    private fun expectedTime(): String =
        DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)
            .format(LocalDateTime.ofInstant(captured, zone))

    private fun expectedDate(): String =
        DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH)
            .format(LocalDateTime.ofInstant(captured, zone))

    @Test
    fun within24HoursShowsCaptureTime() {
        val iso = captured.toString()
        assertEquals(expectedTime(), captureCardMetaDate(iso, now = captured.plusSeconds(3600)))
        // Just inside the window still shows the time.
        assertEquals(
            expectedTime(),
            captureCardMetaDate(iso, now = captured.plusSeconds(24 * 3600 - 1)),
        )
    }

    @Test
    fun atAndBeyond24HoursShowsDate() {
        val iso = captured.toString()
        assertEquals(
            expectedDate(),
            captureCardMetaDate(iso, now = captured.plusSeconds(24 * 3600)),
        )
        assertEquals(
            expectedDate(),
            captureCardMetaDate(iso, now = captured.plusSeconds(9 * 24 * 3600L)),
        )
    }

    @Test
    fun futureStampShowsDateNotTime() {
        val iso = captured.toString()
        assertEquals(expectedDate(), captureCardMetaDate(iso, now = captured.minusSeconds(60)))
    }

    @Test
    fun hlcFallbackUsesEpochMs() {
        val hlc = "%016x".format(captured.toEpochMilli())
        assertEquals(
            expectedTime(),
            captureCardMetaDate(null, hlc, now = captured.plusSeconds(60)),
        )
        assertEquals(
            expectedDate(),
            captureCardMetaDate("", hlc, now = captured.plusSeconds(48 * 3600L)),
        )
    }

    @Test
    fun unparseableStampIsEmpty() {
        assertEquals("", captureCardMetaDate(null, "", now = captured))
        assertEquals("", captureCardMetaDate("not-a-date", "zzzz", now = captured))
    }
}
