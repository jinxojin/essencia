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
}
