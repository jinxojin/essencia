package dev.essencia.mobile.library

import dev.essencia.mobile.search.AskTurn
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.essencia_core.TapeAskPromptFfi
import uniffi.essencia_core.TapeSegmentFfi

class TapeAskControllerTest {
    private class FakeTapeAskBackend(
        override val hasModel: Boolean = true,
        private val chunks: List<String> = emptyList(),
        private val fails: Boolean = false,
        var afterChunk: (() -> Unit)? = null,
    ) : TapeAskBackend {
        val events = mutableListOf<String>()
        val seenTurns = mutableListOf<List<AskTurn>>()

        override fun buildPrompt(
            captureId: String,
            question: String,
            turns: List<AskTurn>,
        ): TapeAskPromptFfi {
            events += "buildPrompt:$captureId"
            seenTurns += turns
            return TapeAskPromptFfi(
                systemPrompt = "sys",
                userPrompt = "user:$question",
                includedAnchors = emptyList(),
            )
        }

        override fun unloadEmbeddingEngine() {
            events += "unloadEmbeddingEngine"
        }

        override fun streamPrompt(
            systemPrompt: String,
            userPrompt: String,
            cancelFlag: () -> Boolean,
            onToken: (String) -> Boolean,
            onBusyWait: (Boolean) -> Unit,
        ): String {
            events += "streamPrompt"
            if (fails) throw IllegalStateException("endpoint failed")
            val acc = StringBuilder()
            for (chunk in chunks) {
                if (cancelFlag()) break
                acc.append(chunk)
                if (!onToken(chunk)) break
                afterChunk?.invoke()
            }
            return acc.toString()
        }
    }

    private fun testScope(): Pair<CoroutineScope, kotlinx.coroutines.CompletableJob> {
        val job = SupervisorJob()
        return CoroutineScope(job + Dispatchers.Unconfined) to job
    }

    private fun segment(
        seq: UInt,
        startMs: ULong,
        endMs: ULong,
        speaker: String,
        text: String = "turn",
    ) = TapeSegmentFfi(
        seq = seq,
        startMs = startMs,
        endMs = endMs,
        clusterId = seq,
        speakerProfileId = null,
        speakerLabel = speaker,
        text = text,
    )

    @Test
    fun noModelSurfacesHonestStateWithoutCallingBackend() = runBlocking {
        val (scope, job) = testScope()
        val backend = FakeTapeAskBackend(hasModel = false)
        val controller = TapeAskController(
            scope = scope,
            captureId = "tape-1",
            backend = backend,
            extractCitations = { emptyList() },
            ioDispatcher = Dispatchers.Unconfined,
        )
        controller.runAsk("What did we decide?")
        assertEquals(TapeAskPhase.NoModel, controller.state.value.phase)
        assertTrue(backend.events.isEmpty())
        job.cancel()
    }

    @Test
    fun streamsAnswerParsesCitationsAndCapsTurnsAtThree() = runBlocking {
        val (scope, job) = testScope()
        val backend = FakeTapeAskBackend(chunks = listOf("Budget approved ", "[00:29]."))
        val controller = TapeAskController(
            scope = scope,
            captureId = "tape-1",
            backend = backend,
            extractCitations = { reply -> if (reply.contains("[00:29]")) listOf(29_000L) else emptyList() },
            ioDispatcher = Dispatchers.Unconfined,
        )
        controller.runAsk("Budget?")
        val state = controller.state.value
        assertEquals(TapeAskPhase.Answered, state.phase)
        assertEquals("Budget approved [00:29].", state.answer)
        assertEquals(listOf(29_000L), state.citedTimestampsMs)
        assertEquals(
            listOf("buildPrompt:tape-1", "unloadEmbeddingEngine", "streamPrompt"),
            backend.events,
        )
        assertEquals(1, state.turns.size)
        controller.runAsk("Q2")
        controller.runAsk("Q3")
        controller.runAsk("Q4")
        assertEquals(3, controller.state.value.turns.size)
        assertEquals("Q2", controller.state.value.turns.first().question)
        job.cancel()
    }

    @Test
    fun stopMidStreamKeepsPartialAnswer() = runBlocking {
        val (scope, job) = testScope()
        val backend = FakeTapeAskBackend(chunks = listOf("Part one ", "Part two"))
        val controller = TapeAskController(
            scope = scope,
            captureId = "tape-1",
            backend = backend,
            extractCitations = { emptyList() },
            ioDispatcher = Dispatchers.Unconfined,
        )
        backend.afterChunk = { controller.stop() }
        controller.runAsk("Summarize?")
        assertEquals(TapeAskPhase.Stopped, controller.state.value.phase)
        assertEquals("Part one ", controller.state.value.answer)
        assertEquals(1, controller.state.value.turns.size)
        job.cancel()
    }

    @Test
    fun resetEpochsOutInFlightStream() = runBlocking {
        val (scope, job) = testScope()
        val backend = FakeTapeAskBackend(chunks = listOf("Stale ", "text"))
        val controller = TapeAskController(
            scope = scope,
            captureId = "tape-1",
            backend = backend,
            extractCitations = { emptyList() },
            ioDispatcher = Dispatchers.Unconfined,
        )
        backend.afterChunk = { controller.reset() }
        controller.runAsk("Question")
        assertEquals(TapeAskPhase.Idle, controller.state.value.phase)
        assertEquals("", controller.state.value.answer)
        assertTrue(controller.state.value.turns.isEmpty())
        job.cancel()
    }

    @Test
    fun failureSurfacesHonestError() = runBlocking {
        val (scope, job) = testScope()
        val backend = FakeTapeAskBackend(fails = true)
        val controller = TapeAskController(
            scope = scope,
            captureId = "tape-1",
            backend = backend,
            extractCitations = { emptyList() },
            ioDispatcher = Dispatchers.Unconfined,
        )
        controller.runAsk("Question")
        assertEquals(TapeAskPhase.Failed, controller.state.value.phase)
        assertEquals("endpoint failed", controller.state.value.error)
        job.cancel()
    }

    @Test
    fun instantStopFlipsPhaseBeforeTheStreamEndsAndIgnoresLateTokens() = runBlocking {
        val (scope, job) = testScope()
        // Backend blocks after the first delivered chunk: stop() must
        // land while the engine thread is parked, proving the Stopped
        // flip is synchronous (not waiting for a token boundary).
        val gate = CountDownLatch(1)
        val firstToken = CountDownLatch(1)
        val ended = CountDownLatch(1)
        val backend = object : TapeAskBackend {
            override val hasModel: Boolean = true
            override fun buildPrompt(
                captureId: String,
                question: String,
                turns: List<AskTurn>,
            ): TapeAskPromptFfi = TapeAskPromptFfi(
                systemPrompt = "sys",
                userPrompt = "user:$question",
                includedAnchors = emptyList(),
            )
            override fun unloadEmbeddingEngine() = Unit
            override fun streamPrompt(
                systemPrompt: String,
                userPrompt: String,
                cancelFlag: () -> Boolean,
                onToken: (String) -> Boolean,
                onBusyWait: (Boolean) -> Unit,
            ): String {
                val acc = StringBuilder()
                for (chunk in listOf("Part one [00:29] ", "late")) {
                    if (cancelFlag()) break
                    acc.append(chunk)
                    if (!onToken(chunk)) break
                    if (chunk == "Part one [00:29] ") {
                        firstToken.countDown()
                        gate.await(5, TimeUnit.SECONDS)
                    }
                }
                ended.countDown()
                return acc.toString()
            }
        }
        val controller = TapeAskController(
            scope = scope,
            captureId = "tape-1",
            backend = backend,
            extractCitations = { reply ->
                if (reply.contains("[00:29]")) listOf(29_000L) else emptyList()
            },
            ioDispatcher = Dispatchers.Default,
        )
        controller.ask("Summarize?")
        assertTrue(firstToken.await(5, TimeUnit.SECONDS))
        controller.stop()
        // Synchronous flip: the state is already Stopped with the
        // partial text in turns and its citation timestamps parsed —
        // while the backend is still blocked on the gate.
        val stopped = controller.state.value
        assertEquals(TapeAskPhase.Stopped, stopped.phase)
        assertEquals("Part one [00:29] ", stopped.answer)
        assertEquals(listOf(29_000L), stopped.citedTimestampsMs)
        assertEquals(1, stopped.turns.size)
        gate.countDown()
        assertTrue(ended.await(5, TimeUnit.SECONDS))
        // The late chunk is ignored: the epoch guard swallows the
        // finalization, so nothing resurrects the cancelled turn.
        val final = controller.state.value
        assertEquals(TapeAskPhase.Stopped, final.phase)
        assertEquals("Part one [00:29] ", final.answer)
        assertEquals(listOf(29_000L), final.citedTimestampsMs)
        assertEquals(1, final.turns.size)
        job.cancel()
    }

    @Test
    fun resolveTapeCitationChipsMatchesExactNearbyAndFallback() {
        val segments = listOf(
            segment(0u, 25_000u, 35_000u, "Norman"),
            segment(1u, 61_500u, 65_000u, "Speaker 2"),
        )
        val chips = resolveTapeCitationChips(
            citedTimestampsMs = listOf(29_000L, 60_000L, 120_000L),
            segments = segments,
        )
        assertEquals(
            listOf(
                TapeCitationChip(29_000L, "Norman · 00:29"),
                TapeCitationChip(60_000L, "Speaker 2 · 01:00"),
                TapeCitationChip(120_000L, "02:00"),
            ),
            chips,
        )
    }

    @Test
    fun resolveTapeCitationChipsBoundaryBelongsToStartingSpeaker() {
        // Adjacent segments: 12_000 is Speaker 1's inclusive end AND
        // Norman's start — the cited second (12) belongs to the speaker
        // starting at 12_000, never the previous segment.
        val adjacent = listOf(
            segment(0u, 0u, 12_000u, "Speaker 1"),
            segment(1u, 12_000u, 21_000u, "Norman"),
        )
        assertEquals(
            TapeCitationChip(12_000L, "Norman · 00:12"),
            resolveTapeCitationChips(listOf(12_000L), adjacent).single(),
        )
        // Overlapping segments with a 100 ms hole: 12_000 falls inside
        // Speaker 1's end, but Norman's start (12_300) shares the cited
        // second — the start-second rule still wins.
        val overlapping = listOf(
            segment(0u, 0u, 12_200u, "Speaker 1"),
            segment(1u, 12_300u, 21_000u, "Norman"),
        )
        assertEquals(
            TapeCitationChip(12_000L, "Norman · 00:12"),
            resolveTapeCitationChips(listOf(12_000L), overlapping).single(),
        )
        // Half-open containment still owns a mid-segment citation when
        // no start-second matches: 29_000 inside 25_000..35_000.
        assertEquals(
            TapeCitationChip(29_000L, "Norman · 00:29"),
            resolveTapeCitationChips(listOf(29_000L), listOf(segment(0u, 25_000u, 35_000u, "Norman"))).single(),
        )
        // Start-second beats containment: 12_200 sits outside Norman's
        // half-open [12_000, 12_200), but Norman's start shares the
        // cited second — the boundary rule wins.
        assertEquals(
            TapeCitationChip(12_200L, "Norman · 00:12"),
            resolveTapeCitationChips(
                listOf(12_200L),
                listOf(segment(0u, 0u, 12_000u, "Speaker 1"), segment(1u, 12_000u, 12_200u, "Norman")),
            ).single(),
        )
    }
}
