package dev.essencia.mobile.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Collection Markdown share helpers (2026-12-21): the inline/file
 * staging boundary and the share filename's slug + path safety.
 */
class ShareCollectionTest {

    @Test
    fun stagingBoundaryIsInclusiveAtSixtyFourKiB() {
        assertFalse(shouldStageCollectionAsFile(0))
        assertFalse(
            shouldStageCollectionAsFile(COLLECTION_INLINE_SHARE_MAX_BYTES),
        )
        assertTrue(
            shouldStageCollectionAsFile(COLLECTION_INLINE_SHARE_MAX_BYTES + 1),
        )
    }

    @Test
    fun slugIsAsciiCollapsedAndCapped() {
        assertEquals("team-lunch.md", collectionShareFileName("Team Lunch!", "abcdef1234567890"))
        assertEquals("a-b.md", collectionShareFileName("  --A  B-- ", "abcdef1234567890"))
        // 48-char cap on the slug, extension appended after.
        val longName = collectionShareFileName("x".repeat(100), "abcdef1234567890")
        assertEquals(48 + ".md".length, longName.length)
        assertTrue(longName.startsWith("x"))
        assertTrue(longName.endsWith(".md"))
    }

    @Test
    fun hostileNamesFallBackAndNeverBreakThePath() {
        // Names that sanitize to nothing fall back to the id slug.
        assertEquals(
            "collection-abcdef12.md",
            collectionShareFileName("日本語", "abcdef1234567890"),
        )
        assertEquals(
            "collection-abcdef12.md",
            collectionShareFileName("", "abcdef1234567890"),
        )
        assertEquals(
            "collection-abcdef12.md",
            collectionShareFileName("///", "abcdef1234567890"),
        )
        // Path-hostile input sanitizes to a safe slug — never a
        // separator, dot-run, or absolute path in the staged name.
        val escaped = collectionShareFileName("../../etc/passwd", "abcdef1234567890")
        assertEquals("etc-passwd.md", escaped)
        assertFalse(escaped.contains("/"))
        assertFalse(escaped.contains(".."))
        assertFalse(escaped.contains("\\"))
    }
}