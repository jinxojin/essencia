package dev.essencia.mobile.capture

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Test

/** Finalized-draft cleanup (2026-12-28 pre-commit handout): the
 *  widget/notification Stop-and-save path deletes both the WAV and the
 *  markers sidecar after a successful core write, so no orphaned-draft
 *  banner fires on the next launch. Missing files are no-ops, never
 *  throws. */
class MeetingRecorderDraftCleanupTest {

    @Test
    fun deletesDraftAndSidecar() {
        val draft = File.createTempFile("meeting-draft-test", ".wav")
        val sidecar = File(draft.parentFile, "${draft.nameWithoutExtension}.markers.txt")
        draft.writeText("wav-bytes")
        sidecar.writeText("[00:01] Marker")
        MeetingRecorderService.deleteDraftFiles(draft)
        assertFalse("draft must be gone after cleanup", draft.exists())
        assertFalse("sidecar must be gone after cleanup", sidecar.exists())
    }

    @Test
    fun missingFilesAreNoOps() {
        val missing = File(
            System.getProperty("java.io.tmpdir"),
            "meeting-draft-missing-${System.nanoTime()}.wav",
        )
        // Must not throw: runCatching swallows the failed deletes.
        MeetingRecorderService.deleteDraftFiles(missing)
        assertFalse(missing.exists())
    }
}