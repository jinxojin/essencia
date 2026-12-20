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
    fun slotRows_coverAllTasksInOrderWithMissingLabelAndVisionHint() {
        val custom = CustomModel(
            displayName = "Big custom",
            fileName = "big.gguf",
            kind = CustomModelKind.GGUF,
            sizeBytes = 10,
        )
        val preset = ModelPreset(
            id = "p1",
            name = "Big",
            textRef = "custom:big.gguf",
            speechRef = null,
            visionRef = "missing-projector",
        )
        val rows = buildModelSlotRows(
            preset = preset,
            customs = listOf(custom),
            missingRefs = setOf("missing-projector"),
        )
        assertEquals(
            listOf(ModelTask.TEXT, ModelTask.SPEECH, ModelTask.VISION),
            rows.map { it.task },
        )
        val text = rows[0]
        assertEquals("Big custom", text.name)
        assertEquals("Big custom", text.label)
        assertFalse(text.missing)
        assertNull(text.hint)

        val speech = rows[1]
        assertEquals("Not set", speech.name)
        assertEquals("Not set", speech.label)
        assertFalse(speech.missing)
        assertNull(speech.hint)

        val vision = rows[2]
        assertEquals("missing-projector", vision.name)
        assertEquals("missing-projector (missing)", vision.label)
        assertTrue(vision.missing)
        assertEquals("Must match the text model", vision.hint)
    }

    @Test
    fun slotCandidates_useInstalledSnapshotAndPairingGuard() {
        val lite = ModelCatalog.PACKS.first { it.id == "lite" }
        val standard = ModelCatalog.PACKS.first { it.id == "standard" }
        val liteVision = lite.models.first { it.task == ModelTask.VISION }
        val standardVision = standard.models.first { it.task == ModelTask.VISION }
        val liteText = lite.models.first { it.task == ModelTask.TEXT }
        val preset = ModelPreset(
            id = "p1",
            name = "Lite",
            textRef = liteText.id,
            speechRef = null,
            visionRef = null,
        )
        val custom = CustomModel(
            displayName = "My speech",
            fileName = "speech.bin",
            kind = CustomModelKind.WHISPER_BIN,
            sizeBytes = 10,
        )
        val candidates = buildSlotCandidates(
            preset = preset,
            task = ModelTask.VISION,
            customs = listOf(custom),
            installedIds = setOf(liteVision.id, standardVision.id),
        )
        val byRef = candidates.associateBy { it.ref }
        val liteCandidate = byRef[liteVision.id]!!
        val standardCandidate = byRef[standardVision.id]!!
        assertTrue(liteCandidate.enabled)
        assertFalse(standardCandidate.enabled)
        assertTrue(candidates.any { it.ref == null && it.label == "Not set" })
        // Whisper custom is not offered for the vision task.
        assertFalse(candidates.any { it.ref == ModelRegistry.customRef(custom.fileName) })
    }

    @Test
    fun switchingFromBenchedPackToUnbenchedConfigRefreshesBenchAndAllowsAutoBench() {
        val lite = ModelCatalog.PACKS.first { it.id == "lite" }
        val standard = ModelCatalog.PACKS.first { it.id == "standard" }
        val liteText = lite.models.first { it.task == ModelTask.TEXT }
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
        val preset = ModelPreset(
            id = "p1",
            name = "Standard",
            textRef = liteText.id,
            speechRef = null,
            visionRef = null,
        )
        val presetState = standardState.withConfigRefresh(
            activeConfigKey = "preset:${preset.id}",
            benchSummary = null,
            presets = listOf(preset),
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
                transport = transport,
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
                transport = transport,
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
    fun chooseSlotTextChangeResetsBenchThreadsPair() {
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
        registry.benchThreads = 2
        registry.benchThreadsBatch = 4
        // No transport: the reset assertions stay synchronous (no
        // auto-bench would re-persist over them).
        val controller = ModelsController(
            context = context,
            scope = CoroutineScope(Job() + Dispatchers.Default),
            transport = null,
            onActiveConfigChange = {},
        )
        controller.chooseSlot("p1", ModelTask.TEXT, "custom:other.gguf")
        assertEquals(0, registry.benchThreads)
        assertEquals(0, registry.benchThreadsBatch)
        assertNull(registry.benchSummary)
        assertNull(registry.benchBackend)
        filesDir.deleteRecursively()
    }

    /** Polls [condition] until true or a 5 s deadline; fails on timeout. */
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
