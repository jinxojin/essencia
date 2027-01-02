package dev.essencia.mobile.search

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.essencia_core.CaptureFfi
import uniffi.essencia_core.EmbedInputFfi
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * JVM coverage for the ADR-0109 phase 3 indexer seams: the background
 * gate ([canRunBackgroundIndex]), the query-vector LRU
 * ([QueryVectorCache]), and the hybrid/FTS fallback plus batch loop of
 * [EmbeddingIndexer] driven through [FakeBackend] — no Android or
 * native libs required.
 */
class EmbeddingIndexerTest {

    private fun capture(id: String) = CaptureFfi(
        id = id,
        sourceId = "mobile",
        kind = "note",
        title = id,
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

    /** In-memory [EmbeddingIndexBackend]: serves scripted staleness
     *  batches and records every call for assertions. [onEmbed] runs
     *  inside every [embedText] call so a test can flip the active
     *  semantic model mid-embed (the 2026-12-24 race). */
    private inner class FakeBackend(
        inputsRemaining: Int = 0,
        private val embedFails: Boolean = false,
        /** Scripted embed result per input text (default: a usable
         *  vector). Lets a test hand one capture a bad vector. */
        private val vectorForText: ((String) -> List<Float>)? = null,
        /** Capture ids whose upsert throws, as a core rejection or a
         *  store failure would. */
        private val failUpsertFor: Set<String> = emptySet(),
        private val onEmbed: (() -> Unit)? = null,
    ) : EmbeddingIndexBackend {
        /** Captures still in the staleness queue, oldest first: an
         *  input leaves only when its upsert succeeds, exactly like
         *  the core queue — a skipped capture is re-listed. */
        private val pending =
            (1..inputsRemaining).map { "cap-$it" }.toMutableList()
        val upserts = mutableListOf<Triple<String, String, String>>()
        val listModelIds = mutableListOf<String>()
        var listCalls = 0
        var ftsCalls = 0
        var hybridCalls = 0
        var askFtsCalls = 0
        var askHybridCalls = 0
        var embedCalls = 0
        var releaseCalls = 0
        var unloadCalls = 0
        var lastHybridVector: List<Float>? = null

        override fun listEmbedInputs(modelId: String, limit: UInt): List<EmbedInputFfi> {
            listCalls++
            listModelIds += modelId
            return pending.take(limit.toInt()).map { captureId ->
                val index = captureId.removePrefix("cap-")
                EmbedInputFfi(
                    captureId = captureId,
                    contentHash = "hash-$index",
                    text = "text-$index",
                )
            }
        }

        override fun upsertCaptureEmbedding(
            captureId: String,
            modelId: String,
            contentHash: String,
            vector: List<Float>,
        ) {
            if (captureId in failUpsertFor) {
                throw IllegalStateException("embedding vector rejected")
            }
            upserts += Triple(captureId, modelId, contentHash)
            pending.remove(captureId)
        }

        override fun hybridSearch(
            query: String,
            queryVector: List<Float>,
            modelId: String,
            limit: UInt,
        ): List<CaptureFfi> {
            hybridCalls++
            lastHybridVector = queryVector
            return listOf(capture("cap-hybrid"))
        }

        override fun ftsSearch(query: String, limit: UInt): List<CaptureFfi> {
            ftsCalls++
            return listOf(capture("cap-fts"))
        }

        override fun hybridSearchForAsk(
            query: String,
            queryVector: List<Float>,
            modelId: String,
            limit: UInt,
        ): List<CaptureFfi> {
            askHybridCalls++
            lastHybridVector = queryVector
            return listOf(capture("cap-ask-hybrid"))
        }

        override fun ftsSearchForAsk(query: String, limit: UInt): List<CaptureFfi> {
            askFtsCalls++
            return listOf(capture("cap-ask-fts"))
        }

        override fun embedText(isQuery: Boolean, text: String): List<Float> {
            embedCalls++
            if (embedFails) throw IllegalStateException("embedding engine unavailable")
            onEmbed?.invoke()
            return vectorForText?.invoke(text) ?: listOf(0.25f, 0.75f)
        }
    }

    private fun testIndexer(
        scope: CoroutineScope,
        backend: FakeBackend,
        installed: Boolean = true,
        processing: Boolean = false,
        recording: Boolean = false,
        activeModel: () -> String = { "builtin-e5" },
    ) = EmbeddingIndexer(
        scope = scope,
        backend = backend,
        isModelInstalled = { installed },
        isForeground = { true },
        isProcessing = { processing },
        isRecording = { recording },
        isAskBusy = { false },
        releaseCompetingEngine = { backend.releaseCalls++ },
        unloadEmbeddingEngine = { backend.unloadCalls++ },
        ioDispatcher = Dispatchers.Default,
        // Long idle window: these tests never wait for the 45 s timer.
        idleUnloadDelayMs = 60_000L,
        activeModelId = activeModel,
    )

    // -- canRunBackgroundIndex gating ------------------------------------

    @Test
    fun backgroundIndexRunsOnlyWhenForegroundAndIdle() {
        assertTrue(canRunBackgroundIndex(true, false, false, false))
        assertFalse("background blocks indexing", canRunBackgroundIndex(false, false, false, false))
        assertFalse("capture processing blocks indexing", canRunBackgroundIndex(true, true, false, false))
        assertFalse("recording blocks indexing", canRunBackgroundIndex(true, false, true, false))
        assertFalse("an ask session blocks indexing", canRunBackgroundIndex(true, false, false, true))
        assertFalse("every competitor still blocks", canRunBackgroundIndex(false, true, true, true))
    }

    // -- QueryVectorCache --------------------------------------------------

    @Test
    fun queryCacheEvictsLeastRecentlyUsedEntry() {
        val cache = QueryVectorCache(maxEntries = 2)
        assertTrue(cache.put("e5", "first", listOf(1f)))
        assertTrue(cache.put("e5", "second", listOf(2f)))
        assertTrue(cache.put("e5", "third", listOf(3f)))
        assertNull("the eldest entry is evicted", cache.get("e5", "first"))
        assertEquals(listOf(2f), cache.get("e5", "second"))
        assertEquals(listOf(3f), cache.get("e5", "third"))
        assertEquals(2, cache.size)
    }

    @Test
    fun queryCacheReadRefreshesRecency() {
        val cache = QueryVectorCache(maxEntries = 2)
        cache.put("e5", "older", listOf(1f))
        cache.put("e5", "newer", listOf(2f))
        assertNotNull("hit refreshes recency", cache.get("e5", "older"))
        cache.put("e5", "newest", listOf(3f))
        assertEquals(listOf(1f), cache.get("e5", "older"))
        assertNull("the truly least-recent entry goes", cache.get("e5", "newer"))
        assertEquals(2, cache.size)
    }

    @Test
    fun queryCacheKeysAreIsolatedPerModel() {
        val cache = QueryVectorCache()
        cache.put("e5", "same query", listOf(1f))
        cache.put("gemma", "same query", listOf(2f))
        assertEquals(listOf(1f), cache.get("e5", "same query"))
        assertEquals(listOf(2f), cache.get("gemma", "same query"))
        assertEquals(2, cache.size)
    }

    @Test
    fun queryCacheRejectsBlankQueriesAndNormalizesKey() {
        val cache = QueryVectorCache()
        assertFalse(cache.put("e5", "   ", listOf(1f)))
        assertFalse(cache.put("e5", "", listOf(1f)))
        assertNull(cache.get("e5", "  "))
        assertEquals(0, cache.size)
        // Trimmed + lowercase keys match regardless of typing case.
        assertTrue(cache.put("e5", "  Hello World  ", listOf(1f)))
        assertEquals(listOf(1f), cache.get("e5", "hello world"))
        assertEquals(1, cache.size)
    }

    // -- EmbeddingIndexer: hybrid search + fallbacks -----------------------

    @Test
    fun askSearchRoutesBothLegsThroughAskEntriesAndSearchTabStaysStrict() {
        runBlocking {
            val job = Job()
            val scope = CoroutineScope(Dispatchers.Default + job)
            val backend = FakeBackend()
            val indexer = testIndexer(scope, backend)
            // Ask retrieval (T28): hybrid leg is the Ask entry...
            val askResults = indexer.searchHybridOrFts(
                "what did I decide about the dentist?",
                5u,
                allowDuringAsk = true,
                forAsk = true,
            )
            assertEquals(listOf("cap-ask-hybrid"), askResults.map { it.id })
            assertEquals(1, backend.askHybridCalls)
            assertEquals(0, backend.hybridCalls)
            // ...and the Search tab keeps the strict entry.
            val strictResults = indexer.searchHybridOrFts("dentist", 5u)
            assertEquals(listOf("cap-hybrid"), strictResults.map { it.id })
            assertEquals(1, backend.hybridCalls)
            job.cancel()
        }
        runBlocking {
            val job = Job()
            val scope = CoroutineScope(Dispatchers.Default + job)
            val backend = FakeBackend()
            // No embedding model: the Ask FTS fallback is still the
            // Ask entry (relaxed fill), never the strict Search leg.
            val indexer = testIndexer(scope, backend, installed = false)
            val askResults = indexer.searchHybridOrFts(
                "what did I decide about the dentist?",
                5u,
                allowDuringAsk = true,
                forAsk = true,
            )
            assertEquals(listOf("cap-ask-fts"), askResults.map { it.id })
            assertEquals(1, backend.askFtsCalls)
            assertEquals(0, backend.ftsCalls)
            job.cancel()
        }
    }

    @Test
    fun searchFallsBackToFTSWhenModelNotInstalled() {
        runBlocking {
            val job = Job()
            val scope = CoroutineScope(Dispatchers.Default + job)
            val backend = FakeBackend()
            val indexer = testIndexer(scope, backend, installed = false)
            val results = indexer.searchHybridOrFts("hello", 100u)
            assertEquals(listOf("cap-fts"), results.map { it.id })
            assertEquals(1, backend.ftsCalls)
            assertEquals(0, backend.hybridCalls)
            assertEquals(0, backend.embedCalls)
            job.cancel()
        }
    }

    @Test
    fun searchFallsBackToFTSWhileCaptureWorkIsBusy() {
        runBlocking {
            val job = Job()
            val scope = CoroutineScope(Dispatchers.Default + job)
            val backend = FakeBackend()
            val indexer = testIndexer(scope, backend, installed = true, processing = true)
            val results = indexer.searchHybridOrFts("hello", 100u)
            assertEquals(listOf("cap-fts"), results.map { it.id })
            assertEquals(1, backend.ftsCalls)
            assertEquals(0, backend.hybridCalls)
            assertEquals(0, backend.embedCalls)
            job.cancel()
        }
    }

    @Test
    fun searchEmbedsOnceThenReusesTheCachedQueryVector() {
        runBlocking {
            val job = Job()
            val scope = CoroutineScope(Dispatchers.Default + job)
            val backend = FakeBackend()
            val indexer = testIndexer(scope, backend)
            val first = indexer.searchHybridOrFts("Hello", 100u)
            assertEquals(listOf("cap-hybrid"), first.map { it.id })
            assertEquals(1, backend.releaseCalls)
            assertEquals(1, backend.embedCalls)
            assertEquals(1, backend.hybridCalls)
            assertEquals(listOf(0.25f, 0.75f), backend.lastHybridVector)
            // Same query (any case/whitespace): cache hit, no re-embed or re-release.
            val second = indexer.searchHybridOrFts("  hello ", 100u)
            assertEquals(listOf("cap-hybrid"), second.map { it.id })
            assertEquals(1, backend.releaseCalls)
            assertEquals(1, backend.embedCalls)
            assertEquals(2, backend.hybridCalls)
            assertEquals(1, indexer.queryCache.size)
            job.cancel()
        }
    }

    @Test
    fun searchFallsBackToFTSWhenEmbeddingFails() {
        runBlocking {
            val job = Job()
            val scope = CoroutineScope(Dispatchers.Default + job)
            val backend = FakeBackend(embedFails = true)
            val indexer = testIndexer(scope, backend)
            val results = indexer.searchHybridOrFts("hello", 100u)
            assertEquals(listOf("cap-fts"), results.map { it.id })
            assertEquals(1, backend.ftsCalls)
            assertEquals(0, backend.hybridCalls)
            assertEquals(0, indexer.queryCache.size)
            job.cancel()
        }
    }

    @Test
    fun searchFallsBackToFTSAcrossAMidEmbedModelSwitch() {
        runBlocking {
            val job = Job()
            val scope = CoroutineScope(Dispatchers.Default + job)
            var activeRef = "model-a"
            val backend = FakeBackend { activeRef = "model-b" }
            val indexer = testIndexer(scope, backend, activeModel = { activeRef })
            val results = indexer.searchHybridOrFts("hello", 100u)
            assertEquals(listOf("cap-fts"), results.map { it.id })
            assertEquals(1, backend.embedCalls)
            assertEquals(1, backend.ftsCalls)
            assertEquals(0, backend.hybridCalls)
            assertEquals(0, indexer.queryCache.size)
            assertNull(indexer.queryCache.get("model-a", "hello"))
            assertNull(indexer.queryCache.get("model-b", "hello"))
            indexer.dispose()
            job.cancel()
        }
    }

    // -- EmbeddingIndexer: backfill loop -----------------------------------

    @Test
    fun backfillReleasesCompetingEngineAndUpsertsEveryInput() {
        runBlocking {
            val job = Job()
            val scope = CoroutineScope(Dispatchers.Default + job)
            val backend = FakeBackend(inputsRemaining = 2)
            val indexer = testIndexer(scope, backend)
            indexer.runBackfill()
            assertEquals(1, backend.releaseCalls)
            assertEquals(2, backend.listCalls)
            assertEquals(2, backend.embedCalls)
            assertEquals(
                listOf(
                    Triple("cap-1", indexer.modelId, "hash-1"),
                    Triple("cap-2", indexer.modelId, "hash-2"),
                ),
                backend.upserts,
            )
            assertEquals(0, backend.unloadCalls)
            // Disposal releases the resident embedder once.
            indexer.dispose()
            assertEquals(1, backend.unloadCalls)
            job.cancel()
        }
    }

    @Test
    fun backfillDoesNotReleaseCompetingEngineWhenIndexIsFresh() {
        runBlocking {
            val job = Job()
            val scope = CoroutineScope(Dispatchers.Default + job)
            val backend = FakeBackend(inputsRemaining = 0)
            val indexer = testIndexer(scope, backend)
            indexer.runBackfill()
            assertEquals(1, backend.listCalls)
            assertEquals(0, backend.releaseCalls)
            assertEquals(0, backend.embedCalls)
            job.cancel()
        }
    }

    // -- EmbeddingIndexer: model-switch race + cancellation (2026-12-24) --

    @Test
    fun backfillNeverUpsertsAcrossAMidBurstModelSwitch() {
        runBlocking {
            val job = Job()
            val scope = CoroutineScope(Dispatchers.Default + job)
            var activeRef = "model-a"
            // The switch lands inside the first embedText call.
            val backend = FakeBackend(inputsRemaining = 4) { activeRef = "model-b" }
            val indexer = testIndexer(scope, backend, activeModel = { activeRef })
            indexer.runBackfill()
            // The staleness query and every upsert carry the pinned
            // batch id: the burst stops at the post-embed re-check, so
            // not one model-b row exists and no second batch is read.
            assertEquals(listOf("model-a"), backend.listModelIds)
            assertEquals(1, backend.listCalls)
            assertEquals(1, backend.embedCalls)
            assertTrue(
                "no upsert may carry the new model's id: ${backend.upserts}",
                backend.upserts.all { it.second == "model-a" },
            )
            assertTrue(
                "the post-embed re-check must stop the burst: ${backend.upserts}",
                backend.upserts.isEmpty(),
            )
            indexer.dispose()
            job.cancel()
        }
    }

    @Test
    fun cancelBackfillStopsAnInFlightBurst() {
        val job = Job()
        val scope = CoroutineScope(Dispatchers.Default + job)
        val reachedEmbed = CountDownLatch(1)
        val releaseEmbed = CountDownLatch(1)
        val backend = FakeBackend(inputsRemaining = 50) {
            reachedEmbed.countDown()
            releaseEmbed.await()
        }
        val indexer = testIndexer(scope, backend)
        indexer.maybeBackfill()
        assertTrue("the burst reached its first embed", reachedEmbed.await(5, TimeUnit.SECONDS))
        indexer.cancelBackfill()
        // The cancelled burst stops at its next suspension point: the
        // 50-row queue never drains. An uncancelled burst would run all
        // 50 fast embeds well under 2 s, so the window also catches a
        // broken cancelBackfill instead of passing on an early read.
        releaseEmbed.countDown()
        val deadline = System.currentTimeMillis() + 2_000
        while (backend.upserts.size < 10 && System.currentTimeMillis() < deadline) {
            Thread.sleep(50)
        }
        assertTrue("cancelBackfill must stop the in-flight burst", backend.upserts.size < 10)
        indexer.dispose()
        job.cancel()
    }

    @Test
    fun searchAllowsHybridRetrievalDuringAskOnlyWhenOptedIn() {
        runBlocking {
            val job = Job()
            val scope = CoroutineScope(Dispatchers.Default + job)
            val backend = FakeBackend()
            val indexer = EmbeddingIndexer(
                scope = scope,
                backend = backend,
                isModelInstalled = { true },
                isForeground = { true },
                isProcessing = { false },
                isRecording = { false },
                isAskBusy = { true },
                releaseCompetingEngine = {},
                unloadEmbeddingEngine = {},
                ioDispatcher = Dispatchers.Default,
                idleUnloadDelayMs = 60_000L,
            )
            val duringFind = indexer.searchHybridOrFts("dentist", 10u)
            assertEquals(listOf("cap-fts"), duringFind.map { it.id })
            assertEquals(1, backend.ftsCalls)
            assertEquals(0, backend.hybridCalls)
            val duringAsk = indexer.searchHybridOrFts("dentist", 10u, allowDuringAsk = true)
            assertEquals(listOf("cap-hybrid"), duringAsk.map { it.id })
            assertEquals(1, backend.hybridCalls)
            assertEquals(1, backend.embedCalls)
            job.cancel()
        }
    }

    // -- Embedding vector hygiene ------------------------------------------

    @Test
    fun usableEmbeddingVectorRequiresFiniteNonZeroDirection() {
        assertFalse(isUsableEmbeddingVector(emptyList()))
        assertFalse(isUsableEmbeddingVector(listOf(0f, 0f)))
        assertFalse(isUsableEmbeddingVector(listOf(Float.NaN, 1f)))
        assertFalse(isUsableEmbeddingVector(listOf(1f, Float.POSITIVE_INFINITY)))
        assertFalse(isUsableEmbeddingVector(listOf(Float.NEGATIVE_INFINITY, 0f)))
        // Magnitude alone never disqualifies: the core normalizes.
        assertTrue(isUsableEmbeddingVector(listOf(3e20f, 4e20f)))
        assertTrue(isUsableEmbeddingVector(listOf(3e-30f, 4e-30f)))
        assertTrue(isUsableEmbeddingVector(listOf(0.25f, 0.75f)))
    }

    @Test
    fun backfillSkipsOneBadVectorAndIndexesTheRest() {
        runBlocking {
            val job = Job()
            val scope = CoroutineScope(Dispatchers.Default + job)
            // 10 queued captures (more than one batch of 8); the
            // oldest embeds to a NaN vector. It must be skipped for
            // this burst — not abort it, and not loop it forever via
            // re-listing — while every later capture still indexes.
            val backend = FakeBackend(
                inputsRemaining = 10,
                vectorForText = { text ->
                    if (text == "text-1") listOf(Float.NaN, 0f) else listOf(0.25f, 0.75f)
                },
            )
            val indexer = testIndexer(scope, backend)
            indexer.runBackfill()
            assertEquals(
                (2..10).map { "cap-$it" },
                backend.upserts.map { it.first },
            )
            indexer.dispose()
            job.cancel()
        }
    }

    @Test
    fun backfillSkipsOneRejectedUpsertAndIndexesTheRest() {
        runBlocking {
            val job = Job()
            val scope = CoroutineScope(Dispatchers.Default + job)
            // The core rejecting the oldest capture's vector (or any
            // per-capture store failure) must not wedge the queue.
            val backend = FakeBackend(
                inputsRemaining = 10,
                failUpsertFor = setOf("cap-1"),
            )
            val indexer = testIndexer(scope, backend)
            indexer.runBackfill()
            assertEquals(
                (2..10).map { "cap-$it" },
                backend.upserts.map { it.first },
            )
            indexer.dispose()
            job.cancel()
        }
    }

    @Test
    fun backfillStopsAfterABatchOfConsecutiveFailures() {
        runBlocking {
            val job = Job()
            val scope = CoroutineScope(Dispatchers.Default + job)
            // Every embed throws (engine down): the burst stops after
            // one batch of consecutive failures instead of trying to
            // embed the whole vault.
            val backend = FakeBackend(inputsRemaining = 20, embedFails = true)
            val indexer = testIndexer(scope, backend)
            indexer.runBackfill()
            assertEquals(8, backend.embedCalls)
            assertTrue(backend.upserts.isEmpty())
            indexer.dispose()
            job.cancel()
        }
    }

    @Test
    fun searchNeverCachesOrFusesAnUnusableQueryVector() {
        runBlocking {
            val job = Job()
            val scope = CoroutineScope(Dispatchers.Default + job)
            val backend = FakeBackend(
                vectorForText = { listOf(0f, 0f) },
            )
            val indexer = testIndexer(scope, backend)
            val results = indexer.searchHybridOrFts("hello", 100u)
            assertEquals(listOf("cap-fts"), results.map { it.id })
            assertEquals(0, backend.hybridCalls)
            assertEquals(0, indexer.queryCache.size)
            indexer.dispose()
            job.cancel()
        }
    }

    @Test
    fun maybeBackfillNoopsWithoutModelOrWhileBusy() {
        val job = Job()
        val scope = CoroutineScope(Dispatchers.Default + job)
        val noModel = FakeBackend(inputsRemaining = 3)
        testIndexer(scope, noModel, installed = false).maybeBackfill()
        assertEquals(0, noModel.listCalls)
        val busy = FakeBackend(inputsRemaining = 3)
        testIndexer(scope, busy, installed = true, recording = true).maybeBackfill()
        assertEquals(0, busy.listCalls)
        job.cancel()
    }
}