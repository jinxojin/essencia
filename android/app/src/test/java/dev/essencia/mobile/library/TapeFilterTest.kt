package dev.essencia.mobile.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.essencia_core.CaptureFfi

/**
 * Tape filter helpers (ADR-0111 Slice 5, Tape Mode slice 3): the
 * Library pill matches the invariant tag — canonical `tape` or legacy
 * `meeting` — case-insensitively (the store normalizes tags to lowercase
 * either way), and the filter's pagination stops only once the
 * workspace-wide count is known and matched — never on loaded pages
 * alone.
 */
class TapeFilterTest {

    private fun note(tags: List<String>) = CaptureFfi(
        id = "cap-meeting-1",
        sourceId = "mobile",
        kind = "voice",
        title = "Phase 1 review",
        summary = "",
        body = "",
        createdAt = null,
        audioPath = null,
        audioAsset = null,
        audioDuration = null,
        transcript = null,
        imageCaption = null,
        imageAsset = null,
        aiStatus = "idle",
        aiDiscardedImage = false,
        tags = tags,
        aiHlc = "",
        aiOriginDevice = "",
        links = emptyList(),
        collectionIds = emptyList(),
        trashedAt = null,
        hlc = "",
        originDevice = "dev",
        deleted = false,
    )

    @Test
    fun tapeTagMatchesBothSpellingsCaseInsensitively() {
        // Canonical `tape` spelling (Tape Mode slice 3).
        assertTrue(isTapeNote(note(listOf("tape"))))
        assertTrue(isTapeNote(note(listOf("Tape"))))
        assertTrue(isTapeNote(note(listOf("notes", "tape"))))
        // Legacy `meeting` spelling stays read-compatible.
        assertTrue(isTapeNote(note(listOf("meeting"))))
        assertTrue(isTapeNote(note(listOf("Meeting"))))
        assertTrue(isTapeNote(note(listOf("notes", "meeting"))))
        // Near-miss tags are not tape captures.
        assertFalse(isTapeNote(note(listOf("meetings"))))
        assertFalse(isTapeNote(note(listOf("tapes"))))
        assertFalse(isTapeNote(note(listOf("notes"))))
        assertFalse(isTapeNote(note(emptyList())))
    }

    @Test
    fun completeOnlyWhenWorkspaceCountKnownAndMatched() {
        // Count not loaded yet: never settle on the first page.
        assertFalse(tapesComplete(expectedCount = null, loadedMatches = 5))
        // Matched / overshoot (count stale low): complete.
        assertTrue(tapesComplete(expectedCount = 3, loadedMatches = 3))
        assertTrue(tapesComplete(expectedCount = 3, loadedMatches = 4))
        assertTrue(tapesComplete(expectedCount = 0, loadedMatches = 0))
        // Members may still hide on older pages: keep loading.
        assertFalse(tapesComplete(expectedCount = 3, loadedMatches = 2))
    }

    @Test
    fun kindFilterTogglesOffOnReselectAndSwitchesCleanly() {
        assertEquals(
            "note",
            toggleLibraryKindFilter(
                currentFilter = null,
                tappedKind = "note",
                otherFilterActive = false,
            ),
        )
        assertNull(
            toggleLibraryKindFilter(
                currentFilter = "note",
                tappedKind = "note",
                otherFilterActive = false,
            ),
        )
        assertEquals(
            "voice",
            toggleLibraryKindFilter(
                currentFilter = "note",
                tappedKind = "voice",
                otherFilterActive = false,
            ),
        )
        assertEquals(
            "note",
            toggleLibraryKindFilter(
                currentFilter = "note",
                tappedKind = "note",
                otherFilterActive = true,
            ),
        )
    }
}