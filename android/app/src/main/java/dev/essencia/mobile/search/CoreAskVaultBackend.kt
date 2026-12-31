package dev.essencia.mobile.search

import android.content.Context
import dev.essencia.mobile.home.CaptureProcessor
import dev.essencia.mobile.home.CustomEndpointDriver
import dev.essencia.mobile.home.LiteRtDriverHolder
import dev.essencia.mobile.models.CustomEndpointStore
import dev.essencia.mobile.models.EngineConfig
import dev.essencia.mobile.models.EngineConfigStore
import dev.essencia.mobile.models.InferenceEngine
import dev.essencia.mobile.models.LiteRtImport
import dev.essencia.mobile.models.ModelRegistry
import dev.essencia.mobile.models.ModelTask
import dev.essencia.mobile.models.NativeCpuGate
import uniffi.essencia_core.CaptureFfi
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_core.TaskFfi
import dev.essencia.mobile.library.TapeAskBackend
import uniffi.essencia_core.TapeAskPriorTurnFfi
import uniffi.essencia_core.TapeAskPromptFfi
import uniffi.essencia_mobile.AskCaptureContextFfi
import uniffi.essencia_mobile.AskPromptFfi
import uniffi.essencia_mobile.AskRuntimeConfigFfi
import uniffi.essencia_mobile.AskTaskContextFfi
import uniffi.essencia_mobile.AskTokenCallback
import uniffi.essencia_mobile.AskTurnFfi
import uniffi.essencia_mobile.buildAskPrompt
import uniffi.essencia_mobile.streamAskLlama
import java.io.File
import kotlinx.coroutines.runBlocking

/** Single-slot holder breaking the scaffold's Ask controller ↔ indexer
 *  construction cycle: the indexer's busy gate reads the controller
 *  (created first), the Ask backend's retrieval reads the indexer
 *  (wired immediately after). Retrieval only ever runs on a user
 *  action, long after both are set. */
internal class AskIndexerHolder {
    @Volatile
    var indexer: EmbeddingIndexer? = null
}

/** Prompt-budget mirror of the Rust `essencia_inference::ask`
 *  `ASK_CONTEXT_CHARS_LITE` / `ASK_CONTEXT_CHARS_STANDARD` (3,600 /
 *  6,400 chars ≈ the 900 / 1,600 context-token budgets of ADR-0109 §5)
 *  — change both together. */
private const val ASK_CONTEXT_CHARS_LITE = 3_600
private const val ASK_CONTEXT_CHARS_STANDARD = 6_400

/** Invariant (ADR-0109 §4): bounded honest wait behind in-flight
 *  capture processing — 60 s ceiling, 250 ms poll. */
private const val ASK_PROCESSING_WAIT_NANOS = 60_000_000_000L
private const val ASK_PROCESSING_WAIT_POLL_MS = 250L

/** Production [AskVaultBackend] (ADR-0109 §5, phase 5): hybrid/FTS
 *  retrieval through [EmbeddingIndexer] plus core task search, the pure
 *  Rust prompt budgeter ([buildAskPrompt]), calibrated llama.cpp
 *  streaming ([streamAskLlama] with bench-derived [AskRuntimeConfigFfi]
 *  threads), and the process-scoped LiteRT-LM driver
 *  ([CaptureProcessor.streamAskTurn]) for the experimental engine. Every
 *  method is blocking and runs on the controller's IO dispatcher;
 *  failures propagate honestly (never a fabricated answer) into the
 *  controller's Failed phase. */
class CoreAskVaultBackend(
    private val context: Context,
    private val getHandle: () -> CoreHandle?,
    private val processor: CaptureProcessor,
    private val indexer: () -> EmbeddingIndexer?,
    /** Trashed capture ids (review bug 3): tasks whose source capture
      *  is in Trash never surface in Ask retrieval — the same rule as
      *  the Search TASKS list. Read from the backend's IO worker (the
      *  scaffold wires the live session set; snapshot reads are
      *  thread-safe, like the indexer's busy gates). */
    private val getTrashedCaptureIds: () -> Set<String>,
) : AskVaultBackend, TapeAskBackend {

    private val modelsDir: File get() = File(context.filesDir, "models")

    /** True when a text model is installed for grounded generation: the
     *  active LiteRT bundle on disk for the experimental engine, else a
     *  resolved (CPU-gate-accepted) GGUF text model — the same
     *  resolution rules [CaptureProcessor.resolveSelection] applies. */
    override val hasModel: Boolean
        get() {
            val engineConfig = EngineConfigStore.load(context)
            return when (engineConfig.engine) {
                InferenceEngine.LITERT_EXPERIMENTAL ->
                    LiteRtImport.activeModelFile(
                        modelsDir,
                        engineConfig.activeLiteRtPresetId,
                    ) != null
                InferenceEngine.CUSTOM_ENDPOINT ->
                    CustomEndpointStore.load(context).isConfigured
                InferenceEngine.LLAMA_STABLE ->
                    ModelRegistry(context).resolvedModelPath(ModelTask.TEXT) != null &&
                        NativeCpuGate.deviceSupported()
            }
        }

    /** Hybrid retrieval with the indexer's own idle/busy gating: the
     *  embedder never competes with the generation engine this same turn
     *  is about to load (ADR-0109 §4 RAM handoff). */
    override fun searchCaptures(question: String, limit: Int): List<CaptureFfi> {
        val indexer = indexer() ?: error("ask indexer is not wired")
        // The controller invokes backends on its IO dispatcher; bridging
        // the suspend search here blocks only that worker (the indexer's
        // blocking legs hop to the shared IO pool on their own).
        // `allowDuringAsk = true`: retrieval runs BEFORE generation and
        // `unloadEmbeddingEngine()`, so the controller's Generating phase
        // must not downgrade its own hybrid search to plain FTS5.
        // `forAsk = true` (T28): both legs route through the core Ask
        // entries (strict first, relaxed fill) — the Search tab's
        // strict AND is untouched.
        return runBlocking {
            indexer.searchHybridOrFts(
                question,
                limit.toUInt(),
                allowDuringAsk = true,
                forAsk = true,
            )
        }
    }

    override fun searchTasks(question: String, limit: Int): List<TaskFfi> {
        val trashed = getTrashedCaptureIds()
        return requireNotNull(getHandle()) { "workspace is not open" }
            // T28 Ask entry: strict AND first, relaxed fill after.
            .searchTasksForAsk(question, limit.toUInt())
            // Invariant: a task whose source capture is trashed is
            // hidden everywhere else — Ask retrieval hides it too.
            .filter { it.captureId == null || it.captureId !in trashed }
    }

    override fun listUpcomingTasks(limit: Int): List<TaskFfi> {
        val trashed = getTrashedCaptureIds()
        return requireNotNull(getHandle()) { "workspace is not open" }
            .listTasks((limit * 10).coerceAtLeast(50).toUInt())
            .filter { it.status != "completed" }
            .filter { it.captureId == null || it.captureId !in trashed }
            .sortedWith(
                compareBy<TaskFfi>(
                    { it.dueAt == null },
                    { it.dueAt ?: "" },
                ),
            )
            .take(limit)
    }

    /** RAM handoff (ADR-0011/0109 §4): drop the resident embedder before
     *  the generation engine loads. Never fails (no-op in pure builds). */
    override fun unloadEmbeddingEngine() {
        // Fully qualified: the unqualified name would resolve to this
        // very member (infinite recursion).
        uniffi.essencia_mobile.unloadEmbeddingEngine()
    }

    /** ADR-0113: resolve one seek anchor per tape capture whose matched
      *  excerpt turn scored above zero, and return the excerpt texts so
      *  [generateStream] grounds each tape from its relevant turns
      *  without mutable shared state. Non-tape captures and unmatched
      *  tapes contribute nothing (the honesty rule). */
    override fun resolveTapeExcerpts(
        question: String,
        captures: List<CaptureFfi>,
    ): TapeExcerptsResolution {
        val handle = getHandle() ?: return TapeExcerptsResolution()
        val anchors = mutableListOf<AskCaptureAnchor>()
        val texts = mutableMapOf<String, String>()
        for (capture in captures) {
            if (!isTapeCapture(capture)) continue
            val excerpt = runCatching {
                handle.selectTapeExcerptForAsk(capture.id, question, 1_200u)
            }.getOrNull() ?: continue
            if (excerpt.text.isBlank()) continue
            texts[capture.id] = excerpt.text
            // u64 -> Long at the FFI boundary (repo convention); tape
            // offsets are milliseconds from the recording head, never
            // near the Long range.
            val seekMs = excerpt.bestTimestampMs
                ?: excerpt.matchedAnchors.firstOrNull()?.startMs
            if (seekMs != null) anchors += AskCaptureAnchor(capture.id, seekMs.toLong())
        }
        return TapeExcerptsResolution(anchors = anchors, excerptTexts = texts)
    }

    override fun buildPrompt(
        captureId: String,
        question: String,
        turns: List<AskTurn>,
    ): TapeAskPromptFfi {
        val registry = ModelRegistry(context)
        val engineConfig = EngineConfigStore.load(context)
        return requireNotNull(getHandle()) { "workspace is not open" }.buildTapeAskPrompt(
            captureId = captureId,
            question = question,
            turns = turns.map { turn ->
                TapeAskPriorTurnFfi(question = turn.question, answer = turn.answer)
            },
            maxContextChars = askContextBudget(engineConfig, registry).toUInt(),
        )
    }

    /** T32: render the exact prompt [generateStream] will use and
     *  report which retrieved items survive its char budget, so the
     *  controller can drop the budget-cut tail from sources, anchors,
     *  and citation validation before generation starts. The prompt
     *  builder is pure and deterministic, so the re-render inside
     *  [generateStream] (over the filtered prefix) is identical. */
    override fun renderedSourceIndices(
        question: String,
        captures: List<CaptureFfi>,
        tasks: List<TaskFfi>,
        turns: List<AskTurn>,
        tapeExcerptTexts: Map<String, String>,
    ): AskRenderedSourceIndices {
        val prompt = renderAskPrompt(question, captures, tasks, turns, tapeExcerptTexts)
        return AskRenderedSourceIndices(
            captureIndices = prompt.renderedCaptureIndices.map { it.toInt() },
            taskIndices = prompt.renderedTaskIndices.map { it.toInt() },
        )
    }

    /** The one prompt-rendering path for Ask Vault (shared by
     *  [renderedSourceIndices] and [generateStream] so the budget cut
     *  can never drift between the two). */
    private fun renderAskPrompt(
        question: String,
        captures: List<CaptureFfi>,
        tasks: List<TaskFfi>,
        turns: List<AskTurn>,
        tapeExcerptTexts: Map<String, String>,
    ): AskPromptFfi {
        val registry = ModelRegistry(context)
        val engineConfig = EngineConfigStore.load(context)
        return buildAskPrompt(
            question = question,
            captures = captures.map { capture ->
                AskCaptureContextFfi(
                    title = capture.title,
                    // Created-at stamp, date only — the block's
                    // "(date)" parenthetical (ADR-0109 §5).
                    date = capture.createdAt?.take(10),
                    // Full distinct summary/body/transcript/caption text
                    // (Rust caps each block inside build_ask_prompt) so
                    // dates/times/details aren't dropped behind summary.
                    // ADR-0113: a resolved tape excerpt (relevant turns +
                    // summary) replaces the head-truncated transcript for
                    // tape captures; other captures keep the joined text.
                    text = tapeExcerptTexts[capture.id]
                        ?: askCaptureContextText(capture),
                )
            },
            tasks = tasks.map { task ->
                AskTaskContextFfi(
                    title = task.title,
                    // Invariant: the full due stamp (date + time for
                    // timed dues, date-only for all-day) — the date-only
                    // `dueAt?.take(10)` dropped the time of day.
                    due = askTaskDueText(task).ifEmpty { null },
                )
            },
            turns = turns.map { turn ->
                AskTurnFfi(question = turn.question, answer = turn.answer)
            },
            maxContextChars = askContextBudget(engineConfig, registry).toUInt(),
        )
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
        val prompt = renderAskPrompt(question, captures, tasks, turns, tapeExcerptTexts)
        return streamPrompt(
            systemPrompt = prompt.systemPrompt,
            userPrompt = prompt.userPrompt,
            cancelFlag = cancelFlag,
            onToken = onToken,
            onBusyWait = onBusyWait,
        )
    }

    /** Shared single-prompt streaming seam used by both Ask Vault and
     *  inline Ask This Tape (ADR-0109 §4 / ADR-0113): waits behind any
     *  in-flight capture processing, holds `beginAskTurn()`/`endAskTurn()`,
     *  and dispatches to the active engine. */
    override fun streamPrompt(
        systemPrompt: String,
        userPrompt: String,
        cancelFlag: () -> Boolean,
        onToken: (String) -> Boolean,
        onBusyWait: (Boolean) -> Unit,
    ): String {
        val registry = ModelRegistry(context)
        val engineConfig = EngineConfigStore.load(context)
        // One engine at a time (ADR-0109 §4, review bug 4): a capture
        // process owns the llama.cpp engines while it runs — wait it out
        // honestly (bounded + cancellable; the turn card shows the busy
        // line) instead of stacking a second context on the same
        // RAM/CPU.
        if (!awaitCaptureProcessingIdle(cancelFlag, onBusyWait)) return ""
        // From here the turn holds the generation engine: the
        // auto-process queue waits behind it and the 120 s idle unload
        // never drops a streaming engine.
        processor.beginAskTurn()
        try {
            return when (engineConfig.engine) {
                InferenceEngine.LITERT_EXPERIMENTAL -> {
                    // Experimental engine: the process-scoped LiteRT-LM driver
                    // (self-contained RAM handoff inside the processor).
                    processor.streamAskTurn(
                        systemPrompt = systemPrompt,
                        userText = userPrompt,
                        maxTokens = engineConfig.maxTokens,
                        temperature = engineConfig.temperature,
                        // llama.cpp's default sampling top-k: the driver enables
                        // sampling only when topK > 1 (extraction stays greedy).
                        topK = 40,
                        cancelFlag = cancelFlag,
                        onToken = onToken,
                    )
                }
                InferenceEngine.CUSTOM_ENDPOINT -> {
                    val endpointConfig = CustomEndpointStore.load(context)
                    val validationError = endpointConfig.validate()
                    if (validationError != null) {
                        error(validationError)
                    }
                    val apiKey = CustomEndpointStore.loadApiKey(context)
                    CustomEndpointDriver(endpointConfig, apiKey).generateStream(
                        systemPrompt = systemPrompt,
                        userText = userPrompt,
                        maxTokens = engineConfig.maxTokens,
                        temperature = engineConfig.temperature,
                        cancelFlag = cancelFlag,
                        onToken = onToken,
                    )
                }
                InferenceEngine.LLAMA_STABLE -> {
                    // Instant-Stop gate (2026-12-30 Pass 1.3): a stop
                    // that landed while the busy wait ran must not load
                    // the llama.cpp context for an already-cancelled
                    // answer.
                    if (cancelFlag()) return ""
                    val textModelPath = registry.resolvedModelPath(ModelTask.TEXT)
                        ?: error("text model file is missing")
                    // RAM honesty (ADR-0011/0109 §4): drop the experimental
                    // engine synchronously on this IO worker before the
                    // llama.cpp context loads — guarantees Gemma 4 E2B (~2 GB)
                    // is freed before llama.cpp allocates (idempotent no-op
                    // when nothing is resident).
                    LiteRtDriverHolder.releaseNow()
                    // Re-checked after the release: the RAM handoff can
                    // take long enough for a Stop to land mid-release.
                    if (cancelFlag()) return ""
                    // Renamed local: inside the callback object an unqualified
                    // `onToken(piece)` would resolve to the member itself
                    // (members shadow the enclosing parameter) and recurse.
                    val pushToken: (String) -> Boolean = onToken
                    streamAskLlama(
                        modelPath = textModelPath,
                        systemPrompt = systemPrompt,
                        userPrompt = userPrompt,
                        config = AskRuntimeConfigFfi(
                            // Bench-calibrated thread counts (0 falls back to
                            // the engine defaults inside Rust).
                            threads = registry.benchThreads.toUInt(),
                            threadsBatch = ModelRegistry.effectiveThreadsBatch(
                                registry.benchThreads,
                                registry.benchThreadsBatch,
                            ).toUInt(),
                            nCtx = engineConfig.contextTokens.toUInt(),
                            maxTokens = engineConfig.maxTokens.toUInt(),
                            temperature = engineConfig.temperature,
                        ),
                        callback = object : AskTokenCallback {
                            // Engine thread → the controller's lock-guarded
                            // accumulator; never block inside. A cancelled
                            // turn stops the stream at the next piece
                            // instead of pushing late tokens.
                            override fun onToken(piece: String): Boolean =
                                if (cancelFlag()) false else pushToken(piece)
                        },
                    )
                }
            }
        } finally {
            // Invariant: re-arm the 120 s idle unload after the
            // turn and hand the auto-process queue its drain back.
            processor.endAskTurn()
        }
    }

    /** Bounded honest wait behind in-flight capture processing
      *  (ADR-0109 §4, review bug 4): polls the processor's gate every
      *  [ASK_PROCESSING_WAIT_POLL_MS] up to [ASK_PROCESSING_WAIT_NANOS],
      *  reporting the busy state through [onBusyWait] and honouring
      *  [cancelFlag]; an exhausted wait throws an honest error instead
      *  of stacking a second engine on the same RAM/CPU.
      *  [CaptureProcessor.processingNoteId] is Compose state — read from
      *  this worker exactly like the indexer's busy gates (snapshot
      *  reads are thread-safe). */
    private fun awaitCaptureProcessingIdle(
        cancelFlag: () -> Boolean,
        onBusyWait: (Boolean) -> Unit,
    ): Boolean {
        val deadline = System.nanoTime() + ASK_PROCESSING_WAIT_NANOS
        var waiting = false
        try {
            while (processor.processingNoteId != null) {
                if (cancelFlag()) return false
                if (!waiting) {
                    waiting = true
                    onBusyWait(true)
                }
                if (System.nanoTime() >= deadline) {
                    throw IllegalStateException(
                        "Capture processing is still running. Ask again once it finishes.",
                    )
                }
                Thread.sleep(ASK_PROCESSING_WAIT_POLL_MS)
            }
            // A stop that landed during the wait must not load an engine
            // for an answer that is already cancelled.
            return !cancelFlag()
        } finally {
            if (waiting) onBusyWait(false)
        }
    }

    /** ADR-0109 §5 budget: the Lite pack gets the Lite budget;
     *  Standard and the experimental Gemma bundle get the Standard one.
     *  The Lite gate rides [ModelRegistry.isReasoningAllowed] — the
     *  architecture rule forbids direct Lite-pack checks outside the
     *  registry. */
    private fun askContextBudget(
        engineConfig: EngineConfig,
        registry: ModelRegistry,
    ): Int = when {
        engineConfig.engine == InferenceEngine.LITERT_EXPERIMENTAL ||
            engineConfig.engine == InferenceEngine.CUSTOM_ENDPOINT ->
            ASK_CONTEXT_CHARS_STANDARD
        !registry.isReasoningAllowed() -> ASK_CONTEXT_CHARS_LITE
        else -> ASK_CONTEXT_CHARS_STANDARD
    }
}

/** Tape capture check (ADR-0112/0113): the canonical `tape` tag with
 *  the legacy `meeting` spelling — the same read-compat rule the
 *  Library filter and inspector badges apply. */
private fun isTapeCapture(capture: CaptureFfi): Boolean =
    capture.tags.any {
        it.equals("tape", ignoreCase = true) || it.equals("meeting", ignoreCase = true)
    }
