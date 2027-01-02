package dev.essencia.mobile.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriptTurnsTest {

    @Test
    fun parsesMmSsAndHMmSsTimestamps() {
        val raw = """
            [00:00] Opening remarks.
            [01:05] First agenda item.
            [1:02:03] Late wrap-up.
        """.trimIndent()

        val turns = parseTranscriptTurns(raw)
        assertEquals(3, turns.size)

        assertEquals(0L, turns[0].timestampMs)
        assertEquals("00:00", turns[0].timestampLabel)
        assertNull(turns[0].speaker)
        assertEquals("Opening remarks.", turns[0].text)
        assertEquals(65_000L, turns[0].endMs)

        assertEquals(65_000L, turns[1].timestampMs)
        assertEquals("01:05", turns[1].timestampLabel)
        assertEquals(3_723_000L, turns[1].endMs)

        assertEquals(3_723_000L, turns[2].timestampMs)
        assertEquals("1:02:03", turns[2].timestampLabel)
        assertEquals("Late wrap-up.", turns[2].text)
        assertNull(turns[2].endMs)
    }

    @Test
    fun parsesSpeakerAttributedLinesAndRejectsProseColons() {
        val raw = """
            [00:02] Alice Chen: Let's ship today.
            [00:10] Note: https://example.com/spec is updated.
            [00:20] This is a very long prose prefix with more than five words: keep it plain.
            [00:30] Wait, really: keep this plain too.
            [00:40] Bob: Sounds good.
        """.trimIndent()

        val turns = parseTranscriptTurns(raw)
        assertEquals(5, turns.size)

        assertEquals("Alice Chen", turns[0].speaker)
        assertEquals("Let's ship today.", turns[0].text)

        assertEquals("Note", turns[1].speaker)
        assertEquals("https://example.com/spec is updated.", turns[1].text)

        assertNull(turns[2].speaker)
        assertTrue(turns[2].text.startsWith("This is a very long"))

        assertNull(turns[3].speaker)
        assertTrue(turns[3].text.startsWith("Wait, really:"))

        assertEquals("Bob", turns[4].speaker)
        assertEquals("Sounds good.", turns[4].text)
    }

    @Test
    fun rejectsUrlsAndPunctuationInSpeakerPrefix() {
        val raw = """
            [00:00] https://example.com: link text
            [00:05] Dr. Smith: hello
            [00:10] [Team]: hi
            [00:15] Ready?: yes
        """.trimIndent()

        val turns = parseTranscriptTurns(raw)
        assertEquals(4, turns.size)
        turns.forEach { assertNull(it.speaker) }
    }

    @Test
    fun attachesContinuationLinesWithNewline() {
        val raw = """
            [00:00] Speaker A: First line.
            Second line continues here.
            Third line too.
            [00:12] Next turn.
        """.trimIndent()

        val turns = parseTranscriptTurns(raw)
        assertEquals(2, turns.size)
        assertEquals("First line.\nSecond line continues here.\nThird line too.", turns[0].text)
        assertEquals("Next turn.", turns[1].text)
    }

    @Test
    fun rejectsInvalidBracketsAndReturnsEmptyForPlainTranscript() {
        assertTrue(parseTranscriptTurns("Plain text without timestamps.").isEmpty())
        assertTrue(parseTranscriptTurns("[Music]\n[BLANK_AUDIO]\n[00:75] Bad seconds.").isEmpty())
        assertTrue(parseTranscriptTurns("[1:75:00] Bad minutes in H:MM:SS.").isEmpty())
        assertTrue(parseTranscriptTurns("   ").isEmpty())
    }

    @Test
    fun activeTurnIndexFindsHighestTurnAtOrBeforePosition() {
        val turns = parseTranscriptTurns(
            """
            [00:05] First
            [00:15] Second
            [00:30] Third
            """.trimIndent(),
        )
        assertNull(activeTranscriptTurnIndex(emptyList(), 10_000L))
        assertNull(activeTranscriptTurnIndex(turns, 4_999L))
        assertEquals(0, activeTranscriptTurnIndex(turns, 5_000L))
        assertEquals(0, activeTranscriptTurnIndex(turns, 14_999L))
        assertEquals(1, activeTranscriptTurnIndex(turns, 15_000L))
        assertEquals(2, activeTranscriptTurnIndex(turns, 99_000L))
    }
}
