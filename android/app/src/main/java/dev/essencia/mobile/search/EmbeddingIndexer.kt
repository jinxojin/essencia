package dev.essencia.mobile.search

import dev.essencia.mobile.models.ModelCatalog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.essencia_core.CaptureFfi
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_core.EmbedInputFfi
import uniffi.essencia_mobile.EmbeddingProfileFfi

/**
 * ADR-0109 phase 3: the opt-in embedding index behind hybrid search.
 *
 * RAM rules (ADR-0011/0109 §4): the embedder and the capture text/
 * vision engines never hold model RAM at once — [EmbeddingIndexer.
 * releaseCompetingEngine] drops the resident processing engines before
 * a backfill burst, and the embedder itself is unloaded after
 * [idleUnloadDelayMs] without work. Backfill only runs while the app is
 * foreground and nothing else is busy ([canRunBackgroundIndex]); every
 * blocking FFI call happens on [ioDispatcher], never on the caller's
 * (main) thread.
 *
 * Honesty rules: canonical embedding text and BLAKE3 content hashes
 * come from the core's `listEmbedInputs` (never recomputed here), and a
 * failed embed/search never fabricates vectors or results — it yields
 * the semantic leg and lets plain FTS5 answer (ADR-0109 §3 fallback).
 */

/** Pure background-index gate: indexing may run only while the app is
 *  foreground and no capture processing, recording, or ask session
 *  competes for the engine/RAM. Unit-tested without Android. */
fun canRunBackgroundIndex(
    isForeground: Boolean,
    isProcessing: Boolean,
    isRecording: Boolean,
    isAskBusy: Boolean,
): Boolean = isForeground && !isProcessing && !isRecording && !isAskBusy

/** Pure embedding-vector hygiene gate: a vector is usable only when it
 *  is non-empty, every component is finite, and at least one component
 *  is non-zero (it has a direction). The core rejects anything else on
 *  upsert and ignores it as a query; checking here lets the indexer
 *  skip one bad capture and keep indexing the rest instead of letting
 *  the rejection abort the burst — the staleness queue is oldest
 *  first, so an unskipped bad capture would block every later one on
 *  every retry. Magnitude is not checked: finite extremes normalize
 *  correctly in the core. Unit-tested without Android. */
fun isUsableEmbeddingVector(vector: List<Float>): Boolean =
    vector.isNotEmpty() && vector.all { it.isFinite() } && vector.any { it != 0f }

/**
 * LRU cache of query vectors (ADR-0109 §3): keyed by model id plus the
 * normalized (trimmed, lowercase) query, capped at [maxEntries] —
 * typing the same query twice embeds it once. Pure JVM state; blank
 * queries are rejected (never cached, never looked up).
 */
class QueryVectorCache(val maxEntries: Int = 8) {
    private val entries = object : LinkedHashMap<String, List<Float>>(16, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, List<Float>>,
        ): Boolean = size > maxEntries
    }

    private fun cacheKey(modelId: String, query: String): String? {
        val normalized = query.trim().lowercase()
        if (normalized.isEmpty()) return null
        return "$modelId\u0001$normalized"
    }

    fun get(modelId: String, query: String): List<Float>? =
        cacheKey(modelId, query)?.let { entries[it] }

    /** Stores [vector]; returns false (stores nothing) for a blank
     *  query. */
    fun put(modelId: String, query: String, vector: List<Float>): Boolean {
        val key = cacheKey(modelId, query) ?: return false
        entries[key] = vector
        return true
    }

    val size: Int get() = entries.size

    fun clear() {
        entries.clear()
    }
}

/**
 * The narrow core + embedder surface [EmbeddingIndexer] drives. All
 * methods are blocking and run on the indexer's IO dispatcher; the
 * seam keeps the orchestration unit-testable on the JVM (no Android,
 * no native libs) — [CoreEmbeddingBackend] is the production adapter.
 */
interface EmbeddingIndexBackend {
    /** Ready-to-embed payloads for [modelId] (canonical text + BLAKE3
     *  content hashes, oldest first, at most [limit]). */
    fun listEmbedInputs(modelId: String, limit: UInt): List<EmbedInputFfi>

    fun upsertCaptureEmbedding(
        captureId: String,
        modelId: String,
        contentHash: String,
        vector: List<Float>,
    )

    /** FTS5 + semantic RRF fusion over [modelId] embeddings. */
    fun hybridSearch(
        query: String,
        queryVector: List<Float>,
        modelId: String,
        limit: UInt,
    ): List<CaptureFfi>

    /** Plain expanded FTS5 — the honest fallback leg. */
    fun ftsSearch(query: String, limit: UInt): List<CaptureFfi>

    /** Ask Vault hybrid search (T28): strict hybrid first, then the
     *  stopword-stripped relaxed fill. Ask-only — the Search tab keeps
     *  [hybridSearch]'s strict AND. Default delegates to the strict
     *  leg (test fakes); production overrides with the core Ask entry. */
    fun hybridSearchForAsk(
        query: String,
        queryVector: List<Float>,
        modelId: String,
        limit: UInt,
    ): List<CaptureFfi> = hybridSearch(query, queryVector, modelId, limit)

    /** Ask Vault FTS5 fallback (T28): strict AND first, then the
     *  relaxed fill. Default delegates to [ftsSearch]. */
    fun ftsSearchForAsk(query: String, limit: UInt): List<CaptureFfi> =
        ftsSearch(query, limit)

    /** One embedding via the resident GGUF embedder ([isQuery] selects
     *  the profile's query vs passage prefix). */
    fun embedText(isQuery: Boolean, text: String): List<Float>
}

/** Production [EmbeddingIndexBackend] over the open workspace handle and
 *  the active semantic GGUF (ADR-0109 §2, extended 2026-12-23 for
 *  custom embedding imports). Every provider is read per call (the
 *  scaffold wires the live handle and the active embedding selection);
 *  a missing handle or model file throws so the indexer falls back /
 *  yields instead of inventing results. */
class CoreEmbeddingBackend(
    private val handleProvider: () -> CoreHandle?,
    private val modelPathProvider: () -> String?,
    /** Prefix family of the active model (E5 vs EmbeddingGemma). */
    private val profileProvider: () -> EmbeddingProfileFfi = { EmbeddingProfileFfi.E5 },
    /** Native vector width of the active model (the built-in pins
     *  [ModelCatalog.EMBEDDING_DIMS]; customs pass a safe cap so
     *  `finalize_embedding` keeps their exact width). */
    private val targetDimsProvider: () -> UInt = { ModelCatalog.EMBEDDING_DIMS.toUInt() },
    private val threadsProvider: () -> Int = { Runtime.getRuntime().availableProcessors() },
) : EmbeddingIndexBackend {

    private fun requireHandle(): CoreHandle =
        handleProvider() ?: error("workspace is not open")

    override fun listEmbedInputs(modelId: String, limit: UInt): List<EmbedInputFfi> =
        requireHandle().listEmbedInputs(modelId, limit)

    override fun upsertCaptureEmbedding(
        captureId: String,
        modelId: String,
        contentHash: String,
        vector: List<Float>,
    ) {
        requireHandle().upsertCaptureEmbedding(captureId, modelId, contentHash, vector)
    }

    override fun hybridSearch(
        query: String,
        queryVector: List<Float>,
        modelId: String,
        limit: UInt,
    ): List<CaptureFfi> =
        requireHandle().searchCapturesHybrid(query, queryVector, modelId, limit)

    override fun ftsSearch(query: String, limit: UInt): List<CaptureFfi> =
        requireHandle().searchCaptures(query, limit)

    override fun hybridSearchForAsk(
        query: String,
        queryVector: List<Float>,
        modelId: String,
        limit: UInt,
    ): List<CaptureFfi> =
        requireHandle().searchCapturesHybridForAsk(query, queryVector, modelId, limit)

    override fun ftsSearchForAsk(query: String, limit: UInt): List<CaptureFfi> =
        requireHandle().searchCapturesForAsk(query, limit)

    override fun embedText(isQuery: Boolean, text: String): List<Float> {
        val modelPath = modelPathProvider() ?: error("embedding model file is missing")
        return uniffi.essencia_mobile.embedText(
            modelPath = modelPath,
            profile = profileProvider(),
            isQuery = isQuery,
            text = text,
            targetDims = targetDimsProvider(),
            threads = threadsProvider().coerceIn(1, 16).toUInt(),
        )
    }
}

/**
 * Scaffold-owned indexer (ADR-0109 phase 3): background backfill of the
 * embedding index and hybrid search with a clean FTS5 fallback. Holds
 * no Compose state — every state read arrives through the injected
 * lambdas (snapshot reads are thread-safe; the indexer itself only
 * touches them from coroutines), and every blocking call runs on
 * [ioDispatcher].
 */
class EmbeddingIndexer(
    private val scope: CoroutineScope,
    private val backend: EmbeddingIndexBackend,
    private val isModelInstalled: () -> Boolean,
    private val isForeground: () -> Boolean,
    private val isProcessing: () -> Boolean,
    private val isRecording: () -> Boolean,
    private val isAskBusy: () -> Boolean,
    /** RAM handoff (ADR-0011/0109 §4): drops the resident capture
     *  engines before a backfill burst loads the embedder. */
    private val releaseCompetingEngine: () -> Unit,
    /** Drops the resident embedder (never fails; no-op in pure
     *  builds). */
    private val unloadEmbeddingEngine: () -> Unit,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val idleUnloadDelayMs: Long = 45_000L,
    private val batchSize: UInt = 8u,
    /** Invoked after a backfill writes at least one embedding so the
     *  Settings > Local Models index counter refreshes immediately. */
    private val onIndexUpdated: () -> Unit = {},
    /** Active semantic model id (2026-12-23): catalog id or
      *  `custom:<fileName>` — every backfill row, stats probe, query
      *  cache key, and hybrid search resolves through this. */
    private val activeModelId: () -> String = { ModelCatalog.EMBEDDING_MODEL.id },
) {
    /** The active semantic model this indexer serves (ADR-0109,
     *  extended 2026-12-23 for custom GGUF imports). */
    val modelId: String get() = activeModelId()

    /** Query-vector LRU (model id + normalized query keyed). */
    val queryCache = QueryVectorCache(maxEntries = 8)

    @Volatile
    private var engineResident = false
    private var backfillJob: Job? = null
    private var idleJob: Job? = null

    private fun gateOpen(): Boolean =
        canRunBackgroundIndex(isForeground(), isProcessing(), isRecording(), isAskBusy())

    /** Schedules a backfill when the model is installed and the gate is
     *  open; a no-op otherwise (competing work, background, or already
     *  running). Called on foreground resume, capture saves, enrichment
     *  completion, and sync-driven refreshes by the scaffold. */
    fun maybeBackfill() {
        if (!isModelInstalled()) return
        if (backfillJob?.isActive == true) return
        if (!gateOpen()) return
        backfillJob = scope.launch { runBackfill() }
    }

    /** Stops an in-flight backfill burst (2026-12-24 audit): a semantic
     *  model switch or delete must not keep landing the old model's
     *  vectors. The next trigger (resume, save, refresh) re-arms the
     *  burst against the active model. */
    fun cancelBackfill() {
        backfillJob?.cancel()
    }

    /**
     * One backfill pass: release the competing engines, then embed in
     * batches of [batchSize] via the core's `listEmbedInputs` payloads,
     * yielding the moment competing work arrives (background, capture
     * processing, recording). Always ends by arming the idle unload.
     */
    suspend fun runBackfill() {
        var didWork = false
        // Captures skipped this burst (unusable vector, or an embed /
        // upsert failure): they stay in the staleness queue for the
        // next burst, but must not be re-listed inside this one — the
        // queue is oldest first, so without this set a single bad
        // capture at the head would loop the burst forever and no
        // later capture would ever index.
        val skippedThisRun = mutableSetOf<String>()
        // Consecutive unexpected embed/upsert failures. One bad
        // capture is skipped (above); a full batch of failures in a
        // row is systemic (engine or store down), so the burst stops
        // instead of embedding the whole vault into a dead store.
        // Unusable vectors do not count: they are per-capture and
        // already known-bad.
        var consecutiveFailures = 0
        try {
            while (gateOpen()) {
                // Pin the model id for this batch (2026-12-23 audit):
                // a mid-burst semantic switch must never mix two
                // models' vectors under one id.
                val batchModelId = modelId
                // Check SQLite staleness BEFORE releasing the resident
                // LLM (ADR-0011): an already-fresh index must never evict
                // a warm capture engine on resume or note refresh. The
                // staleness query pins [batchModelId] (2026-12-24 audit):
                // the batch rows and their upserts must all carry the one
                // id pinned above.
                val inputs = withContext(ioDispatcher) {
                    backend.listEmbedInputs(batchModelId, batchSize)
                }.filter { it.captureId !in skippedThisRun }
                if (inputs.isEmpty()) break
                if (!didWork) {
                    idleJob?.cancel()
                    withContext(ioDispatcher) { releaseCompetingEngine() }
                    engineResident = true
                    didWork = true
                }
                for (input in inputs) {
                    // Competing work arrived mid-batch: stop now, the
                    // next trigger resumes from the staleness queue.
                    if (!gateOpen()) return
                    if (modelId != batchModelId) return
                    try {
                        val vector = withContext(ioDispatcher) {
                            backend.embedText(isQuery = false, text = input.text)
                        }
                        // Re-check after the engine call (2026-12-24 audit):
                        // a semantic switch landing mid-embed must never
                        // upsert this batch's vectors under the new model's
                        // id.
                        if (modelId != batchModelId) return
                        if (!isUsableEmbeddingVector(vector)) {
                            // The core would reject this vector; skip
                            // the capture for this burst and index the
                            // rest of the batch.
                            skippedThisRun += input.captureId
                            consecutiveFailures = 0
                            continue
                        }
                        withContext(ioDispatcher) {
                            backend.upsertCaptureEmbedding(
                                captureId = input.captureId,
                                modelId = batchModelId,
                                contentHash = input.contentHash,
                                vector = vector,
                            )
                        }
                        consecutiveFailures = 0
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // One capture's embed/upsert failure (including
                        // a core rejection) never wedges the burst:
                        // skip it this run and continue with the rest.
                        skippedThisRun += input.captureId
                        consecutiveFailures++
                        if (consecutiveFailures >= batchSize.toInt()) return
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Honest stop: engine or store failure leaves the index as
            // it is — never a fabricated vector or progress.
        } finally {
            if (didWork) {
                onIndexUpdated()
                scheduleIdleUnload()
            }
        }
    }

    /**
     * Hybrid search with the ADR-0109 §3 fallback: uses the cached or
     * freshly computed query embedding when the model is installed and
     * no capture work is busy; any gap (not installed, busy, embed
     * failure, hybrid query failure) falls back cleanly to plain FTS5.
     * Pass [allowDuringAsk] = true ONLY from Ask Vault's own retrieval
     * step (which runs before `unloadEmbeddingEngine()` and generation).
     * Pass [forAsk] = true from that same step to route both legs
     * through the Ask entries (T28 strict-first + relaxed fill); the
     * Search tab leaves it false and keeps strict AND on both legs,
     * including every fallback below.
     */
    suspend fun searchHybridOrFts(
        query: String,
        limit: UInt,
        allowDuringAsk: Boolean = false,
        forAsk: Boolean = false,
    ): List<CaptureFfi> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        val ftsSearch: (String, UInt) -> List<CaptureFfi> =
            if (forAsk) backend::ftsSearchForAsk else backend::ftsSearch
        val hybridSearch: (String, List<Float>, String, UInt) -> List<CaptureFfi> =
            if (forAsk) backend::hybridSearchForAsk else backend::hybridSearch
        val searchIdle = !isProcessing() && !isRecording() && (allowDuringAsk || !isAskBusy())
        if (!isModelInstalled() || !searchIdle) {
            return withContext(ioDispatcher) { ftsSearch(trimmed, limit) }
        }
        val queryModelId = modelId
        val cached = queryCache.get(queryModelId, trimmed)
        val vector = if (cached != null) {
            cached
        } else {
            val computed = runCatching {
                idleJob?.cancel()
                withContext(ioDispatcher) {
                    releaseCompetingEngine()
                    backend.embedText(isQuery = true, text = trimmed)
                }
            }.getOrNull() ?: return withContext(ioDispatcher) {
                ftsSearch(trimmed, limit)
            }
            engineResident = true
            scheduleIdleUnload()
            if (modelId != queryModelId || !isUsableEmbeddingVector(computed)) {
                // A directionless query vector (failed embed) is
                // never cached and never fused: plain FTS5 answers.
                return withContext(ioDispatcher) {
                    ftsSearch(trimmed, limit)
                }
            }
            queryCache.put(queryModelId, trimmed, computed)
            computed
        }
        val hybrid = runCatching {
            withContext(ioDispatcher) {
                hybridSearch(trimmed, vector, queryModelId, limit)
            }
        }.getOrNull() ?: return withContext(ioDispatcher) {
            ftsSearch(trimmed, limit)
        }
        return hybrid
    }

    /** Arms (or re-arms) the 45 s idle unload of the resident embedder. */
    private fun scheduleIdleUnload() {
        idleJob?.cancel()
        idleJob = scope.launch {
            delay(idleUnloadDelayMs)
            // A backfill that started in the window keeps the engine
            // loaded; its own finally re-arms this timer.
            if (backfillJob?.isActive != true) {
                unloadEmbeddingEngine()
                engineResident = false
            }
        }
    }

    /** Scaffold disposal: stop both jobs and release the embedder so no
     *  engine outlives the screen that owns it. */
    fun dispose() {
        backfillJob?.cancel()
        idleJob?.cancel()
        if (engineResident) {
            unloadEmbeddingEngine()
            engineResident = false
        }
    }
}