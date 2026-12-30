package dev.essencia.mobile.library

import androidx.compose.runtime.Stable
import dev.essencia.mobile.capture.formatMeetingTimestamp
import dev.essencia.mobile.search.AskTurn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.essencia_core.TapeAskPromptFfi
import uniffi.essencia_core.TapeSegmentFfi
import uniffi.essencia_core.extractCitedTimestampsMs
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/** Lifecycle of an ephemeral inline "Ask this tape" session (ADR-0113). */
enum class TapeAskPhase {
    Idle,
    NoModel,
    Generating,
    Answered,
    Stopped,
    Failed,
}

/** One clickable citation chip parsed from an Ask This Tape reply. */
data class TapeCitationChip(
    val timestampMs: Long,
    val label: String,
)

/** Ephemeral UI state for one Tape capture's inline Q&A session. */
@Stable
data class TapeAskUiState(
    val phase: TapeAskPhase = TapeAskPhase.Idle,
    val question: String = "",
    val answer: String = "",
    val turns: List<AskTurn> = emptyList(),
    val citedTimestampsMs: List<Long> = emptyList(),
    val waitingForProcessing: Boolean = false,
    val error: String? = null,
)

/** Injectable single-tape Ask backend (mockable on JVM without native libs). */
interface TapeAskBackend {
    val hasModel: Boolean

    fun buildPrompt(
        captureId: String,
        question: String,
        turns: List<AskTurn>,
    ): TapeAskPromptFfi

    fun unloadEmbeddingEngine()

    fun streamPrompt(
        systemPrompt: String,
        userPrompt: String,
        cancelFlag: () -> Boolean,
        onToken: (String) -> Boolean,
        onBusyWait: (Boolean) -> Unit = {},
    ): String
}

private const val TAPE_CITATION_SPEAKER_TOLERANCE_MS = 2_000L

/** Map cited millisecond timestamps to clickable `[Speaker · MM:SS]` chips.
 *  Honesty rule: attach a speaker label only when a real `tape_segments` turn
 *  contains the timestamp or starts within 2,000 ms; non-diarized or unmatched
 *  timestamps render as plain `MM:SS` / `H:MM:SS`. */
fun resolveTapeCitationChips(
    citedTimestampsMs: List<Long>,
    segments: List<TapeSegmentFfi>,
): List<TapeCitationChip> = citedTimestampsMs.map { ms ->
    val exact = segments.firstOrNull { seg ->
        ms in seg.startMs.toLong()..seg.endMs.toLong()
    }
    val matched = exact ?: segments
        .filter { seg -> abs(seg.startMs.toLong() - ms) <= TAPE_CITATION_SPEAKER_TOLERANCE_MS }
        .minByOrNull { seg -> abs(seg.startMs.toLong() - ms) }
    val stamp = formatMeetingTimestamp(ms)
    val speaker = matched?.speakerLabel?.trim().orEmpty()
    val label = if (speaker.isNotEmpty()) "$speaker · $stamp" else stamp
    TapeCitationChip(timestampMs = ms, label = label)
}

/** Ephemeral in-memory controller for inline "Ask this tape" inside the
 *  Tape Inspector (ADR-0113 Slice 2). Resets on capture change or close. */
@Stable
class TapeAskController(
    private val scope: CoroutineScope,
    private val captureId: String,
    private val backend: TapeAskBackend,
    private val extractCitations: (String) -> List<Long> = { reply ->
        extractCitedTimestampsMs(reply).map(ULong::toLong)
    },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val maxTurns: Int = 3,
) {
    private val _state = MutableStateFlow(TapeAskUiState())
    val state: StateFlow<TapeAskUiState> = _state.asStateFlow()

    @Volatile
    private var activeCancelFlag: AtomicBoolean? = null

    @Volatile
    private var sessionEpoch = 0

    private val answerLock = Any()

    fun ask(question: String) {
        val trimmed = question.trim()
        if (trimmed.isEmpty()) return
        if (_state.value.phase == TapeAskPhase.Generating) return
        scope.launch { runAsk(trimmed) }
    }

    fun stop() {
        activeCancelFlag?.set(true)
    }

    fun reset() {
        sessionEpoch += 1
        activeCancelFlag?.set(true)
        activeCancelFlag = null
        _state.value = TapeAskUiState()
    }

    suspend fun runAsk(question: String) {
        val trimmed = question.trim()
        if (trimmed.isEmpty()) return
        val epoch = ++sessionEpoch
        val turnCancelled = AtomicBoolean(false)
        activeCancelFlag = turnCancelled
        _state.value = _state.value.copy(
            phase = TapeAskPhase.Generating,
            question = trimmed,
            answer = "",
            citedTimestampsMs = emptyList(),
            waitingForProcessing = false,
            error = null,
        )
        if (!backend.hasModel) {
            _state.value = _state.value.copy(phase = TapeAskPhase.NoModel)
            if (activeCancelFlag === turnCancelled) activeCancelFlag = null
            return
        }
        try {
            val priorTurns = _state.value.turns
            val prompt = withContext(ioDispatcher) {
                backend.buildPrompt(captureId, trimmed, priorTurns)
            }
            if (epoch != sessionEpoch) return
            withContext(ioDispatcher) { backend.unloadEmbeddingEngine() }
            if (epoch != sessionEpoch) return
            val accumulated = StringBuilder()
            val full = withContext(ioDispatcher) {
                backend.streamPrompt(
                    systemPrompt = prompt.systemPrompt,
                    userPrompt = prompt.userPrompt,
                    cancelFlag = { turnCancelled.get() },
                    onToken = { piece ->
                        if (turnCancelled.get() || epoch != sessionEpoch) {
                            false
                        } else {
                            val snapshot = synchronized(answerLock) {
                                accumulated.append(piece)
                                accumulated.toString()
                            }
                            _state.value = _state.value.copy(answer = snapshot)
                            true
                        }
                    },
                    onBusyWait = { busy ->
                        if (epoch == sessionEpoch) {
                            _state.value = _state.value.copy(waitingForProcessing = busy)
                        }
                    },
                )
            }
            if (epoch != sessionEpoch) return
            val finalAnswer = if (full.isEmpty()) {
                synchronized(answerLock) { accumulated.toString() }
            } else {
                full
            }
            val nextTurns = if (finalAnswer.isNotBlank()) {
                (_state.value.turns + AskTurn(trimmed, finalAnswer)).takeLast(maxTurns)
            } else {
                _state.value.turns
            }
            _state.value = _state.value.copy(
                phase = if (turnCancelled.get()) TapeAskPhase.Stopped else TapeAskPhase.Answered,
                answer = finalAnswer,
                citedTimestampsMs = extractCitations(finalAnswer),
                waitingForProcessing = false,
                turns = nextTurns,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (epoch == sessionEpoch) {
                _state.value = _state.value.copy(
                    phase = TapeAskPhase.Failed,
                    error = e.message ?: "ask failed",
                    waitingForProcessing = false,
                )
            }
        } finally {
            if (activeCancelFlag === turnCancelled) {
                activeCancelFlag = null
            }
        }
    }
}
