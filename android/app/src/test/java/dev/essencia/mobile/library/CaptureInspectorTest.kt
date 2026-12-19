package dev.essencia.mobile.library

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
}
