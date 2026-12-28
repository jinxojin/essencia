package dev.essencia.mobile.sync

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * F2 last-sync summary (Slice 7a): the Settings > Sync readout keeps
 * one concise phrase per outcome — success, cancel, or a failure reason
 * with the peer-unreachable fallback.
 */
class LastSyncSummaryTest {

    private fun outcome(
        attempted: Int = 1,
        succeeded: Int = 1,
        cancelled: Boolean = false,
        lastError: String? = null,
    ) = MultiPeerSyncOutcome(
        attemptedPeers = attempted,
        succeededPeers = succeeded,
        applied = 0L,
        blobsReceived = 0L,
        cancelled = cancelled,
        lastError = lastError,
    )

    @Test
    fun successCancelAndFailureSummaries() {
        assertEquals("Synced", formatLastSyncSummary(outcome()))
        assertEquals("Sync cancelled", formatLastSyncSummary(outcome(cancelled = true)))
        assertEquals(
            "Failed · no paired device",
            formatLastSyncSummary(outcome(attempted = 0)),
        )
        assertEquals(
            "Failed · peer unreachable",
            formatLastSyncSummary(outcome(succeeded = 0)),
        )
        // A blank error falls back to the peer-unreachable phrase.
        assertEquals(
            "Failed · peer unreachable",
            formatLastSyncSummary(outcome(succeeded = 0, lastError = "  ")),
        )
        assertEquals(
            "Failed · connection refused",
            formatLastSyncSummary(outcome(succeeded = 0, lastError = "connection refused")),
        )
    }

    @Test
    fun sanitizerStripsTransportWrappersAndWhitespace() {
        // Raw `text=` wrappers (UniFFI/transport display forms) come
        // off so the honest reason never clips mid-key.
        assertEquals("connection refused", sanitizeSyncSummary("text=connection refused"))
        assertEquals("connection refused", sanitizeSyncSummary("text=\"connection refused\""))
        assertEquals("connection refused", sanitizeSyncSummary("  text= connection refused "))
        assertEquals("connection refused", sanitizeSyncSummary("text=text=connection refused"))
        // Excess whitespace collapses; plain summaries pass through.
        assertEquals("peer unreachable now", sanitizeSyncSummary("peer \n unreachable\t now"))
        assertEquals("Synced", sanitizeSyncSummary("Synced"))
        // A wrapper-only summary sanitizes to blank — callers substitute
        // their own fallback phrase (formatLastSyncSummary does).
        assertEquals("", sanitizeSyncSummary("text="))
    }

    @Test
    fun failureSummarySanitizesTheLastError() {
        assertEquals(
            "Failed · connection refused",
            formatLastSyncSummary(outcome(succeeded = 0, lastError = "text=connection refused")),
        )
        // A wrapper-only error falls back to the peer-unreachable phrase.
        assertEquals(
            "Failed · peer unreachable",
            formatLastSyncSummary(outcome(succeeded = 0, lastError = "text=")),
        )
    }
}