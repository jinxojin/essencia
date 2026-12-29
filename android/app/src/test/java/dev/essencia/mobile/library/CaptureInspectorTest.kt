package dev.essencia.mobile.library

import dev.essencia.mobile.home.ProcessingStage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-0020: Process shows only while needed — never for a completed
 *  capture, always while processing or not yet completed. */
class CaptureInspectorTest {

    @Test
    fun completedCaptureHidesProcess() {
        assertFalse(inspectorNeedsProcess("completed", processing = false))
        assertFalse(inspectorNeedsProcess("COMPLETED", processing = false))
    }

    @Test
    fun unprocessedCaptureShowsProcess() {
        assertTrue(inspectorNeedsProcess("idle", processing = false))
        // Fallback results can be upgraded by a retry with an engine.
        assertTrue(inspectorNeedsProcess("fallback", processing = false))
        assertTrue(inspectorNeedsProcess("", processing = false))
    }

    @Test
    fun processingCaptureShowsBusyProcess() {
        assertTrue(inspectorNeedsProcess("processing", processing = true))
        assertTrue(inspectorNeedsProcess("completed", processing = true))
        assertTrue(inspectorNeedsProcess("idle", processing = true))
    }

    @Test
    fun restorePillNeedsDiscardFlagAndPreservedBlob() {
        // Hidden + blob on disk -> pill shown.
        assertTrue(inspectorShowsRestorePill(aiDiscarded = true, blobFile = java.io.File("blob")))
        // Never discarded -> no pill, blob irrelevant.
        assertFalse(inspectorShowsRestorePill(aiDiscarded = false, blobFile = java.io.File("blob")))
        // Preserved blob missing (deleted elsewhere) -> nothing to
        // restore, so no pill even while flagged.
        assertFalse(inspectorShowsRestorePill(aiDiscarded = true, blobFile = null))
    }

    @Test
    fun stageLineRendersLabelAndCounter() {
        assertEquals(
            "Transcribing 3/12",
            inspectorStageLine(ProcessingStage("c1", "transcribe", 3, 12)),
        )
        // Tape Mode slice 1 classify stage.
        assertEquals(
            "Classifying 1/1",
            inspectorStageLine(ProcessingStage("c1", "classify", 1, 1)),
        )
        assertEquals(
            "Summarizing sections 1/4",
            inspectorStageLine(ProcessingStage("c1", "map", 1, 4)),
        )
        assertEquals(
            "Assembling summary 1/1",
            inspectorStageLine(ProcessingStage("c1", "reduce", 1, 1)),
        )
        // A missing counter degrades to the bare label.
        assertEquals(
            "Assembling summary",
            inspectorStageLine(ProcessingStage("c1", "reduce", 0, 0)),
        )
    }

    @Test
    fun markerRowsNeedTapeTagBodyAndPlayableAudio() {
        val body = "[01:05] Ship Phase 1"
        // Canonical `tape` tag + parsed markers + audio -> rows shown.
        assertTrue(
            inspectorShowsMarkers(listOf("tape", "work"), body, hasPlayableAudio = true),
        )
        // Legacy `meeting` spelling stays read-compatible.
        assertTrue(
            inspectorShowsMarkers(listOf("meeting", "work"), body, hasPlayableAudio = true),
        )
        // No tape tag -> never rows, whatever the body holds.
        assertFalse(inspectorShowsMarkers(listOf("work"), body, hasPlayableAudio = true))
        // No playable audio -> no player to jump, no rows.
        assertFalse(inspectorShowsMarkers(listOf("tape"), body, hasPlayableAudio = false))
        // Tape tag but no parsed marker lines -> no rows.
        assertFalse(inspectorShowsMarkers(listOf("tape"), "plain prose", hasPlayableAudio = true))
    }
}
