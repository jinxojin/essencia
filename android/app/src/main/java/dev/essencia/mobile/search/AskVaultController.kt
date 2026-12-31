package dev.essencia.mobile.search

import androidx.compose.runtime.Stable
import dev.essencia.mobile.home.taskDueDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import uniffi.essencia_core.CaptureFfi
import uniffi.essencia_core.TaskFfi

/**
 * ADR-0109 §5 grounded Ask Vault session (phase 4): an ephemeral,
 * local-only Q&A over the vault — retrieved sources in, one streamed
 * grounded answer out. No synced table, no sync events, no schema
 * coupling: [turns] live in memory for the session and die with the
 * process or [reset] (the dock's "New question").
 *
 * Threading: [ask] hops onto [scope] (the scaffold/main scope from the
 * UI); every blocking backend call runs on [ioDispatcher]; [onToken]
 * fires from the engine thread, so the accumulator is lock-guarded and
 * state flows through the thread-safe [MutableStateFlow] (never Compose
 * `mutableStateOf` off-main). One session at a time: a second [ask]
 * while [AskVaultPhase.Generating] is ignored; [stop] keeps the partial
 * text, [reset] clears the session and epochs out any in-flight stream.
 *
 * Honesty: with no text model installed the session reports
 * [AskVaultPhase.NoModel] and calls nothing; an empty retrieval refuses
 * with a fixed "couldn't find" line and never touches the engine; a
 * failed retrieval/generation surfaces [AskVaultPhase.Failed] with the
 * engine's message — an answer is never fabricated.
 */
enum class AskVaultPhase {
    /** Fresh session or after [reset]. */
    Idle,

    /** No text model installed — calm empty state, nothing retrieved. */
    NoModel,

    /** Retrieval and/or generation in flight. */
    Generating,

    /** A grounded answer (or the empty-retrieval refusal) landed. */
    Answered,

    /** [stop] landed mid-stream; [AskVaultUiState.answer] is partial. */
    Stopped,

    /** Retrieval or generation failed; [AskVaultUiState.error] explains. */
    Failed,
}

/** One prior question/answer pair of the ephemeral session (never synced). */
data class AskTurn(val question: String, val answer: String)

/** Full Tape -> Ask Vault conversation handoff (2026-12-30 Pass 1.3):
 *  what the inspector's inline tape Q&A carries into the vault session —
 *  the tape capture (with its live transcript), the carried turns, the
 *  newest citation's seek offset (optional), and the inspector's draft
 *  question (seeds the dock field, never auto-submits). */
data class TapeAskHandoff(
    val capture: CaptureFfi,
    val turns: List<AskTurn>,
    val latestCitedTimestampMs: Long? = null,
    val draftQuestion: String = "",
)

/** One tape seek anchor behind an Ask source pill (ADR-0113): the
 *  capture the citation points at plus the audio offset its matched
 *  excerpt turn starts at, so tapping the pill seeks the inspector
 *  player. Only real scored turns anchor a seek — never invented. */
data class AskCaptureAnchor(val captureId: String, val seekMs: Long)

/** Immutable snapshot of the Ask Vault session for the Search tab UI. */
data class AskVaultUiState(
    val phase: AskVaultPhase = AskVaultPhase.Idle,
    val question: String = "",
    val answer: String = "",
    /** Session memory, oldest first, capped at the controller's limit. */
    val turns: List<AskTurn> = emptyList(),
    /** Retrieved sources behind the current answer (Sources chips). */
    val captureSources: List<CaptureFfi> = emptyList(),
    val taskSources: List<TaskFfi> = emptyList(),
    /** Tape seek anchors per capture (ADR-0113): captures whose matched
     *  excerpt turn scores above zero, driving the "[n] Title · MM:SS"
     *  pills and the inspector audio seek on tap. */
    val captureAnchors: List<AskCaptureAnchor> = emptyList(),
    /** Inline `[n]` citations in [answer], unique ascending, in range. */
    val citedIndices: List<Int> = emptyList(),
    /** Inline `[Tn]` task citations in [answer], unique ascending. */
    val citedTaskIndices: List<Int> = emptyList(),
    /** True while the backend waits behind in-flight capture processing
      *  (ADR-0109 §4, review bug 4): the turn card shows the honest
      *  "Waiting for capture processing…" line instead of a blank
      *  answer while the generation engine is unavailable. */
    val waitingForProcessing: Boolean = false,
    val error: String? = null,
)

/** Top-N retrieval cap per source family (ADR-0109 §5: top 5 captures
 *  plus top 5 tasks). */
const val ASK_MAX_SOURCES = 5

/** Fixed refusal for the empty-retrieval short-circuit: the model is
 *  never called to invent an answer the vault cannot ground. */
const val ASK_NO_MATCH_ANSWER =
    "I couldn't find anything in your vault that matches this question."

/** Temporal/due words that merge upcoming tasks into the retrieval
 *  (ADR-0109 §5). Kept in sync with the Rust `has_temporal_hint` in
 *  `essencia-inference/src/ask.rs` — change both together. The
 *  production wiring may instead inject the FFI-backed detector. */
internal val ASK_TEMPORAL_HINTS: List<String> = listOf(
    "today",
    "tonight",
    "tomorrow",
    "yesterday",
    "weekend",
    "week",
    "month",
    "monday",
    "tuesday",
    "wednesday",
    "thursday",
    "friday",
    "saturday",
    "sunday",
    "due",
    "deadline",
    "scheduled",
    "upcoming",
    "overdue",
    "when",
    "date",
    "soon",
    "morning",
    "afternoon",
    "evening",
    "night",
    "reminder",
    "noon",
)

/** Word-boundary temporal hint (mirror of the Rust detector): "validate"
 *  never trips "date", "update" never trips "date". */
internal fun hasTemporalHint(question: String): Boolean {
    val lowered = question.lowercase()
    return ASK_TEMPORAL_HINTS.any { hint -> containsWord(lowered, hint) }
}

/** Substring [needle] in [haystack] at a non-alphanumeric boundary. */
private fun containsWord(haystack: String, needle: String): Boolean {
    var searchFrom = 0
    while (true) {
        val index = haystack.indexOf(needle, searchFrom)
        if (index < 0) return false
        val beforeOk = index == 0 || !haystack[index - 1].isLetterOrDigit()
        val end = index + needle.length
        val afterOk = end >= haystack.length || !haystack[end].isLetterOrDigit()
        if (beforeOk && afterOk) return true
        searchFrom = index + 1
    }
}

/** Grounded capture excerpt handed to Ask Vault's prompt builder
 *  (ADR-0109 §5): joins distinct non-blank `summary`, `body`,
 *  `transcript`, and `imageCaption` lines instead of `capturePreview`,
 *  which stops at `summary` and drops dates/times/details in `body` or
 *  voice transcripts. Rust's `build_ask_prompt` handles char budgeting. */
internal fun askCaptureContextText(capture: CaptureFfi): String =
    listOfNotNull(
        capture.summary.trim().ifEmpty { null },
        capture.body.trim().ifEmpty { null },
        capture.transcript?.trim()?.ifEmpty { null },
        capture.imageCaption?.trim()?.ifEmpty { null },
    )
        .distinct()
        .joinToString("\n")

// STRICT + absolute year (`uuuu`), matching TaskDueEditor's stamp
// format: the all-day date and the timed `YYYY-MM-DD HH:mm` renders
// of [askTaskDueText].
private val askDueDateFormatter: DateTimeFormatter =
    DateTimeFormatter.ofPattern("uuuu-MM-dd", Locale.ENGLISH)
private val askDueStampFormatter: DateTimeFormatter =
    DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm", Locale.ENGLISH)

/** Due text for a task's prompt context block (review bug 3): the
 *  structured `dueAt` rendered as `YYYY-MM-DD HH:mm` for a timed due
 *  and date-only `YYYY-MM-DD` for an all-day (midnight `T00:00:00` or
 *  bare-date) due — the extraction-time `dueLabel` snapshot is only
 *  the fallback when no structured stamp exists, and the pipeline's
 *  case-insensitive "No due date" sentinel ([taskHasAnyDue]'s no-due
 *  rule) never counts. Mirrors the `(due ...)` parenthetical Rust's
 *  `build_ask_prompt` renders. */
internal fun askTaskDueText(task: TaskFfi): String {
    val due = taskDueDateTime(task)
    if (due != null) {
        return if (due.toLocalTime() == LocalTime.MIDNIGHT) {
            due.toLocalDate().format(askDueDateFormatter)
        } else {
            due.format(askDueStampFormatter)
        }
    }
    val label = task.dueLabel.trim()
    return if (label.isEmpty() || label.equals("No due date", ignoreCase = true)) {
        ""
    } else {
        label
    }
}

/** Inline `[n]` capture citations of [answer]: unique, ascending, only
 *  `1..maxIndex` — mirrors the Rust `extract_cited_indices` so the UI
 *  chips and any native-side parsing never drift. */
internal fun parseCitedIndices(answer: String, maxIndex: Int): List<Int> =
    Regex("""\[(\d{1,9})\]""")
        .findAll(answer)
        .mapNotNull { match -> match.groupValues[1].toIntOrNull() }
        .filter { it in 1..maxIndex }
        .toSortedSet()
        .toList()

/** Inline `[Tn]` task citations of [answer]: unique, ascending, only
 *  `1..maxIndex` (mirrors the capture parser for task Sources chips). */
internal fun parseCitedTaskIndices(answer: String, maxIndex: Int): List<Int> =
    Regex("""\[T(\d{1,9})\]""")
        .findAll(answer)
        .mapNotNull { match -> match.groupValues[1].toIntOrNull() }
        .filter { it in 1..maxIndex }
        .toSortedSet()
        .toList()

/** Exact 0-based indices of the retrieved captures/tasks the prompt
 *  budget actually renders (T32; citation number = index + 1). The
 *  controller filters sources, anchors, and citation validation to
 *  these: a budget-dropped tail item was never shown to the model
 *  and must never surface as a source or validate as cited. */
data class AskRenderedSourceIndices(
    val captureIndices: List<Int>,
    val taskIndices: List<Int>,
)

/** Targeted tape excerpts resolved for one Ask turn (ADR-0113):
 *  seek anchors for the source pills plus per-capture excerpt texts
 *  handed directly to [AskVaultBackend.generateStream] without mutable
 *  shared state. */
data class TapeExcerptsResolution(
    val anchors: List<AskCaptureAnchor> = emptyList(),
    val excerptTexts: Map<String, String> = emptyMap(),
)

/**
 * The narrow engine + store surface [AskVaultController] drives. Every
 * method is blocking and runs on the controller's IO dispatcher; the
 * seam keeps the whole session unit-testable on the JVM (no Android, no
 * native libs). The production adapter (phase 5) resolves the prompt
 * with the pure Rust `build_ask_prompt` FFI bridge and streams through
 * the resident engine (LiteRT-LM via `CaptureProcessor.streamAskTurn`,
 * or llama.cpp via `stream_ask_llama`).
 */
interface AskVaultBackend {
    /** True when a text model is installed for grounded generation. */
    val hasModel: Boolean

    /** Ask capture search for [question], best first: hybrid/FTS5
     *  strict AND first, then the stopword-stripped relaxed fill when
     *  strict underfills (T28). Ask-only relaxation — the Search tab
     *  keeps strict AND and never routes through this backend. */
    fun searchCaptures(question: String, limit: Int): List<CaptureFfi>

    /** Ask task search for [question]: strict AND first, then the
     *  relaxed any-term fill (T28). */
    fun searchTasks(question: String, limit: Int): List<TaskFfi>

    /** Active upcoming tasks — merged into the retrieval on temporal hints. */
    fun listUpcomingTasks(limit: Int): List<TaskFfi>

    /** RAM handoff (ADR-0011/0109 §4): drop the resident embedder before
     *  generation loads the text engine. Never fails. */
    fun unloadEmbeddingEngine()

    /** Targeted tape excerpts for the turn's tape captures (ADR-0113):
      *  resolve one seek anchor per capture whose matched excerpt turn
      *  scored above zero, and swap the head-truncated tape transcript
      *  context for the excerpt inside [generateStream]. Runs on the
      *  controller's IO dispatcher (blocking FFI). Default: no anchors
      *  and no context swap. */
    fun resolveTapeExcerpts(
        question: String,
        captures: List<CaptureFfi>,
    ): TapeExcerptsResolution = TapeExcerptsResolution()

    /** Which of [captures]/[tasks] the prompt char budget actually
     *  renders for this turn (T32), resolved with the same prompt
     *  builder [generateStream] uses — including [tapeExcerptTexts],
     *  whose lengths move the budget cut. Runs on the controller's IO
     *  dispatcher (blocking FFI in production). Default: everything
     *  renders (test fakes with no budgeter). */
    fun renderedSourceIndices(
        question: String,
        captures: List<CaptureFfi>,
        tasks: List<TaskFfi>,
        turns: List<AskTurn>,
        tapeExcerptTexts: Map<String, String> = emptyMap(),
    ): AskRenderedSourceIndices = AskRenderedSourceIndices(
        captureIndices = captures.indices.toList(),
        taskIndices = tasks.indices.toList(),
    )

    /** One grounded streaming turn. The backend renders the prompt from
     *  the retrieved items + [turns] and pushes each decoded chunk
     *  through [onToken]; a `false` return or a true [cancelFlag] stops
     *  the stream and the partial text is returned (never an error).
     *  [onBusyWait] reports the ADR-0109 §4 engine-busy gate: `true`
     *  while the backend waits behind in-flight capture processing,
     *  `false` when it proceeds (or gives up). */
    fun generateStream(
        question: String,
        captures: List<CaptureFfi>,
        tasks: List<TaskFfi>,
        turns: List<AskTurn>,
        cancelFlag: () -> Boolean,
        onToken: (String) -> Boolean,
        onBusyWait: (Boolean) -> Unit = {},
        tapeExcerptTexts: Map<String, String> = emptyMap(),
    ): String
}

/** Scaffold-owned ephemeral Ask Vault session controller (ADR-0109 §5). */
@Stable
class AskVaultController(
    private val scope: CoroutineScope,
    private val backend: AskVaultBackend,
    /** Temporal-hint detector (injectable; defaults to the Kotlin mirror
     *  of the Rust `has_temporal_hint`). */
    private val temporalHint: (String) -> Boolean = ::hasTemporalHint,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** Session memory cap (ADR-0109 §5: last 3 turns; the prompt budget
     *  in Rust keeps the newest 2). */
    private val maxTurns: Int = 3,
) {
    private val _state = MutableStateFlow(AskVaultUiState())

    /** Session snapshot for the Search tab (thread-safe reads). */
    val state: StateFlow<AskVaultUiState> = _state.asStateFlow()

    /** Per-turn cancel flag ([runAsk] installs one; [stop]/[reset]/
     *  [seedFromTapeConversation] flip and clear it) — never shared
     *  across turns, so a stale Stop can never abort a fresh run. */
    @Volatile
    private var activeCancelFlag: AtomicBoolean? = null

    /** Bumped by every [runAsk]/[reset]/[stop]/[seedFromTapeConversation]:
     *  a stream finalizing under an older epoch writes nothing, so a reset
     *  or a mid-stream stop can never be resurrected by the turn it
     *  cancelled. */
    @Volatile
    private var sessionEpoch = 0

    /** Lock-guarded state + accumulator: [onToken] fires on the engine
     *  thread; [stop]/[reset]/[seedFromTapeConversation] transition the
     *  session under the same lock, so a stop lands atomically between
     *  tokens (never after a stale token re-renders). */
    private val answerLock = Any()

    /** Submits one question; ignored while blank or while a generation
     *  is in flight (one session at a time). */
    fun ask(question: String) {
        val trimmed = question.trim()
        if (trimmed.isEmpty()) return
        if (_state.value.phase == AskVaultPhase.Generating) return
        scope.launch { runAsk(trimmed) }
    }

    /** Instant mid-stream stop (2026-12-30 Pass 1.3): under the state
     *  lock, flips the per-turn cancel flag, epochs out the stream, and
     *  transitions to [AskVaultPhase.Stopped] immediately with the
     *  partial text already in [turns] and its citations parsed — the
     *  UI flips without waiting for a token boundary. A stop outside
     *  [AskVaultPhase.Generating] is a no-op (never clobbers a settled
     *  or failed turn). */
    fun stop() {
        synchronized(answerLock) {
            val current = _state.value
            if (current.phase != AskVaultPhase.Generating) return
            activeCancelFlag?.set(true)
            activeCancelFlag = null
            sessionEpoch += 1
            // Stopping before token 1 keeps the session turn-free; a
            // partial answer becomes the turn's answer here, exactly as
            // [runAsk]'s finalization would have.
            val nextTurns = if (current.answer.isNotBlank()) {
                (current.turns + AskTurn(current.question, current.answer)).takeLast(maxTurns)
            } else {
                current.turns
            }
            _state.value = current.copy(
                phase = AskVaultPhase.Stopped,
                waitingForProcessing = false,
                turns = nextTurns,
                citedIndices = parseCitedIndices(current.answer, current.captureSources.size),
                citedTaskIndices = parseCitedTaskIndices(current.answer, current.taskSources.size),
            )
        }
    }

    /** "New question" reset: epochs out and stops any in-flight stream,
     *  then clears the whole ephemeral session (turns, sources, answer). */
    fun reset() {
        synchronized(answerLock) {
            sessionEpoch += 1
            activeCancelFlag?.set(true)
            activeCancelFlag = null
            _state.value = AskVaultUiState()
        }
    }

    /** Full Tape -> Ask Vault conversation handoff (2026-12-30 Pass 1.3):
     *  seeds this session from the inspector's inline tape Q&A — carried
     *  turns, the tape as the single capture source, an optional seek
     *  anchor from the newest citation, and citation index [1] highlighted
     *  for the carried answer. An empty handoff resets to the fresh idle
     *  session (nothing carried, nothing fabricated). */
    fun seedFromTapeConversation(handoff: TapeAskHandoff) {
        synchronized(answerLock) {
            sessionEpoch += 1
            activeCancelFlag?.set(true)
            activeCancelFlag = null
            if (handoff.turns.isEmpty()) {
                _state.value = AskVaultUiState()
                return
            }
            val seededTurns = handoff.turns.takeLast(maxTurns)
            val lastTurn = seededTurns.last()
            _state.value = AskVaultUiState(
                phase = AskVaultPhase.Answered,
                question = lastTurn.question,
                answer = lastTurn.answer,
                turns = seededTurns,
                captureSources = listOf(handoff.capture),
                taskSources = emptyList(),
                captureAnchors = handoff.latestCitedTimestampMs?.let {
                    listOf(AskCaptureAnchor(handoff.capture.id, it))
                } ?: emptyList(),
                citedIndices = listOf(1),
                citedTaskIndices = emptyList(),
                waitingForProcessing = false,
                error = null,
            )
        }
    }

    /** One grounded turn: retrieve (hybrid/FTS + tasks), short-circuit an
     *  empty vault, hand RAM over, stream the answer, parse citations.
     *  Suspending so tests drive it deterministically; [ask] launches it. */
    suspend fun runAsk(question: String) {
        val trimmed = question.trim()
        if (trimmed.isEmpty()) return
        val turnCancelled = AtomicBoolean(false)
        val epoch = synchronized(answerLock) {
            val next = ++sessionEpoch
            activeCancelFlag = turnCancelled
            _state.value = _state.value.copy(
                phase = AskVaultPhase.Generating,
                question = trimmed,
                answer = "",
                error = null,
                // Review nit 6: the previous turn's sources/citations must
                // never hang under the new question while it generates —
                // cleared here, re-set by this turn's retrieval.
                captureSources = emptyList(),
                taskSources = emptyList(),
                captureAnchors = emptyList(),
                citedIndices = emptyList(),
                citedTaskIndices = emptyList(),
                waitingForProcessing = false,
            )
            next
        }
        // Honest no-model state: nothing is retrieved or generated.
        if (!backend.hasModel) {
            synchronized(answerLock) {
                if (epoch == sessionEpoch) {
                    _state.value = _state.value.copy(phase = AskVaultPhase.NoModel)
                }
                if (activeCancelFlag === turnCancelled) activeCancelFlag = null
            }
            return
        }
        try {
            val (retrievedCaptures, retrievedTasks) =
                withContext(ioDispatcher) { retrieve(trimmed) }
            synchronized(answerLock) {
                if (epoch != sessionEpoch) return
                if (retrievedCaptures.isEmpty() && retrievedTasks.isEmpty()) {
                    // Empty-retrieval short-circuit: a fixed refusal, never
                    // a model call that could invent grounding.
                    _state.value = _state.value.copy(
                        phase = AskVaultPhase.Answered,
                        answer = ASK_NO_MATCH_ANSWER,
                        captureSources = emptyList(),
                        taskSources = emptyList(),
                        captureAnchors = emptyList(),
                        citedIndices = emptyList(),
                        citedTaskIndices = emptyList(),
                        waitingForProcessing = false,
                    )
                    return
                }
            }
            // ADR-0113 tape grounding: resolve the targeted tape excerpts
            // and seek anchors on the IO worker (blocking FFI). The backend
            // swaps the head-truncated tape transcript context for the
            // excerpt inside generateStream; the anchors drive the
            // "[n] Title · MM:SS" pills.
            val tapeResolution = withContext(ioDispatcher) {
                backend.resolveTapeExcerpts(trimmed, retrievedCaptures)
            }
            if (epoch != sessionEpoch) return
            // T32: the prompt budget may drop tail items whole. Resolve
            // the exact rendered indices (with the tape excerpts, whose
            // lengths move the cut) and filter everything downstream —
            // sources, anchors, the generation input, and citation
            // validation — to rendered items only. Rendered items are a
            // rank-order prefix, so citation numbering is preserved.
            val priorTurns = _state.value.turns
            val rendered = withContext(ioDispatcher) {
                backend.renderedSourceIndices(
                    trimmed,
                    retrievedCaptures,
                    retrievedTasks,
                    priorTurns,
                    tapeResolution.excerptTexts,
                )
            }
            val captures = rendered.captureIndices
                .filter { it in retrievedCaptures.indices }
                .distinct()
                .map { retrievedCaptures[it] }
            val tasks = rendered.taskIndices
                .filter { it in retrievedTasks.indices }
                .distinct()
                .map { retrievedTasks[it] }
            val renderedCaptureIds = captures.map { it.id }.toSet()
            val anchors = tapeResolution.anchors
                .filter { it.captureId in renderedCaptureIds }
            val excerptTexts = tapeResolution.excerptTexts
                .filterKeys { it in renderedCaptureIds }
            synchronized(answerLock) {
                if (epoch != sessionEpoch) return
                if (captures.isEmpty() && tasks.isEmpty()) {
                    // Retrieved items existed but none fit the prompt
                    // budget: nothing grounds an answer, so refuse
                    // exactly like an empty retrieval — never call the
                    // model with an item-free prompt.
                    _state.value = _state.value.copy(
                        phase = AskVaultPhase.Answered,
                        answer = ASK_NO_MATCH_ANSWER,
                        captureSources = emptyList(),
                        taskSources = emptyList(),
                        captureAnchors = emptyList(),
                        citedIndices = emptyList(),
                        citedTaskIndices = emptyList(),
                        waitingForProcessing = false,
                    )
                    return
                }
                _state.value = _state.value.copy(
                    captureSources = captures,
                    taskSources = tasks,
                    captureAnchors = anchors,
                )
            }
            // RAM handoff (ADR-0011/0109 §4): the embedder must not
            // co-reside with the generation engine.
            withContext(ioDispatcher) { backend.unloadEmbeddingEngine() }
            if (epoch != sessionEpoch) return
            val accumulated = StringBuilder()
            val full = withContext(ioDispatcher) {
                backend.generateStream(
                    question = trimmed,
                    captures = captures,
                    tasks = tasks,
                    turns = priorTurns,
                    cancelFlag = { turnCancelled.get() },
                    onToken = { piece ->
                        // Under the state lock so an instant [stop]
                        // (which bumps the epoch and flips this flag in
                        // the same critical section) always wins the race
                        // against this late token.
                        synchronized(answerLock) {
                            if (turnCancelled.get() || epoch != sessionEpoch) {
                                false
                            } else {
                                accumulated.append(piece)
                                _state.value = _state.value.copy(answer = accumulated.toString())
                                true
                            }
                        }
                    },
                    // ADR-0109 §4 busy gate: the backend reports the
                    // capture-processing wait so the turn card shows the
                    // honest status line instead of a blank answer.
                    onBusyWait = { busy ->
                        synchronized(answerLock) {
                            if (epoch == sessionEpoch) {
                                _state.value = _state.value.copy(
                                    waitingForProcessing = busy,
                                )
                            }
                        }
                    },
                    tapeExcerptTexts = excerptTexts,
                )
            }
            synchronized(answerLock) {
                if (epoch != sessionEpoch) return
                // The backend's return value is authoritative; the guarded
                // accumulator is the fallback if a backend streams but
                // returns empty.
                val finalAnswer = if (full.isEmpty()) {
                    accumulated.toString()
                } else {
                    full
                }
                // Stopping before token 1 (prefill or busy-wait) must not
                // leave an empty answer card in UI memory or send a blank
                // assistant turn in future prompt history.
                val nextTurns = if (finalAnswer.isNotBlank()) {
                    (_state.value.turns + AskTurn(trimmed, finalAnswer)).takeLast(maxTurns)
                } else {
                    _state.value.turns
                }
                _state.value = _state.value.copy(
                    phase = if (turnCancelled.get()) {
                        AskVaultPhase.Stopped
                    } else {
                        AskVaultPhase.Answered
                    },
                    answer = finalAnswer,
                    // T32: validation bounds are the rendered counts —
                    // a citation to a budget-dropped tail item (never
                    // shown to the model) never validates.
                    citedIndices = parseCitedIndices(finalAnswer, captures.size),
                    citedTaskIndices = parseCitedTaskIndices(finalAnswer, tasks.size),
                    waitingForProcessing = false,
                    turns = nextTurns,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            synchronized(answerLock) {
                if (epoch == sessionEpoch) {
                    _state.value = _state.value.copy(
                        phase = AskVaultPhase.Failed,
                        error = e.message ?: "ask failed",
                        // A wait that gave up (or any failure) must never
                        // leave the busy line stuck under the banner.
                        waitingForProcessing = false,
                    )
                }
            }
        } finally {
            synchronized(answerLock) {
                if (activeCancelFlag === turnCancelled) {
                    activeCancelFlag = null
                }
            }
        }
    }

    /** Top-5 hybrid/FTS captures + top-5 tasks, merging upcoming tasks
     *  in only when the question carries a temporal hint (ADR-0109 §5). */
    private fun retrieve(question: String): Pair<List<CaptureFfi>, List<TaskFfi>> {
        val captures = backend.searchCaptures(question, ASK_MAX_SOURCES)
            .distinctBy { it.id }
            .take(ASK_MAX_SOURCES)
        val matched = backend.searchTasks(question, ASK_MAX_SOURCES)
        val tasks = if (temporalHint(question)) {
            (matched + backend.listUpcomingTasks(ASK_MAX_SOURCES))
        } else {
            matched
        }
            .distinctBy { it.id }
            .take(ASK_MAX_SOURCES)
        return captures to tasks
    }
}
