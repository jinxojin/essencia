package dev.essencia.mobile.search

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.essencia_core.CaptureFfi
import uniffi.essencia_core.TaskFfi

/**
 * JVM coverage for the ADR-0109 phase 4 Ask Vault session seams: the
 * ephemeral state machine of [AskVaultController] (retrieval caps,
 * temporal upcoming merge, empty-retrieval short-circuit, RAM handoff
 * ordering, token accumulation, mid-stream stop, reset epochs, honest
 * no-model state) plus the citation parsers and the temporal-hint
 * mirror — all driven through [FakeBackend], no Android or native libs.
 */
class AskVaultControllerTest {

    private fun capture(id: String, title: String = id) = CaptureFfi(
        id = id,
        sourceId = "mobile",
        kind = "note",
        title = title,
        summary = "",
        body = "",
        createdAt = null,
        audioPath = null,
        audioAsset = null,
        audioDuration = null,
        transcript = null,
        imageCaption = null,
        imageAsset = null,
        aiStatus = "",
        aiDiscardedImage = false,
        tags = emptyList(),
        aiHlc = "",
        aiOriginDevice = "",
        links = emptyList(),
        collectionIds = emptyList(),
        trashedAt = null,
        hlc = "",
        originDevice = "dev",
        deleted = false,
    )

    private fun task(id: String, title: String = id) = TaskFfi(
        id = id,
        sourceId = "mobile",
        title = title,
        dueAt = null,
        dueLabel = "",
        status = "upcoming",
        captureId = null,
        hlc = "",
        originDevice = "dev",
        deleted = false,
    )

    /** In-memory [AskVaultBackend]: scripted retrieval + streamed chunks,
     *  every call recorded in order for assertions. */
    private inner class FakeBackend(
        val captures: List<CaptureFfi> = listOf(capture("cap-1")),
        val tasks: List<TaskFfi> = emptyList(),
        val upcoming: List<TaskFfi> = emptyList(),
        val chunksFor: (String) -> List<String> = { listOf("ok [1]") },
        override val hasModel: Boolean = true,
        val generateFails: Boolean = false,
        val tapeAnchors: List<AskCaptureAnchor> = emptyList(),
    ) : AskVaultBackend {
        val events = mutableListOf<String>()
        val generatedCaptures = mutableListOf<List<CaptureFfi>>()
        val generatedTasks = mutableListOf<List<TaskFfi>>()
        val generatedTurns = mutableListOf<List<AskTurn>>()
        /** Invoked after each successfully delivered chunk (test hook
         *  for stop()/reset() races). */
        var afterChunk: (() -> Unit)? = null
        /** Busy-gate report hook (ADR-0109 §4): when true, generateStream
          *  reports a `true`/`false` busy wait before streaming. */
        var busyWaitDuringGenerate = false
        val busyWaitEvents = mutableListOf<Boolean>()
        /** Session snapshot at retrieval time (test hook for the
          *  stale-source clearing rule); [stateReader] is wired by the
          *  test after the controller exists. */
        var stateReader: (() -> AskVaultUiState)? = null
        var stateAtRetrieval: AskVaultUiState? = null

        override fun searchCaptures(question: String, limit: Int): List<CaptureFfi> {
            events += "searchCaptures:$limit"
            stateAtRetrieval = stateReader?.invoke()
            return captures
        }

        override fun searchTasks(question: String, limit: Int): List<TaskFfi> {
            events += "searchTasks:$limit"
            return tasks
        }

        override fun listUpcomingTasks(limit: Int): List<TaskFfi> {
            events += "listUpcomingTasks:$limit"
            return upcoming
        }

        override fun unloadEmbeddingEngine() {
            events += "unloadEmbeddingEngine"
        }

        override fun resolveTapeExcerpts(
            question: String,
            captures: List<CaptureFfi>,
        ): TapeExcerptsResolution {
            events += "resolveTapeExcerpts:${captures.size}"
            return TapeExcerptsResolution(anchors = tapeAnchors)
        }

        override fun generateStream(
            question: String,
            captures: List<CaptureFfi>,
            tasks: List<TaskFfi>,
            turns: List<AskTurn>,
            cancelFlag: () -> Boolean,
            onToken: (String) -> Boolean,
            onBusyWait: (Boolean) -> Unit,
            tapeExcerptTexts: Map<String, String>,
        ): String {
            events += "generateStream"
            generatedCaptures += captures
            generatedTasks += tasks
            generatedTurns += turns
            if (busyWaitDuringGenerate) {
                busyWaitEvents += true
                onBusyWait(true)
                busyWaitEvents += false
                onBusyWait(false)
            }
            if (generateFails) throw IllegalStateException("engine exploded")
            val accumulated = StringBuilder()
            for (chunk in chunksFor(question)) {
                if (cancelFlag()) break
                accumulated.append(chunk)
                if (!onToken(chunk)) break
                afterChunk?.invoke()
            }
            return accumulated.toString()
        }
    }

    private fun controller(scope: CoroutineScope, backend: AskVaultBackend): AskVaultController =
        AskVaultController(
            scope = scope,
            backend = backend,
            ioDispatcher = Dispatchers.Default,
        )

    private fun testScope(): Pair<CoroutineScope, Job> {
        val job = Job()
        return CoroutineScope(Dispatchers.Default + job) to job
    }

    // -- honesty gates -----------------------------------------------------

    @Test
    fun emptyQuestionIsIgnored() = runBlocking {
        val (scope, job) = testScope()
        val backend = FakeBackend()
        val controller = controller(scope, backend)
        controller.runAsk("   ")
        assertEquals(AskVaultPhase.Idle, controller.state.value.phase)
        assertTrue(backend.events.isEmpty())
        job.cancel()
    }

    @Test
    fun noModelIsAnHonestEmptyStateThatCallsNothing() = runBlocking {
        val (scope, job) = testScope()
        val backend = FakeBackend(hasModel = false)
        val controller = controller(scope, backend)
        controller.runAsk("what did I note?")
        assertEquals(AskVaultPhase.NoModel, controller.state.value.phase)
        assertTrue(backend.events.isEmpty())
        job.cancel()
    }

    @Test
    fun emptyRetrievalShortCircuitRefusesWithoutCallingTheModel() = runBlocking {
        val (scope, job) = testScope()
        val backend = FakeBackend(captures = emptyList(), tasks = emptyList())
        val controller = controller(scope, backend)
        controller.runAsk("quantum bridges")
        val state = controller.state.value
        assertEquals(AskVaultPhase.Answered, state.phase)
        assertEquals(ASK_NO_MATCH_ANSWER, state.answer)
        assertTrue(state.captureSources.isEmpty())
        assertTrue(state.taskSources.isEmpty())
        // Review bug 1: the refusal never enters the session memory —
        // the view renders it as the live turn card instead.
        assertTrue(state.turns.isEmpty())
        assertFalse(backend.events.contains("generateStream"))
        job.cancel()
    }

    // -- retrieval ---------------------------------------------------------

    @Test
    fun retrievalCapsBothSourceFamiliesAtFive() = runBlocking {
        val (scope, job) = testScope()
        val backend = FakeBackend(
            captures = (1..8).map { capture("cap-$it") },
            tasks = (1..8).map { task("task-$it") },
        )
        val controller = controller(scope, backend)
        controller.runAsk("what did I note?")
        assertEquals(5, backend.generatedCaptures.single().size)
        assertEquals(5, backend.generatedTasks.single().size)
        assertEquals(
            listOf("cap-1", "cap-2", "cap-3", "cap-4", "cap-5"),
            backend.generatedCaptures.single().map { it.id },
        )
        job.cancel()
    }

    @Test
    fun temporalQuestionsMergeUpcomingTasksAndOthersDoNot() = runBlocking {
        val (scope, job) = testScope()
        val backend = FakeBackend(
            captures = listOf(capture("cap-1")),
            tasks = listOf(task("task-1"), task("task-2")),
            upcoming = listOf(task("task-2"), task("task-3"), task("task-4")),
        )
        // Non-temporal question: no upcoming call at all.
        val plain = controller(scope, backend)
        plain.runAsk("what did I note about bridges")
        assertFalse(backend.events.contains("listUpcomingTasks:5"))
        assertEquals(listOf("task-1", "task-2"), backend.generatedTasks[0].map { it.id })
        // Temporal question: upcoming tasks merge in, deduplicated, capped.
        val temporal = controller(scope, backend)
        temporal.runAsk("what is due tomorrow")
        assertTrue(backend.events.contains("listUpcomingTasks:5"))
        assertEquals(
            listOf("task-1", "task-2", "task-3", "task-4"),
            backend.generatedTasks[1].map { it.id },
        )
        job.cancel()
    }

    @Test
    fun embedderIsUnloadedBetweenRetrievalAndGeneration() = runBlocking {
        val (scope, job) = testScope()
        val backend = FakeBackend()
        val controller = controller(scope, backend)
        controller.runAsk("what did I note?")
        // ADR-0011/0109 §4 ordering: retrieval first, then the tape
        // excerpt resolution, then the RAM handoff, then generation —
        // never the other way round.
        assertEquals(
            listOf(
                "searchCaptures:5",
                "searchTasks:5",
                "resolveTapeExcerpts:1",
                "unloadEmbeddingEngine",
                "generateStream",
            ),
            backend.events,
        )
        job.cancel()
    }

    // -- streaming, citations, stop, reset ----------------------------------

    @Test
    fun streamingAccumulatesTokensAndParsesCitations() = runBlocking {
        val (scope, job) = testScope()
        val backend = FakeBackend(
            captures = listOf(capture("cap-1"), capture("cap-2"), capture("cap-3")),
            chunksFor = { listOf("Yes ", "[1] and ", "[2]", " — no [9]") },
        )
        val controller = controller(scope, backend)
        controller.runAsk("what did I note?")
        val state = controller.state.value
        assertEquals(AskVaultPhase.Answered, state.phase)
        assertEquals("Yes [1] and [2] — no [9]", state.answer)
        assertEquals(listOf(1, 2), state.citedIndices)
        assertEquals(listOf(AskTurn("what did I note?", "Yes [1] and [2] — no [9]")), state.turns)
        job.cancel()
    }

    @Test
    fun taskCitationsParseSeparatelyFromCaptureCitations() = runBlocking {
        val (scope, job) = testScope()
        val backend = FakeBackend(
            tasks = listOf(task("task-1"), task("task-2")),
            chunksFor = { listOf("Due [T1] and [T2], also [T5]") },
        )
        val controller = controller(scope, backend)
        controller.runAsk("what is due?")
        val state = controller.state.value
        assertEquals(listOf(1, 2), state.citedTaskIndices)
        assertEquals(emptyList<Int>(), state.citedIndices)
        job.cancel()
    }

    @Test
    fun midStreamStopKeepsThePartialText() = runBlocking {
        val (scope, job) = testScope()
        val backend = FakeBackend(
            chunksFor = { listOf("Hello ", "vault", "!") },
        )
        val controller = controller(scope, backend)
        // Stop lands right after the first delivered chunk.
        backend.afterChunk = { controller.stop() }
        controller.runAsk("hello")
        val state = controller.state.value
        assertEquals(AskVaultPhase.Stopped, state.phase)
        assertEquals("Hello ", state.answer)
        assertEquals(listOf(AskTurn("hello", "Hello ")), state.turns)
        job.cancel()
    }

    @Test
    fun stopBeforeFirstTokenDoesNotPolluteTurns() = runBlocking {
        val (scope, job) = testScope()
        var stopOnGenerate: (() -> Unit)? = null
        val backend = object : AskVaultBackend {
            override val hasModel: Boolean = true
            val seenTurns = mutableListOf<List<AskTurn>>()
            override fun searchCaptures(question: String, limit: Int) = listOf(capture("cap-1"))
            override fun searchTasks(question: String, limit: Int) = emptyList<TaskFfi>()
            override fun listUpcomingTasks(limit: Int) = emptyList<TaskFfi>()
            override fun unloadEmbeddingEngine() = Unit
            override fun generateStream(
                question: String,
                captures: List<CaptureFfi>,
                tasks: List<TaskFfi>,
                turns: List<AskTurn>,
                cancelFlag: () -> Boolean,
                onToken: (String) -> Boolean,
                onBusyWait: (Boolean) -> Unit,
                tapeExcerptTexts: Map<String, String>,
            ): String {
                seenTurns += turns
                stopOnGenerate?.invoke()
                return if (cancelFlag()) "" else "answer [1]"
            }
        }
        val controller = controller(scope, backend)
        stopOnGenerate = { controller.stop() }
        controller.runAsk("first question")
        val stopped = controller.state.value
        assertEquals(AskVaultPhase.Stopped, stopped.phase)
        assertEquals("", stopped.answer)
        assertTrue(stopped.turns.isEmpty())
        // Follow-up turn must not carry an empty assistant turn in history.
        stopOnGenerate = null
        controller.runAsk("second question")
        assertTrue(backend.seenTurns[1].isEmpty())
        assertEquals(listOf(AskTurn("second question", "answer [1]")), controller.state.value.turns)
        job.cancel()
    }

    @Test
    fun resetClearsTheSessionAndEpochsOutOfFlightStreams() = runBlocking {
        val (scope, job) = testScope()
        val backend = FakeBackend(chunksFor = { listOf("Hello ", "vault") })
        val controller = controller(scope, backend)
        // Reset mid-stream: the epoch guard must swallow the
        // finalization so the cleared session never reappears.
        backend.afterChunk = { controller.reset() }
        controller.runAsk("hello")
        assertEquals(AskVaultPhase.Idle, controller.state.value.phase)
        assertEquals("", controller.state.value.answer)
        assertTrue(controller.state.value.turns.isEmpty())
        job.cancel()
    }

    @Test
    fun turnsCapAtThreeOldestFirstAndResetClearsThem() = runBlocking {
        val (scope, job) = testScope()
        val backend = FakeBackend(chunksFor = { question -> listOf("$question [1]") })
        val controller = controller(scope, backend)
        for (index in 1..4) {
            controller.runAsk("q$index")
        }
        assertEquals(
            listOf("q2", "q3", "q4"),
            controller.state.value.turns.map { it.question },
        )
        controller.reset()
        assertTrue(controller.state.value.turns.isEmpty())
        assertEquals(AskVaultPhase.Idle, controller.state.value.phase)
        job.cancel()
    }

    @Test
    fun backendFailureLandsInTheFailedPhase() = runBlocking {
        val (scope, job) = testScope()
        val backend = FakeBackend(generateFails = true)
        val controller = controller(scope, backend)
        controller.runAsk("what did I note?")
        val state = controller.state.value
        assertEquals(AskVaultPhase.Failed, state.phase)
        assertEquals("engine exploded", state.error)
        job.cancel()
    }

    // -- review fixes (2026-12-22) -----------------------------------------

    @Test
    fun staleSourcesAreClearedWhenTheNextTurnStartsGenerating() = runBlocking {
        val (scope, job) = testScope()
        val backend = FakeBackend()
        val controller = controller(scope, backend)
        controller.runAsk("first question")
        assertEquals(listOf("cap-1"), controller.state.value.captureSources.map { it.id })
        // Second turn: by retrieval time the previous turn's sources
        // must already be cleared (review nit 6) — they are re-set by
        // this turn's retrieval below.
        backend.stateReader = { controller.state.value }
        controller.runAsk("second question")
        val atRetrieval = requireNotNull(backend.stateAtRetrieval)
        assertTrue(atRetrieval.captureSources.isEmpty())
        assertTrue(atRetrieval.taskSources.isEmpty())
        assertEquals(listOf("cap-1"), controller.state.value.captureSources.map { it.id })
        job.cancel()
    }

    @Test
    fun busyWaitReportsSurfaceInTheSessionState() = runBlocking {
        val (scope, job) = testScope()
        val backend = FakeBackend()
        backend.busyWaitDuringGenerate = true
        val controller = controller(scope, backend)
        controller.runAsk("what did I note?")
        assertEquals(listOf(true, false), backend.busyWaitEvents)
        // The flag is transient: the finalized answer clears it.
        assertFalse(controller.state.value.waitingForProcessing)
        job.cancel()
    }

    @Test
    fun taskDueTextPrefersStructuredDueAndFallsBackToRealLabels() {
        // Timed due -> date + HH:mm; all-day midnight due -> date only.
        assertEquals(
            "2026-12-25 09:30",
            askTaskDueText(task("t1").copy(dueAt = "2026-12-25T09:30:00")),
        )
        assertEquals(
            "2026-12-25",
            askTaskDueText(task("t1").copy(dueAt = "2026-12-25T00:00:00")),
        )
        // A bare date stamp parses all-day too.
        assertEquals(
            "2026-12-25",
            askTaskDueText(task("t1").copy(dueAt = "2026-12-25")),
        )
        // No structured due: the free-text label is the fallback ...
        assertEquals(
            "Friday 10:00",
            askTaskDueText(task("t1").copy(dueLabel = "Friday 10:00")),
        )
        // ... except blank and the case-insensitive "No due date"
        // sentinel (TaskDueEditor's no-due rule).
        assertEquals("", askTaskDueText(task("t1").copy(dueLabel = "No due date")))
        assertEquals("", askTaskDueText(task("t1").copy(dueLabel = "  ")))
    }

    // -- temporal-hint mirror parity ----------------------------------------

    @Test
    fun captureContextTextJoinsDistinctNonBlankFields() {
        val full = capture("c1").copy(
            summary = "Root canal appointment with Dr. Lee.",
            body = "Root canal filling scheduled Thursday 09:30. Bring insurance card.",
            transcript = "Root canal appointment with Dr. Lee.",
            imageCaption = "Clinic appointment slip",
        )
        assertEquals(
            "Root canal appointment with Dr. Lee.\n" +
                "Root canal filling scheduled Thursday 09:30. Bring insurance card.\n" +
                "Clinic appointment slip",
            askCaptureContextText(full),
        )
    }

    @Test
    fun temporalHintMirrorMatchesWordBoundaries() {
        assertTrue(hasTemporalHint("What is due tomorrow?"))
        assertTrue(hasTemporalHint("REMINDER: call mom friday"))
        assertFalse(hasTemporalHint("validate the form"))
        assertFalse(hasTemporalHint("update the schedule doc"))
        assertFalse(hasTemporalHint("what did I note about bridges"))
    }

    // -- ADR-0113 tape anchors ------------------------------------------------

    @Test
    fun tapeAnchorsFromTheBackendReachTheSessionState() = runBlocking {
        val (scope, job) = testScope()
        val backend = FakeBackend(
            tapeAnchors = listOf(AskCaptureAnchor("cap-1", 42_000)),
        )
        val controller = controller(scope, backend)
        controller.runAsk("what did the tape say?")
        val state = controller.state.value
        assertEquals(AskVaultPhase.Answered, state.phase)
        assertEquals(listOf(AskCaptureAnchor("cap-1", 42_000)), state.captureAnchors)
        job.cancel()
    }

    @Test
    fun defaultResolveTapeExcerptsReturnsNoAnchors() = runBlocking {
        val (scope, job) = testScope()
        // A backend that never overrides resolveTapeExcerpts: the default
        // keeps the session anchor-free (honesty rule — no invented seek).
        val backend = object : AskVaultBackend {
            override val hasModel = true
            override fun searchCaptures(question: String, limit: Int) = listOf(capture("cap-1"))
            override fun searchTasks(question: String, limit: Int) = emptyList<TaskFfi>()
            override fun listUpcomingTasks(limit: Int) = emptyList<TaskFfi>()
            override fun unloadEmbeddingEngine() = Unit
            override fun generateStream(
                question: String,
                captures: List<CaptureFfi>,
                tasks: List<TaskFfi>,
                turns: List<AskTurn>,
                cancelFlag: () -> Boolean,
                onToken: (String) -> Boolean,
                onBusyWait: (Boolean) -> Unit,
                tapeExcerptTexts: Map<String, String>,
            ): String = "ok [1]"
        }
        val controller = controller(scope, backend)
        controller.runAsk("what did the tape say?")
        assertEquals(AskVaultPhase.Answered, controller.state.value.phase)
        assertEquals(emptyList<AskCaptureAnchor>(), controller.state.value.captureAnchors)
        job.cancel()
    }

    @Test
    fun sourceLabelAddsSeekStampOnlyWhenAnchored() {
        assertEquals("[1] Team tape", askCaptureSourceLabel(0, "Team tape", null))
        assertEquals("[2] Team tape · 00:42", askCaptureSourceLabel(1, "Team tape", 42_000))
        assertEquals("[1] Team tape · 1:02:03", askCaptureSourceLabel(0, "Team tape", 3_723_000))
        assertEquals("[1] (untitled) · 00:05", askCaptureSourceLabel(0, "", 5_000))
    }
}
