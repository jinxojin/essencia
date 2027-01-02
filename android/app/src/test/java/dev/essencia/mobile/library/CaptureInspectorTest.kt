package dev.essencia.mobile.library

import dev.essencia.mobile.capture.formatMeetingTimestamp
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.home.ProcessEngineAvailability
import dev.essencia.mobile.home.ProcessOverride
import dev.essencia.mobile.home.ProcessingStage
import dev.essencia.mobile.models.InferenceEngine
import dev.essencia.mobile.models.TapeKindPreference
import dev.essencia.mobile.search.AskTurn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Inspector processing action contract: completed captures offer a
 *  calm monochrome Reprocess split button; incomplete captures spend
 *  the sheet's single Execute on Process. */
class CaptureInspectorTest {

    @Test
    fun completedCaptureUsesReprocessSecondary() {
        assertEquals(InspectorProcessMode.Reprocess, inspectorProcessMode("completed"))
        assertEquals(InspectorProcessMode.Reprocess, inspectorProcessMode("COMPLETED"))
        assertEquals(
            EssenciaButtonVariant.Secondary,
            inspectorProcessVariant(InspectorProcessMode.Reprocess),
        )
    }

    @Test
    fun incompleteCaptureUsesProcessExecute() {
        for (status in listOf("idle", "fallback", "", "processing")) {
            assertEquals(status, InspectorProcessMode.Process, inspectorProcessMode(status))
        }
        assertEquals(
            EssenciaButtonVariant.Execute,
            inspectorProcessVariant(InspectorProcessMode.Process),
        )
    }

    @Test
    fun retranscribeToggleRequiresAudioAndNonBlankTranscript() {
        assertTrue(inspectorShowsRetranscribeToggle(hasAudio = true, transcript = "Hello team"))
        assertFalse(inspectorShowsRetranscribeToggle(hasAudio = false, transcript = "Hello team"))
        assertFalse(inspectorShowsRetranscribeToggle(hasAudio = true, transcript = null))
        assertFalse(inspectorShowsRetranscribeToggle(hasAudio = true, transcript = "   "))
    }

    @Test
    fun buildProcessOverrideDropsDefaultsAndGuardsHiddenControls() {
        assertEquals(
            ProcessOverride(),
            buildInspectorProcessOverride(
                selectedEngine = InferenceEngine.LLAMA_STABLE,
                activeEngine = InferenceEngine.LLAMA_STABLE,
                retranscribeAudio = true,
                showRetranscribeToggle = false,
                isTape = false,
                selectedTapeKind = TapeKindPreference.Lecture,
                defaultTapeKind = TapeKindPreference.Auto,
            ),
        )
        assertEquals(
            ProcessOverride(),
            buildInspectorProcessOverride(
                selectedEngine = InferenceEngine.LLAMA_STABLE,
                activeEngine = InferenceEngine.LLAMA_STABLE,
                retranscribeAudio = false,
                showRetranscribeToggle = true,
                isTape = true,
                selectedTapeKind = TapeKindPreference.Auto,
                defaultTapeKind = TapeKindPreference.Auto,
            ),
        )
        assertEquals(
            ProcessOverride(
                engine = InferenceEngine.CUSTOM_ENDPOINT,
                retranscribeAudio = true,
                tapeKindOverride = TapeKindPreference.Interview,
            ),
            buildInspectorProcessOverride(
                selectedEngine = InferenceEngine.CUSTOM_ENDPOINT,
                activeEngine = InferenceEngine.LLAMA_STABLE,
                retranscribeAudio = true,
                showRetranscribeToggle = true,
                isTape = true,
                selectedTapeKind = TapeKindPreference.Interview,
                defaultTapeKind = TapeKindPreference.Auto,
            ),
        )
    }

    @Test
    fun initialEngineSelectionPrefersReadyActiveOrFallsBackToReady() {
        assertEquals(
            InferenceEngine.CUSTOM_ENDPOINT,
            initialProcessEngineSelection(
                ProcessEngineAvailability(
                    activeEngine = InferenceEngine.CUSTOM_ENDPOINT,
                    llamaReady = true,
                    customEndpointReady = true,
                ),
            ),
        )
        assertEquals(
            InferenceEngine.LITERT_EXPERIMENTAL,
            initialProcessEngineSelection(
                ProcessEngineAvailability(
                    activeEngine = InferenceEngine.LLAMA_STABLE,
                    llamaReady = false,
                    liteRtReady = true,
                ),
            ),
        )
        assertEquals(
            InferenceEngine.CUSTOM_ENDPOINT,
            initialProcessEngineSelection(
                ProcessEngineAvailability(
                    activeEngine = InferenceEngine.CUSTOM_ENDPOINT,
                ),
            ),
        )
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

    /** Shared stage contract (2027-01-01 telemetry strip parity;
     *  desktop `inspector_processing_display`): identical labels on
     *  both shells; the counter + fraction render only for multi-step
     *  stages with a known total (`total > 1`). */
    @Test
    fun processingDisplayCoversEveryStageContract() {
        // Queued but not started: quiet label, no counter, no fraction.
        assertEquals(
            InspectorProcessingDisplay("Queued", null, null),
            inspectorProcessingDisplay(processing = false, queued = true, stage = null),
        )
        // Processing before the first poll: honest generic label.
        assertEquals(
            InspectorProcessingDisplay("Processing", null, null),
            inspectorProcessingDisplay(processing = true, queued = false, stage = null),
        )
        // Transcribe with a real window: label + counter + fraction.
        val transcribing = inspectorProcessingDisplay(
            processing = true,
            queued = false,
            stage = ProcessingStage("c1", "transcribe", 3, 12),
        )
        assertEquals("Transcribing", transcribing.label)
        assertEquals("3 / 12", transcribing.counter)
        assertEquals(0.25f, transcribing.progress)
        // Generic processing stage (case-insensitive) maps to
        // "Processing" with no counter and no fraction.
        for (stage in listOf("processing", "Processing", "PROCESSING")) {
            assertEquals(
                "processing stage $stage",
                InspectorProcessingDisplay("Processing", null, null),
                inspectorProcessingDisplay(
                    processing = true, queued = false,
                    stage = ProcessingStage("c1", stage, 0, 1),
                ),
            )
            assertEquals(
                "processing stage $stage stays indeterminate",
                InspectorProcessingDisplay("Processing", null, null),
                inspectorProcessingDisplay(
                    processing = true, queued = false,
                    stage = ProcessingStage("c1", stage, 3, 9),
                ),
            )
        }
        // Single-step stages never render "1 / 1" — diarize, classify,
        // and reduce hide the counter and go indeterminate even when a
        // total is present.
        assertEquals(
            InspectorProcessingDisplay("Identifying speakers", null, null),
            inspectorProcessingDisplay(
                processing = true, queued = false,
                stage = ProcessingStage("c1", "diarize", 1, 1),
            ),
        )
        assertEquals(
            InspectorProcessingDisplay("Classifying", null, null),
            inspectorProcessingDisplay(
                processing = true, queued = false,
                stage = ProcessingStage("c1", "classify", 1, 1),
            ),
        )
        assertEquals(
            InspectorProcessingDisplay("Finalizing summary", null, null),
            inspectorProcessingDisplay(
                processing = true, queued = false,
                stage = ProcessingStage("c1", "reduce", 2, 4),
            ),
        )
        // Map window: label + counter + fraction.
        val summarizing = inspectorProcessingDisplay(
            processing = true,
            queued = false,
            stage = ProcessingStage("c1", "map", 2, 4),
        )
        assertEquals("Summarizing", summarizing.label)
        assertEquals("2 / 4", summarizing.counter)
        assertEquals(0.5f, summarizing.progress)
        // Unknown stage: capitalized as-is; counter only when total > 1.
        val unknown = inspectorProcessingDisplay(
            processing = true,
            queued = false,
            stage = ProcessingStage("c1", "embed", 3, 9),
        )
        assertEquals("Embed", unknown.label)
        assertEquals("3 / 9", unknown.counter)
        assertEquals(1f / 3f, unknown.progress)
        // Out-of-bounds completed clamps into the fraction.
        assertEquals(
            1.0f,
            inspectorProcessingDisplay(
                processing = true,
                queued = false,
                stage = ProcessingStage("c1", "transcribe", 15, 12),
            ).progress,
        )
        // Negative completed clamps to zero, never a negative fraction.
        assertEquals(
            0.0f,
            inspectorProcessingDisplay(
                processing = true,
                queued = false,
                stage = ProcessingStage("c1", "transcribe", -2, 12),
            ).progress,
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
