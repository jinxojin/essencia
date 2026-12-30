package dev.essencia.mobile.models

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import uniffi.essencia_mobile.BenchOutcomeFfi
import uniffi.essencia_mobile.NoHandle
import uniffi.essencia_mobile.TransportHandle

/**
 * Pure helpers backing ModelsController: the IO disk probes and the
 * deduplicated preset slot-row/candidate builders shared by the
 * expanded preset card and the configuring-preset sheet, plus the
 * engine-check cancellation regression against the controller itself
 * (strict fakes only — no Robolectric).
 */
class ModelsControllerTest {

    private fun tempDir(): File = Files.createTempDirectory("essencia-models").toFile()

    @Test
    fun diskProbe_requiresExactCatalogSizeAndFindsCustomRefs() {
        val modelsDir = tempDir()
        val customDir = File(modelsDir, "custom").apply { mkdirs() }
        val model = CatalogModel(
            id = "test-model",
            task = ModelTask.TEXT,
            displayName = "Test model",
            downloadUrl = "https://example.invalid/model.gguf",
            sourceUrl = "https://example.invalid/model",
            sha256 = "00",
            sizeBytes = 4,
            licenseLabel = "MIT",
            fileName = "test.gguf",
        )
        val file = File(modelsDir, model.fileName)
        file.writeBytes(byteArrayOf(1, 2, 3))
        assertFalse(ModelsDiskProbe.isInstalled(model, modelsDir))
        file.writeBytes(byteArrayOf(1, 2, 3, 4))
        assertTrue(ModelsDiskProbe.isInstalled(model, modelsDir))

        // Catalog files absent from the models dir are never installed.
        assertTrue(ModelsDiskProbe.probeInstalledModels(modelsDir).isEmpty())
        val catalogModel = ModelCatalog.PACKS.first().models.first()
        assertFalse(ModelsDiskProbe.isRefInstalled(catalogModel.id, modelsDir, customDir))

        File(customDir, "mine.gguf").writeBytes(byteArrayOf(1))
        assertTrue(ModelsDiskProbe.isRefInstalled("custom:mine.gguf", modelsDir, customDir))
        assertFalse(ModelsDiskProbe.isRefInstalled("custom:missing.gguf", modelsDir, customDir))

        val missing = ModelsDiskProbe.missingRefs(
            setOf("custom:mine.gguf", "custom:missing.gguf", catalogModel.id),
            modelsDir,
            customDir,
        )
        assertEquals(setOf("custom:missing.gguf", catalogModel.id), missing)
        file.delete()
        modelsDir.deleteRecursively()
    }

    @Test
    fun switchingFromBenchedPackToUnbenchedConfigRefreshesBenchAndAllowsAutoBench() {
        val lite = ModelCatalog.PACKS.first { it.id == "lite" }
        val standard = ModelCatalog.PACKS.first { it.id == "standard" }
        val liteState = ModelsUiState(
            selectedPackId = lite.id,
            activeConfigKey = "pack:${lite.id}",
            benchSummary = "4 threads · cpu",
        )
        assertFalse(
            "a benched configuration must not auto-bench again",
            liteState.canAutoBench(hasTransport = true),
        )

        // Switching from benched pack:lite to unbenched pack:standard
        // refreshes benchSummary from registry.benchSummary (null).
        val standardState = liteState.withConfigRefresh(
            activeConfigKey = "pack:${standard.id}",
            benchSummary = null,
            selectedPackId = standard.id,
        )
        assertEquals("pack:${standard.id}", standardState.activeConfigKey)
        assertNull(standardState.benchSummary)
        assertTrue(
            "an unbenched pack must be eligible for maybeAutoBench()",
            standardState.canAutoBench(hasTransport = true),
        )

        // Switching to an unbenched preset likewise resets benchSummary.
        val presetState = standardState.withConfigRefresh(
            activeConfigKey = "preset:p1",
            benchSummary = null,
        )
        assertEquals("preset:p1", presetState.activeConfigKey)
        assertNull(presetState.benchSummary)
        assertTrue(presetState.canAutoBench(hasTransport = true))
        assertFalse(presetState.canAutoBench(hasTransport = false))
    }

    @Test
    fun uiState_isImmutableSnapshot() {
        val initial = ModelsUiState()
        val next = initial.copy(
            installedIds = setOf("model"),
            message = "Ready",
        )
        assertTrue(initial.installedIds.isEmpty())
        assertNull(initial.message)
        assertEquals(setOf("model"), next.installedIds)
        assertEquals("Ready", next.message)
    }

    @Test
    fun engineCheckCancellationClearsBenchFlagAndToast() {
        runBlocking {
            val filesDir = tempDir()
            val customDir = File(filesDir, "models/custom").apply { mkdirs() }
            File(customDir, "bench.gguf").writeBytes(byteArrayOf(1))
            val context = FakeModelsContext(filesDir)
            val registry = ModelRegistry(context)
            registry.addCustom(
                CustomModel(
                    displayName = "Bench",
                    fileName = "bench.gguf",
                    kind = CustomModelKind.GGUF,
                    sizeBytes = 1,
                ),
            )
            registry.addPreset(
                ModelPreset(
                    id = "p1",
                    name = "Bench cfg",
                    textRef = "custom:bench.gguf",
                    speechRef = null,
                    visionRef = null,
                ),
            )
            registry.activatePreset("p1")

            val transport = CancellingBenchTransport()
            val job = Job()
            val controller = ModelsController(
                context = context,
                scope = CoroutineScope(job + Dispatchers.Default),
                transport = { transport },
                onActiveConfigChange = {},
            )

            controller.runEngineCheck()
            transport.benchStarted.await()
            assertTrue(
                "the bench flag is set while the check is in flight",
                controller.state.value.benchRunning,
            )
            assertEquals("Running engine check…", controller.state.value.message)

            job.cancel()
            transport.release.complete(Unit)
            job.join()

            assertFalse(
                "cancellation must clear benchRunning",
                controller.state.value.benchRunning,
            )
            assertNull(
                "cancellation must dismiss the 'Running engine check…' toast",
                controller.state.value.message,
            )
            filesDir.deleteRecursively()
        }
    }

    @Test
    fun availableStorageBytesResolvesPositiveSpaceForUncreatedDirectory() {
        val tempRoot = kotlin.io.path.createTempDirectory("models-storage-test").toFile()
        try {
            val uncreatedModelsDir = File(tempRoot, "nested/models")
            assertFalse(uncreatedModelsDir.exists())
            // Raw File.usableSpace returns 0L when a directory does not exist
            // yet; ModelsDiskProbe.availableStorageBytes must create/walk up
            // so fresh installs do not falsely claim zero free space.
            val bytes = ModelsDiskProbe.availableStorageBytes(uncreatedModelsDir)
            assertTrue("expected positive usableSpace, got $bytes", bytes > 0L)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun refreshInstalledModelsComputesStorageAndDetailsLabelsOffComposition() {
        // Regression: the Local Models page used to walk the models
        // dir and read SharedPreferences inside composition on every
        // recomposition; both labels now live in ModelsUiState and are
        // computed by refreshInstalledModels on the IO dispatcher.
        runBlocking {
            val filesDir = tempDir()
            val modelsDir = File(filesDir, "models").apply { mkdirs() }
            File(modelsDir, "a.gguf").writeBytes(ByteArray(2048))
            val context = FakeModelsContext(filesDir)
            val controller = ModelsController(
                context = context,
                scope = CoroutineScope(Job() + Dispatchers.Default),
                transport = { null },
                onActiveConfigChange = {},
            )
            controller.refreshInstalledModels()
            awaitCondition { controller.state.value.modelDirUsageLabel.isNotEmpty() }
            assertEquals("2 KB", controller.state.value.modelDirUsageLabel)
            assertEquals("Advanced", controller.state.value.detailsStatusLabel)

            // One tuning value off its default flips the Details status.
            val config = EngineConfigStore.load(context)
            EngineConfigStore.save(
                context,
                config.copy(enableReasoning = !config.enableReasoning),
            )
            controller.refreshInstalledModels()
            awaitCondition { controller.state.value.detailsStatusLabel == "Customised" }
            filesDir.deleteRecursively()
        }
    }

    @Test
    fun benchThreadsBatchFallsBackToDecodeThreadsWhenUnset() {
        val filesDir = tempDir()
        val context = FakeModelsContext(filesDir)
        val registry = ModelRegistry(context)
        // Pre-split install: only the decode count was persisted.
        registry.benchThreads = 4
        registry.benchThreadsBatch = 0
        assertEquals(
            "unset batch threads must resolve to the decode count",
            4,
            ModelRegistry.effectiveThreadsBatch(registry.benchThreads, registry.benchThreadsBatch),
        )
        // Split winner (2d/4p): both counts survive the prefs round-trip
        // and resolve to themselves.
        registry.benchThreads = 2
        registry.benchThreadsBatch = 4
        val reopened = ModelRegistry(context)
        assertEquals(2, reopened.benchThreads)
        assertEquals(4, reopened.benchThreadsBatch)
        assertEquals(
            4,
            ModelRegistry.effectiveThreadsBatch(reopened.benchThreads, reopened.benchThreadsBatch),
        )
        filesDir.deleteRecursively()
    }

    @Test
    fun engineCheckPersistsWinningThreadsBatch() {
        runBlocking {
            val filesDir = tempDir()
            val customDir = File(filesDir, "models/custom").apply { mkdirs() }
            File(customDir, "bench.gguf").writeBytes(byteArrayOf(1))
            val context = FakeModelsContext(filesDir)
            val registry = ModelRegistry(context)
            registry.addCustom(
                CustomModel(
                    displayName = "Bench",
                    fileName = "bench.gguf",
                    kind = CustomModelKind.GGUF,
                    sizeBytes = 1,
                ),
            )
            registry.addPreset(
                ModelPreset(
                    id = "p1",
                    name = "Bench cfg",
                    textRef = "custom:bench.gguf",
                    speechRef = null,
                    visionRef = null,
                ),
            )
            registry.activatePreset("p1")

            val transport = RecordingBenchTransport(
                BenchOutcomeFfi(
                    backend = "cpu",
                    threads = 2u,
                    threadsBatch = 4u,
                    summary = "cpu · 2d/4p thread(s)",
                    candidates = "",
                ),
            )
            val controller = ModelsController(
                context = context,
                scope = CoroutineScope(Job() + Dispatchers.Default),
                transport = { transport },
                onActiveConfigChange = {},
            )
            controller.runEngineCheck()
            // The bench runs on the IO dispatcher; wait for the persist.
            awaitCondition { registry.benchThreadsBatch == 4 }
            assertEquals(2, registry.benchThreads)
            assertEquals(4, registry.benchThreadsBatch)
            assertEquals("cpu · 2d/4p thread(s)", registry.benchSummary)
            filesDir.deleteRecursively()
        }
    }

    @Test
    fun tierSwitchResetsBenchCalibrationOnlyOnRealModelChange() {
        val filesDir = tempDir()
        val customDir = File(filesDir, "models/custom").apply { mkdirs() }
        File(customDir, "bench.gguf").writeBytes(byteArrayOf(1))
        val context = FakeModelsContext(filesDir)
        val registry = ModelRegistry(context)
        registry.addCustom(
            CustomModel(
                displayName = "Bench",
                fileName = "bench.gguf",
                kind = CustomModelKind.GGUF,
                sizeBytes = 1,
            ),
        )
        // Seed calibration for the default pack:lite configuration.
        registry.benchSummary = "4 threads · cpu"
        registry.benchBackend = "cpu"
        registry.benchThreads = 4
        registry.benchThreadsBatch = 2
        // No transport: no auto-bench re-persists over the assertions.
        val controller = ModelsController(
            context = context,
            scope = CoroutineScope(Job() + Dispatchers.Default),
            transport = { null },
            onActiveConfigChange = {},
        )
        val lite = ModelCatalog.PACKS.first { it.id == "lite" }

        // No-op re-select of the already-active Lite tier keeps the
        // calibration and the persisted engine untouched.
        controller.usePack(lite)
        assertEquals("4 threads · cpu", registry.benchSummary)
        assertEquals(4, registry.benchThreads)
        assertEquals(2, registry.benchThreadsBatch)
        assertEquals(
            InferenceEngine.LLAMA_STABLE,
            EngineConfigStore.load(context).engine,
        )

        // Switching to Standard changes the active text model: the
        // calibration resets and the engine routes to LiteRT-LM with
        // the built-in bundle selection.
        controller.useRecommendedTier()
        assertNull(registry.benchSummary)
        assertNull(registry.benchBackend)
        assertEquals(0, registry.benchThreads)
        assertEquals(0, registry.benchThreadsBatch)
        assertEquals(
            InferenceEngine.LITERT_EXPERIMENTAL,
            EngineConfigStore.load(context).engine,
        )
        assertEquals(
            LiteRtPreset.ID,
            EngineConfigStore.load(context).activeLiteRtPresetId,
        )

        // No-op re-select of Standard keeps the cleared calibration.
        controller.useRecommendedTier()
        assertEquals(0, registry.benchThreads)
        assertEquals(0, registry.benchThreadsBatch)

        // Switching to a custom GGUF changes the text model again: the
        // engine routes back to Stable (deterministic routing) and the
        // calibration stays reset.
        controller.useCustomTextFile("bench.gguf")
        assertEquals(0, registry.benchThreads)
        assertEquals(0, registry.benchThreadsBatch)
        assertEquals(
            InferenceEngine.LLAMA_STABLE,
            EngineConfigStore.load(context).engine,
        )
        filesDir.deleteRecursively()
    }

    @Test
    fun installStandardTierSkipsDownloadsWhenBundleAndWhisperInstalledAtExactSize() {
        runBlocking {
            val filesDir = tempDir()
            val context = FakeModelsContext(filesDir)
            val modelsDir = File(filesDir, "models")
            // Both tier files present at their exact pinned sizes —
            // sparse so the 2.5 GB bundle probe costs no real disk.
            sparseFile(
                LiteRtPreset.modelFile(modelsDir),
                LiteRtPreset.SIZE_BYTES,
            )
            val whisper = requireNotNull(
                ModelCatalog.modelById(STANDARD_TIER_SPEECH_MODEL_ID),
            )
            sparseFile(File(modelsDir, whisper.fileName), whisper.sizeBytes)

            val controller = ModelsController(
                context = context,
                scope = CoroutineScope(Job() + Dispatchers.Default),
                transport = { null },
                onActiveConfigChange = {},
            )
            controller.installStandardTier()

            // The tier activation routed the engine synchronously.
            assertEquals(
                InferenceEngine.LITERT_EXPERIMENTAL,
                EngineConfigStore.load(context).engine,
            )
            assertEquals(
                "litert:" + LiteRtPreset.ID,
                controller.state.value.activeTextModelKey,
            )
            // The refreshed snapshot sees the exact-size bundle …
            awaitCondition { controller.state.value.litertBuiltinInstalled }
            // … and the live probe skips BOTH downloads: nothing may
            // ever flip a download flag or raise a message.
            val deadline = System.currentTimeMillis() + 1_500
            while (System.currentTimeMillis() < deadline) {
                val state = controller.state.value
                assertFalse("the installed bundle must not re-download", state.litertDownloading)
                assertNull("no model download may be queued", state.downloadingId)
                assertNull("a fully installed tier stays quiet", state.message)
                Thread.sleep(10)
            }
            filesDir.deleteRecursively()
        }
    }

    @Test
    fun installLiteTierKeepsCalibrationOnDefaultTierAndQueuesMissingFiles() {
        runBlocking {
            val filesDir = tempDir()
            val context = FakeModelsContext(filesDir)
            val registry = ModelRegistry(context)
            // Fresh install: pack:lite is already the active text model
            // and no pack file exists on disk.
            registry.benchSummary = "4 threads · cpu"
            registry.benchBackend = "cpu"
            registry.benchThreads = 4
            registry.benchThreadsBatch = 2
            // No transport: no auto-bench re-persists over the assertions.
            val controller = ModelsController(
                context = context,
                scope = CoroutineScope(Job() + Dispatchers.Default),
                transport = { null },
                onActiveConfigChange = {},
            )
            assertEquals("pack:lite", controller.state.value.activeTextModelKey)
            val firstMissing = ModelCatalog.PACKS.first { it.id == "lite" }
                .models.first()

            controller.installLiteTier()

            // The already-default tier is not a real model switch: the
            // bench calibration survives untouched (the usePack no-op
            // semantics), routing stays Stable, and the pack activates.
            assertEquals("4 threads · cpu", registry.benchSummary)
            assertEquals("cpu", registry.benchBackend)
            assertEquals(4, registry.benchThreads)
            assertEquals(2, registry.benchThreadsBatch)
            assertEquals("lite", registry.selectedPackId)
            assertEquals(
                InferenceEngine.LLAMA_STABLE,
                EngineConfigStore.load(context).engine,
            )

            // Unlike the usePack no-op, the missing files still queue a
            // download: catch the live queue and cancel it, or accept
            // the fast network-failure message — both prove the queue
            // fired (the regression queued nothing and set no message).
            var queued = false
            val deadline = System.currentTimeMillis() + 5_000
            while (!queued && System.currentTimeMillis() < deadline) {
                val state = controller.state.value
                if (state.downloadingId != null) {
                    assertEquals(firstMissing.id, state.downloadingId)
                    controller.cancelDownloads()
                    queued = true
                } else if (state.message != null) {
                    queued = true
                }
                Thread.sleep(2)
            }
            assertTrue(
                "the missing Lite pack files must queue a download",
                queued,
            )
            filesDir.deleteRecursively()
        }
    }

    /** Creates [file] at [sizeBytes] without writing it — a sparse file
      *  whose `length()` matches, so exact-size disk probes pass on any
      *  filesystem without burning real space. */
    private fun sparseFile(file: File, sizeBytes: Long) {
        file.parentFile?.mkdirs()
        RandomAccessFile(file, "rw").use { it.setLength(sizeBytes) }
    }

    @Test
    fun customTextFileSwitchResetsBenchOnlyWhenFileChanges() {
        val filesDir = tempDir()
        val customDir = File(filesDir, "models/custom").apply { mkdirs() }
        File(customDir, "bench.gguf").writeBytes(byteArrayOf(1))
        File(customDir, "other.gguf").writeBytes(byteArrayOf(2))
        val context = FakeModelsContext(filesDir)
        val registry = ModelRegistry(context)
        registry.addCustom(
            CustomModel(
                displayName = "Bench",
                fileName = "bench.gguf",
                kind = CustomModelKind.GGUF,
                sizeBytes = 1,
            ),
        )
        registry.addCustom(
            CustomModel(
                displayName = "Other",
                fileName = "other.gguf",
                kind = CustomModelKind.GGUF,
                sizeBytes = 2,
            ),
        )
        // No transport: resets stay synchronous (no auto-bench).
        val controller = ModelsController(
            context = context,
            scope = CoroutineScope(Job() + Dispatchers.Default),
            transport = { null },
            onActiveConfigChange = {},
        )
        // First custom selection activates a synthesized preset.
        controller.useCustomTextFile("bench.gguf")
        registry.benchSummary = "cpu · 2d/4p thread(s)"
        registry.benchThreads = 2
        registry.benchThreadsBatch = 4
        val activeKeyAfterFirst = controller.state.value.activeConfigKey
        assertTrue(activeKeyAfterFirst.startsWith("preset:"))

        // No-op re-select of the same file keeps the calibration.
        controller.useCustomTextFile("bench.gguf")
        assertEquals("cpu · 2d/4p thread(s)", registry.benchSummary)
        assertEquals(2, registry.benchThreads)
        assertEquals(4, registry.benchThreadsBatch)

        // Switching to another custom file changes the text model:
        // the calibration resets.
        controller.useCustomTextFile("other.gguf")
        assertNull(registry.benchSummary)
        assertEquals(0, registry.benchThreads)
        assertEquals(0, registry.benchThreadsBatch)
        // GGUF stays on the stable engine (deterministic routing).
        assertEquals(
            InferenceEngine.LLAMA_STABLE,
            EngineConfigStore.load(context).engine,
        )
        filesDir.deleteRecursively()
    }

    @Test
    fun useSpeechModelPreservesActivePackAndBenchAndSupportsExplicitNull() {
        val filesDir = tempDir()
        val customDir = File(filesDir, "models/custom").apply { mkdirs() }
        File(customDir, "whisper-mine.bin").writeBytes(byteArrayOf(1))
        val context = FakeModelsContext(filesDir)
        val registry = ModelRegistry(context)
        val custom = CustomModel(
            displayName = "My Whisper",
            fileName = "whisper-mine.bin",
            kind = CustomModelKind.WHISPER_BIN,
            sizeBytes = 1,
        )
        registry.addCustom(custom)
        registry.activatePack("lite")
        registry.benchSummary = "4 threads · cpu"
        registry.benchBackend = "cpu"
        registry.benchThreads = 4
        registry.benchThreadsBatch = 2

        val controller = ModelsController(
            context = context,
            scope = CoroutineScope(Job() + Dispatchers.Default),
            transport = { null },
            onActiveConfigChange = {},
        )
        val customRef = ModelRegistry.customRef(custom.fileName)
        controller.useSpeechModel(customRef)

        assertEquals("pack:lite", registry.activeConfigKey)
        assertEquals("pack:lite", controller.state.value.activeConfigKey)
        assertEquals("pack:lite", controller.state.value.activeTextModelKey)
        assertTrue(controller.isPackActive("lite"))
        assertTrue(registry.presets().isEmpty())
        assertEquals("4 threads · cpu", registry.benchSummary)
        assertEquals("cpu", registry.benchBackend)
        assertEquals(4, registry.benchThreads)
        assertEquals(2, registry.benchThreadsBatch)
        assertEquals(customRef, registry.slotRef(ModelTask.SPEECH))
        assertEquals(customRef, controller.state.value.activeSpeechRef)
        assertEquals("My Whisper", controller.state.value.activeSpeechModelName)
        assertEquals("Active speech model", controller.usedByLine(custom))

        // Explicit null clears speech without falling back to Lite pack's Whisper.
        controller.useSpeechModel(null)
        assertEquals("pack:lite", registry.activeConfigKey)
        assertEquals("pack:lite", controller.state.value.activeTextModelKey)
        assertTrue(controller.isPackActive("lite"))
        assertEquals("4 threads · cpu", registry.benchSummary)
        assertEquals("cpu", registry.benchBackend)
        assertEquals(4, registry.benchThreads)
        assertEquals(2, registry.benchThreadsBatch)
        assertNull(registry.slotRef(ModelTask.SPEECH))
        assertNull(controller.state.value.activeSpeechRef)
        assertNull(controller.state.value.activeSpeechModelName)
        assertEquals("Unused", controller.usedByLine(custom))

        // Re-select custom speech, then remove it: explicit flag stays true
        // so the slot stays cleared instead of falling back to Lite pack.
        controller.useSpeechModel(customRef)
        assertEquals(customRef, registry.slotRef(ModelTask.SPEECH))
        registry.removeCustom(custom.fileName)
        assertNull(registry.slotRef(ModelTask.SPEECH))

        filesDir.deleteRecursively()
    }

    @Test
    fun downloadChannelsAreMutuallyExclusiveAndPreserveCancelFlag() {
        val filesDir = tempDir()
        val context = FakeModelsContext(filesDir)
        val model = ModelCatalog.PACKS.first().models.first()

        // Manual queue dispatchers keep launched coroutines parked until
        // we inspect the busy guards and cancel state.
        val scopeQueue = ArrayDeque<Runnable>()
        val ioQueue = ArrayDeque<Runnable>()
        val heldScopeDispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                scopeQueue.addLast(block)
            }
        }
        val heldIoDispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                ioQueue.addLast(block)
            }
        }
        val controller = ModelsController(
            context = context,
            scope = CoroutineScope(Job() + heldScopeDispatcher),
            transport = { null },
            onActiveConfigChange = {},
            ioDispatcher = heldIoDispatcher,
        )

        fun drainQueues() {
            while (scopeQueue.isNotEmpty() || ioQueue.isNotEmpty()) {
                while (scopeQueue.isNotEmpty()) scopeQueue.removeFirst().run()
                while (ioQueue.isNotEmpty()) ioQueue.removeFirst().run()
            }
        }

        // Direction 1: startDownloads active blocks downloadLitertBuiltin
        // and downloadEmbedding, and neither clears cancelFlag.
        controller.startDownloads(listOf(model), null)
        assertEquals(model.id, controller.state.value.downloadingId)
        controller.cancelDownloads()
        assertNull(controller.downloadLitertBuiltin())
        assertFalse(controller.state.value.litertDownloading)
        controller.downloadEmbedding()
        assertFalse(controller.state.value.embeddingDownloading)
        drainQueues()
        assertNull(controller.state.value.downloadingId)
        assertEquals("Download cancelled.", controller.state.value.message)

        // Direction 2: downloadLitertBuiltin active blocks startDownloads
        // and downloadEmbedding. Step scopeQueue once so the coroutine
        // enters try/finally and parks at its first IO suspension.
        val litertJob = requireNotNull(controller.downloadLitertBuiltin())
        assertTrue(controller.state.value.litertDownloading)
        scopeQueue.removeFirst().run()
        assertTrue(controller.state.value.litertDownloading)
        controller.startDownloads(listOf(model), null)
        assertNull(controller.state.value.downloadingId)
        controller.downloadEmbedding()
        assertFalse(controller.state.value.embeddingDownloading)
        litertJob.cancel()
        drainQueues()
        assertFalse(controller.state.value.litertDownloading)

        filesDir.deleteRecursively()
    }

    @Test
    fun hasEnoughFreeSpaceEnforcesHeadroomAndHandlesUnknownOrOverflow() {
        assertTrue(hasEnoughFreeSpace(declaredSizeBytes = null, availableBytes = 0L))
        assertTrue(hasEnoughFreeSpace(declaredSizeBytes = -1L, availableBytes = 0L))
        assertTrue(
            hasEnoughFreeSpace(
                declaredSizeBytes = 100_000_000L,
                availableBytes = 100_000_000L + STORAGE_HEADROOM_BYTES,
            ),
        )
        assertFalse(
            hasEnoughFreeSpace(
                declaredSizeBytes = 100_000_000L,
                availableBytes = 100_000_000L + STORAGE_HEADROOM_BYTES - 1L,
            ),
        )
        assertFalse(
            hasEnoughFreeSpace(
                declaredSizeBytes = Long.MAX_VALUE,
                availableBytes = 1_000_000_000L,
            ),
        )
    }

    /** Polls [condition] until true or a 5 s deadline; fails on timeout. */
    @Test
    fun speakerModelPathsResolveBuiltInCustomFallbackAndDeletion() {
        val filesDir = tempDir()
        try {
            val registry = ModelRegistry(FakeModelsContext(filesDir))
            val segModel = ModelCatalog.DIARIZATION_SEGMENTATION_MODEL
            val embModel = ModelCatalog.DIARIZATION_EMBEDDING_MODEL
            val builtinSeg = registry.diarizationSegmentationFile().apply {
                parentFile?.mkdirs()
            }
            RandomAccessFile(builtinSeg, "rw").use { it.setLength(segModel.sizeBytes) }
            val builtinEmb = registry.diarizationEmbeddingFile()
            RandomAccessFile(builtinEmb, "rw").use { it.setLength(embModel.sizeBytes) }

            assertEquals(SpeakerModelMode.BuiltIn, registry.speakerModelMode)
            assertTrue(registry.builtinSpeakerModelsInstalled())
            val builtin = registry.resolveSpeakerModelPaths()!!
            assertEquals(builtinSeg.absolutePath, builtin.segmentationPath)
            assertEquals(builtinEmb.absolutePath, builtin.embeddingPath)

            // Unique import target never overwrites an existing copy.
            val segTarget = registry.uniqueSpeakerImportFile("My Voice.onnx")
            assertTrue(segTarget.name.endsWith(".onnx"))
            segTarget.writeBytes(ByteArray(16))
            val secondTarget = registry.uniqueSpeakerImportFile("My Voice.onnx")
            assertTrue(segTarget.name != secondTarget.name)
            assertTrue(secondTarget.name.endsWith(".onnx"))

            registry.saveCustomSpeakerModel(
                SpeakerModelSlot.Segmentation,
                CustomSpeakerModel("My Voice.onnx", segTarget.name, 16L),
            )
            // BuiltIn mode still ignores custom files.
            assertEquals(
                builtinSeg.absolutePath,
                registry.resolveSpeakerModelPaths()!!.segmentationPath,
            )
            registry.speakerModelMode = SpeakerModelMode.Custom
            val customFallback = registry.resolveSpeakerModelPaths()!!
            assertEquals(segTarget.absolutePath, customFallback.segmentationPath)
            assertEquals(builtinEmb.absolutePath, customFallback.embeddingPath)
            val snapshot = registry.speakerModelSnapshot()
            assertEquals(SpeakerModelMode.Custom, snapshot.mode)
            assertTrue(snapshot.customSegmentationPresent)
            assertFalse(snapshot.customEmbeddingPresent)
            assertTrue(snapshot.builtinInstalled)
            assertTrue(snapshot.resolved != null)

            // Missing custom copied file falls back per slot to the built-in.
            segTarget.delete()
            val fallback = registry.resolveSpeakerModelPaths()!!
            assertEquals(builtinSeg.absolutePath, fallback.segmentationPath)
            assertEquals(builtinEmb.absolutePath, fallback.embeddingPath)

            // Deleting built-ins never removes custom imports, and a single
            // custom slot cannot resolve when the other fallback is gone.
            val customSegFile = registry.uniqueSpeakerImportFile("seg-custom.onnx")
            customSegFile.writeBytes(ByteArray(32))
            registry.saveCustomSpeakerModel(
                SpeakerModelSlot.Segmentation,
                CustomSpeakerModel("seg-custom.onnx", customSegFile.name, 32L),
            )
            registry.deleteDiarizationModels()
            assertFalse(registry.builtinSpeakerModelsInstalled())
            assertTrue(customSegFile.isFile)
            assertNull(registry.resolveSpeakerModelPaths())

            val customEmbFile = registry.uniqueSpeakerImportFile("emb-custom.onnx")
            customEmbFile.writeBytes(ByteArray(48))
            registry.saveCustomSpeakerModel(
                SpeakerModelSlot.Embedding,
                CustomSpeakerModel("emb-custom.onnx", customEmbFile.name, 48L),
            )
            val bothCustom = registry.resolveSpeakerModelPaths()!!
            assertEquals(customSegFile.absolutePath, bothCustom.segmentationPath)
            assertEquals(customEmbFile.absolutePath, bothCustom.embeddingPath)

            registry.clearCustomSpeakerModel(SpeakerModelSlot.Segmentation)
            assertNull(registry.customSpeakerModel(SpeakerModelSlot.Segmentation))
            assertTrue(registry.customSpeakerFile(SpeakerModelSlot.Embedding) == customEmbFile)
        } finally {
            filesDir.deleteRecursively()
        }
    }

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertTrue("condition not met within deadline", condition())
    }
}

/**
 * Transport fake whose `benchmarkTextModel` blocks mid-flight until the
 * test cancels the run and releases the call, then reports cancellation —
 * mirroring how cancellation surfaces around the blocking native bench.
 */
private class CancellingBenchTransport : TransportHandle(NoHandle) {
    val benchStarted = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()

    override fun benchmarkTextModel(modelPath: String): BenchOutcomeFfi {
        benchStarted.complete(Unit)
        runBlocking { release.await() }
        throw CancellationException("engine check cancelled mid-bench")
    }
}

/** Transport fake that answers the engine check with a fixed outcome. */
private class RecordingBenchTransport(private val outcome: BenchOutcomeFfi) :
    TransportHandle(NoHandle) {
    override fun benchmarkTextModel(modelPath: String): BenchOutcomeFfi = outcome
}

/** JVM-safe Context: real temp filesDir, in-memory SharedPreferences. */
private class FakeModelsContext(private val filesDir: File) : ContextWrapper(null) {
    private val prefs = FakeSharedPreferences()

    override fun getApplicationContext(): Context = this
    override fun getFilesDir(): File = filesDir
    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = prefs
}

/** Minimal in-memory [SharedPreferences] — enough for [ModelRegistry]. */
private class FakeSharedPreferences : SharedPreferences {
    private val values = mutableMapOf<String, Any?>()

    override fun getAll(): MutableMap<String, *> = values

    override fun getString(key: String, defValue: String?): String? =
        values[key] as? String ?: defValue

    override fun getStringSet(
        key: String,
        defValues: MutableSet<String>?,
    ): MutableSet<String>? {
        val stored = values[key]
        if (stored is Set<*>) return stored.mapTo(mutableSetOf()) { it as String }
        return defValues
    }

    override fun getInt(key: String, defValue: Int): Int = values[key] as? Int ?: defValue

    override fun getLong(key: String, defValue: Long): Long = values[key] as? Long ?: defValue

    override fun getFloat(key: String, defValue: Float): Float = values[key] as? Float ?: defValue

    override fun getBoolean(key: String, defValue: Boolean): Boolean =
        values[key] as? Boolean ?: defValue

    override fun contains(key: String): Boolean = key in values

    override fun edit(): SharedPreferences.Editor = FakeEditor()

    override fun registerOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) = Unit

    override fun unregisterOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) = Unit

    private inner class FakeEditor : SharedPreferences.Editor {
        private val staged = mutableMapOf<String, Any?>()
        private val dropped = mutableSetOf<String>()
        private var cleared = false

        override fun putString(key: String, value: String?) = apply { staged[key] = value }

        override fun putStringSet(key: String, set: MutableSet<String>?) =
            apply { staged[key] = set }

        override fun putInt(key: String, value: Int) = apply { staged[key] = value }

        override fun putLong(key: String, value: Long) = apply { staged[key] = value }

        override fun putFloat(key: String, value: Float) = apply { staged[key] = value }

        override fun putBoolean(key: String, value: Boolean) = apply { staged[key] = value }

        override fun remove(key: String) = apply {
            staged.remove(key)
            dropped += key
        }

        override fun clear() = apply { cleared = true }

        override fun commit(): Boolean {
            flush()
            return true
        }

        override fun apply() {
            flush()
        }

        private fun flush() {
            if (cleared) values.clear()
            dropped.forEach { values.remove(it) }
            staged.forEach { (key, value) -> values[key] = value }
            cleared = false
            dropped.clear()
            staged.clear()
        }
    }
}
