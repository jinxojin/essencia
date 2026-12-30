package dev.essencia.mobile.library

import dev.essencia.mobile.capture.formatMeetingTimestamp
import dev.essencia.mobile.home.ProcessingStage
import dev.essencia.mobile.search.AskTurn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    @Test
    fun parseInspectorSummaryBlocksSplitsTapeSummary() {
        val blocks = parseInspectorSummaryBlocks(
            "A tape of the review.\n\n" +
                "Key decisions:\n- Ship the beta\n- Freeze scope\n\n" +
                "Highlights:\n- Zero regressions",
        )
        assertEquals(
            listOf(
                InspectorSummaryBlock.Paragraph("A tape of the review."),
                InspectorSummaryBlock.Heading("Key decisions:"),
                InspectorSummaryBlock.Bullet("Ship the beta"),
                InspectorSummaryBlock.Bullet("Freeze scope"),
                InspectorSummaryBlock.Heading("Highlights:"),
                InspectorSummaryBlock.Bullet("Zero regressions"),
            ),
            blocks,
        )
    }

    @Test
    fun parseInspectorSummaryBlocksKeepsPlainAndMultiParagraphSummaries() {
        assertEquals(
            listOf(InspectorSummaryBlock.Paragraph("One paragraph, no structure.")),
            parseInspectorSummaryBlocks("One paragraph, no structure."),
        )
        assertEquals(
            listOf(
                InspectorSummaryBlock.Paragraph("First para."),
                InspectorSummaryBlock.Paragraph("Second para."),
            ),
            parseInspectorSummaryBlocks("First para.\n\nSecond para."),
        )
    }

    @Test
    fun parseInspectorSummaryBlocksIgnoresMidSentenceColonsAndBold() {
        // A mid-sentence colon, a **bold** line, and a colon line whose
        // next non-blank line is prose all stay plain paragraphs.
        assertEquals(
            listOf(
                InspectorSummaryBlock.Paragraph("We met: discussed."),
                InspectorSummaryBlock.Paragraph("**Bold note**"),
                InspectorSummaryBlock.Paragraph("Still prose."),
            ),
            parseInspectorSummaryBlocks("We met: discussed.\n\n**Bold note**\n\nStill prose."),
        )
        assertEquals(
            listOf(InspectorSummaryBlock.Paragraph("Note:\nstill prose, not bullets.")),
            parseInspectorSummaryBlocks("Note:\nstill prose, not bullets."),
        )
    }

    @Test
    fun parseInspectorSummaryBlocksCustomShortHeadingBeforeBullet() {
        assertEquals(
            listOf(
                InspectorSummaryBlock.Heading("Decisions:"),
                InspectorSummaryBlock.Bullet("Ship it"),
                InspectorSummaryBlock.Heading("More:"),
                InspectorSummaryBlock.Bullet("Also ship"),
            ),
            parseInspectorSummaryBlocks("Decisions:\n- Ship it\n\nMore:\n- Also ship"),
        )
    }

    @Test
    fun inspectorUserNotesStripsMarkersAndEmbeddedTranscript() {
        val notes = inspectorUserNotes(
            "[00:12] Intro\nTalked about the plan.\n\nTranscript: Remember the headlamp.",
            "Remember the headlamp.",
            hasMarkers = true,
        )
        assertEquals("Talked about the plan.", notes)
    }

    @Test
    fun inspectorUserNotesKeepsRegularVoiceAndTypedNotes() {
        // Voice-only capture: body == transcript -> no duplicate body.
        assertEquals(
            "",
            inspectorUserNotes("Remember the headlamp.", "Remember the headlamp.", hasMarkers = false),
        )
        // Typed notes stay; the embedded transcript duplicate leaves.
        assertEquals(
            "Check weather.",
            inspectorUserNotes(
                "Check weather.\n\nTranscript: Remember the headlamp.",
                "Remember the headlamp.",
                hasMarkers = false,
            ),
        )
        // Marker lines only strip when the pill row shows them.
        assertEquals(
            "[00:12] Intro",
            inspectorUserNotes("[00:12] Intro", null, hasMarkers = false),
        )
    }

    @Test
    fun displayMarkersCollapseDuplicateSameSecondTakes() {
        // Legacy pre-patch bodies can carry twin `[MM:SS]` lines in one
        // second: display collapses to a single pill per formatted
        // timestamp (first wins) while distinct timestamps keep body
        // order; the stored body itself is never touched.
        val body = "[00:05] First take\n[00:05] Duplicate label\n" +
            "[01:20] Second take\n[02:00] Third take\n[01:20] Late repeat"
        val displayed = inspectorDisplayMarkers(body)
        assertEquals(
            listOf("00:05", "01:20", "02:00"),
            displayed.map { formatMeetingTimestamp(it.timestampMs) },
        )
        assertEquals("First take", displayed.first().label)
        assertEquals("Second take", displayed[1].label)
        assertEquals("Third take", displayed[2].label)
        // The saved body keeps every line (display dedup only).
        assertEquals(5, body.lineSequence().count())
    }

    @Test
    fun askTabGuardNeedsAskTabAndHidesWhileEditingOrTrashed() {
        assertTrue(shouldShowInspectorAskTab(showAskTab = true, editing = false, trashed = false))
        assertFalse(shouldShowInspectorAskTab(showAskTab = true, editing = true, trashed = false))
        assertFalse(shouldShowInspectorAskTab(showAskTab = true, editing = false, trashed = true))
        assertFalse(shouldShowInspectorAskTab(showAskTab = false, editing = false, trashed = false))
    }

    @Test
    fun tapeAskIdleEmptyStateShowsHintOnly() {
        val display = deriveTapeAskDisplayState(TapeAskUiState())
        assertTrue(display.showEmptyHint)
        assertNull(display.inFlightQuestion)
        assertNull(display.standaloneAnswer)
        assertFalse(display.showThinking)
    }

    @Test
    fun tapeAskGeneratingBeforeFirstTokenShowsThinking() {
        val display = deriveTapeAskDisplayState(
            TapeAskUiState(phase = TapeAskPhase.Generating, question = "When do we ship?"),
        )
        assertEquals("When do we ship?", display.inFlightQuestion)
        assertNull(display.standaloneAnswer)
        assertTrue(display.showThinking)
        assertFalse(display.showEmptyHint)
    }

    @Test
    fun tapeAskWaitingForProcessingHidesThinking() {
        val display = deriveTapeAskDisplayState(
            TapeAskUiState(
                phase = TapeAskPhase.Generating,
                question = "When do we ship?",
                waitingForProcessing = true,
            ),
        )
        assertEquals("When do we ship?", display.inFlightQuestion)
        assertFalse(display.showThinking)
        assertFalse(display.showEmptyHint)
    }

    @Test
    fun tapeAskStreamingKeepsQuestionAbovePartialAnswer() {
        val display = deriveTapeAskDisplayState(
            TapeAskUiState(
                phase = TapeAskPhase.Generating,
                question = "When do we ship?",
                answer = "Ship Friday.",
            ),
        )
        assertEquals("When do we ship?", display.inFlightQuestion)
        assertEquals("Ship Friday.", display.standaloneAnswer)
        assertFalse(display.showThinking)
        assertFalse(display.showEmptyHint)
    }

    @Test
    fun tapeAskSettledAnswerAlreadyInTurnsIsNotDuplicated() {
        val turn = AskTurn(question = "When do we ship?", answer = "Ship Friday.")
        val display = deriveTapeAskDisplayState(
            TapeAskUiState(
                phase = TapeAskPhase.Answered,
                question = "When do we ship?",
                answer = "Ship Friday.",
                turns = listOf(turn),
            ),
        )
        assertNull(display.inFlightQuestion)
        assertNull(display.standaloneAnswer)
        assertFalse(display.showThinking)
        assertFalse(display.showEmptyHint)
    }

    @Test
    fun tapeAskStoppedPartialAnswerStaysInTurns() {
        val turn = AskTurn(question = "When do we ship?", answer = "Ship ")
        val display = deriveTapeAskDisplayState(
            TapeAskUiState(
                phase = TapeAskPhase.Stopped,
                question = "When do we ship?",
                answer = "Ship ",
                turns = listOf(turn),
            ),
        )
        assertNull(display.inFlightQuestion)
        assertNull(display.standaloneAnswer)
        assertFalse(display.showEmptyHint)
    }

    @Test
    fun tapeAskFailedKeepsQuestionAboveError() {
        val display = deriveTapeAskDisplayState(
            TapeAskUiState(
                phase = TapeAskPhase.Failed,
                question = "When do we ship?",
                error = "Ask failed. Try again.",
            ),
        )
        assertEquals("When do we ship?", display.inFlightQuestion)
        assertNull(display.standaloneAnswer)
        assertFalse(display.showThinking)
        assertFalse(display.showEmptyHint)
    }

    @Test
    fun tapeAskStoppedBlankKeepsQuestionCard() {
        // Stopped before token 1: nothing entered turns, so the question
        // card must survive the stop instead of vanishing blank.
        val display = deriveTapeAskDisplayState(
            TapeAskUiState(
                phase = TapeAskPhase.Stopped,
                question = "When do we ship?",
                answer = "",
                turns = listOf(AskTurn(question = "Older question", answer = "Older answer")),
            ),
        )
        assertEquals("When do we ship?", display.inFlightQuestion)
        assertNull(display.standaloneAnswer)
        assertFalse(display.showThinking)
        assertFalse(display.showEmptyHint)
    }

    @Test
    fun tapeAskNoModelSuppressesIdleHint() {
        // No backend model: the no-model state owns the body — the idle
        // hint never shows (Pass 1.2 Ask Vault parity).
        assertFalse(
            deriveTapeAskDisplayState(TapeAskUiState(), hasModel = false).showEmptyHint,
        )
        // The controller's own NoModel phase suppresses it too.
        assertFalse(
            deriveTapeAskDisplayState(
                TapeAskUiState(phase = TapeAskPhase.NoModel),
            ).showEmptyHint,
        )
        // With a model, the idle hint still owns the empty body.
        assertTrue(deriveTapeAskDisplayState(TapeAskUiState()).showEmptyHint)
    }

    @Test
    fun tapeAskHasChatTracksTurnsAnswerAndError() {
        assertFalse(tapeAskHasChat(TapeAskUiState()))
        assertTrue(tapeAskHasChat(TapeAskUiState(turns = listOf(AskTurn("Q", "A")))))
        assertTrue(tapeAskHasChat(TapeAskUiState(answer = "A")))
        assertTrue(tapeAskHasChat(TapeAskUiState(error = "boom")))
        // Blank answer alone never reveals New.
        assertFalse(tapeAskHasChat(TapeAskUiState(answer = "   ")))
    }

    @Test
    fun tapeAskAnswerActionsHiddenOnNoModelEmptyHintAndGenerating() {
        val idle = TapeAskUiState()
        val idleDisplay = deriveTapeAskDisplayState(idle)
        assertFalse(tapeAskAnswerActionsAllowed(idle, idleDisplay, hasModel = true))
        assertFalse(tapeAskAnswerActionsAllowed(idle, idleDisplay, hasModel = false))

        val noModel = TapeAskUiState(phase = TapeAskPhase.NoModel)
        assertFalse(
            tapeAskAnswerActionsAllowed(
                noModel,
                deriveTapeAskDisplayState(noModel, hasModel = true),
                hasModel = true,
            ),
        )

        val generating = TapeAskUiState(
            phase = TapeAskPhase.Generating,
            question = "Q",
            answer = "partial",
            turns = listOf(AskTurn("Old", "Old answer")),
        )
        val generatingDisplay = deriveTapeAskDisplayState(generating)
        assertFalse(
            tapeAskAnswerActionsAllowed(generating, generatingDisplay, hasModel = true),
        )
        assertNull(tapeAskLatestSettledAnswer(generating, generatingDisplay))
    }

    @Test
    fun tapeAskLatestSettledAnswerUsesTurnsAndLiveStandaloneAnswer() {
        val settled = TapeAskUiState(
            phase = TapeAskPhase.Answered,
            question = "Newest",
            answer = "Newest answer",
            turns = listOf(
                AskTurn("Old", "Old answer"),
                AskTurn("Newest", "Newest answer"),
            ),
        )
        val settledDisplay = deriveTapeAskDisplayState(settled)
        assertTrue(tapeAskAnswerActionsAllowed(settled, settledDisplay, hasModel = true))
        assertEquals(
            "Newest answer",
            tapeAskLatestSettledAnswer(settled, settledDisplay),
        )
        val partialStop = TapeAskUiState(
            phase = TapeAskPhase.Stopped,
            question = "Q",
            answer = "Partial answer",
        )
        val partialDisplay = deriveTapeAskDisplayState(partialStop)
        assertEquals(
            "Partial answer",
            tapeAskLatestSettledAnswer(partialStop, partialDisplay),
        )
        val blank = TapeAskUiState(
            phase = TapeAskPhase.Answered,
            question = "Q",
            answer = "   ",
            turns = listOf(AskTurn("Q", "   ")),
        )
        assertNull(tapeAskLatestSettledAnswer(blank, deriveTapeAskDisplayState(blank)))
    }
}
