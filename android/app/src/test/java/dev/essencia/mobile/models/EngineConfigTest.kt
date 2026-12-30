package dev.essencia.mobile.models

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-0084 engine-configuration defaults, clamps, and sanitizing. */
class EngineConfigTest {

    @Test
    fun defaultsMatchPreviousEngineBehaviour() {
        val config = EngineConfig()
        assertEquals("", config.extraInstructions)
        assertEquals(4096, config.contextTokens)
        assertEquals(1024, config.maxTokens)
        assertEquals(0.1f, config.temperature)
        assertTrue(config.autoDiscardScreenshots)
        // llama.cpp stays the default engine (zero-regression rule).
        assertEquals(InferenceEngine.LLAMA_STABLE, config.engine)
        assertEquals(InferenceEngine.LLAMA_STABLE, EngineConfig.DEFAULT_ENGINE)
        assertEquals(TapeKindPreference.Auto, config.tapeKindDefault)
    }

    @Test
    fun tapeKindDefaultPersistsRoundTripAndFallsBackToAuto() {
        val context = FakeEngineConfigContext()
        assertEquals(TapeKindPreference.Auto, EngineConfigStore.loadTapeKindDefault(context))
        assertEquals(TapeKindPreference.Auto, TapeKindPreference.fromStorageKey(null))
        assertEquals(TapeKindPreference.Auto, TapeKindPreference.fromStorageKey("unknown"))

        EngineConfigStore.saveTapeKindDefault(context, TapeKindPreference.Interview)
        assertEquals(TapeKindPreference.Interview, EngineConfigStore.loadTapeKindDefault(context))
        assertEquals(TapeKindPreference.Interview, EngineConfigStore.load(context).tapeKindDefault)

        EngineConfigStore.save(
            context,
            EngineConfigStore.load(context).copy(tapeKindDefault = TapeKindPreference.Lecture),
        )
        assertEquals(TapeKindPreference.Lecture, EngineConfigStore.loadTapeKindDefault(context))
    }

    @Test
    fun tapeDiarizationToggleDefaultsOffAndPersists() {
        val context = FakeEngineConfigContext()
        assertFalse(EngineConfigStore.loadTapeDiarizationEnabled(context))
        EngineConfigStore.saveTapeDiarizationEnabled(context, true)
        assertTrue(EngineConfigStore.loadTapeDiarizationEnabled(context))
        assertTrue(EngineConfigStore.load(context).tapeDiarizationEnabled)
        EngineConfigStore.save(
            context,
            EngineConfigStore.load(context).copy(tapeDiarizationEnabled = false),
        )
        assertFalse(EngineConfigStore.loadTapeDiarizationEnabled(context))
    }

    @Test
    fun inferenceEnginePersistsRoundTripAndFallsBack() {
        val context = FakeEngineConfigContext()
        // Unwritten store loads the stable default.
        assertEquals(InferenceEngine.LLAMA_STABLE, EngineConfigStore.load(context).engine)
        // Experimental persists and survives a reload.
        EngineConfigStore.save(
            context,
            EngineConfigStore.load(context).copy(
                engine = InferenceEngine.LITERT_EXPERIMENTAL,
            ),
        )
        assertEquals(
            InferenceEngine.LITERT_EXPERIMENTAL,
            EngineConfigStore.load(context).engine,
        )
        // Unknown/absent storage values parse back to the stable
        // default — never a silent engine switch.
        assertEquals(InferenceEngine.LLAMA_STABLE, InferenceEngine.fromStorageKey(null))
        assertEquals(InferenceEngine.LLAMA_STABLE, InferenceEngine.fromStorageKey("??"))
        assertEquals(
            InferenceEngine.LITERT_EXPERIMENTAL,
            InferenceEngine.fromStorageKey("litert_experimental"),
        )
        assertEquals(
            InferenceEngine.CUSTOM_ENDPOINT,
            InferenceEngine.fromStorageKey("custom_endpoint"),
        )
        EngineConfigStore.save(
            context,
            EngineConfigStore.load(context).copy(
                engine = InferenceEngine.CUSTOM_ENDPOINT,
            ),
        )
        assertEquals(
            InferenceEngine.CUSTOM_ENDPOINT,
            EngineConfigStore.load(context).engine,
        )
        // The one-tap fallback switch keeps every other value.
        EngineConfigStore.save(
            context,
            EngineConfigStore.load(context)
                .copy(temperature = 0.6f),
        )
        val fallback = EngineConfigStore.fallbackToStableEngine(context)
        assertEquals(InferenceEngine.LLAMA_STABLE, fallback.engine)
        assertEquals(0.6f, fallback.temperature)
        assertEquals(InferenceEngine.LLAMA_STABLE, EngineConfigStore.load(context).engine)
    }

    @Test
    fun presetsAndStorageAreScopedPerEngine() {
        val modelsDir = java.io.File("/data/data/dev.essencia.mobile/files/models")
        // llama.cpp lists stay exactly the GGUF packs + customs.
        assertEquals(
            listOf("lite", "standard", "custom"),
            availablePresetsForEngine(InferenceEngine.LLAMA_STABLE),
        )
        // Experimental lists the built-in bundle (no imports scanned
        // when no models dir is handed in).
        assertEquals(
            listOf(LiteRtPreset.ID),
            availablePresetsForEngine(InferenceEngine.LITERT_EXPERIMENTAL),
        )
        assertEquals("gemma4-e2b-experimental", LiteRtPreset.ID)
        // Storage isolation: packs stay in models/, the LiteRT-LM
        // bundle lives in models/litert/ and never collides.
        assertEquals(modelsDir, storageDirForEngine(modelsDir, InferenceEngine.LLAMA_STABLE))
        val litertDir = storageDirForEngine(modelsDir, InferenceEngine.LITERT_EXPERIMENTAL)
        assertEquals(java.io.File(modelsDir, "litert"), litertDir)
        assertEquals(
            java.io.File(modelsDir, "litert/gemma-4-E2B-it.litertlm"),
            LiteRtPreset.modelFile(modelsDir),
        )
        assertEquals("gemma-4-E2B-it.litertlm", LiteRtPreset.FILE_NAME)
        assertEquals(2_481_831_936L, LiteRtPreset.SIZE_BYTES)
        assertEquals(
            "3bbd6af6e175fec302cf1a0ebbbf13a0dd15a446215e20abec980042d9f27415",
            LiteRtPreset.SHA256,
        )
    }

    // -- Custom .litertlm import (2026-12-20) -----------------------------

    @Test
    fun litertSuffixValidationRejectsForeignFiles() {
        assertTrue(LiteRtImport.isLitertFile("qwen3-0.8b.litertlm"))
        assertTrue(LiteRtImport.isLitertFile("MY-MODEL.LITERTLM"))
        assertFalse(LiteRtImport.isLitertFile("model.gguf"))
        assertFalse(LiteRtImport.isLitertFile("model.bin"))
        assertFalse(LiteRtImport.isLitertFile("model.litertlm.part"))
        assertFalse(LiteRtImport.isLitertFile("model.litertLMx"))
        assertFalse(LiteRtImport.isLitertFile("litertlm"))
    }

    @Test
    fun activePresetIdSanitizingNeverEscapesTheLitertDir() {
        assertEquals(LiteRtPreset.ID, LiteRtImport.sanitizeActivePresetId(null))
        assertEquals(LiteRtPreset.ID, LiteRtImport.sanitizeActivePresetId(""))
        assertEquals(LiteRtPreset.ID, LiteRtImport.sanitizeActivePresetId("garbage"))
        assertEquals(LiteRtPreset.ID, LiteRtImport.sanitizeActivePresetId("model.gguf"))
        // Path separators and traversal are rejected outright.
        assertEquals(LiteRtPreset.ID, LiteRtImport.sanitizeActivePresetId("../evil.litertlm"))
        assertEquals(LiteRtPreset.ID, LiteRtImport.sanitizeActivePresetId("/data/x.litertlm"))
        assertEquals("qwen3.litertlm", LiteRtImport.sanitizeActivePresetId("qwen3.litertlm"))
        assertEquals(LiteRtPreset.ID, LiteRtImport.sanitizeActivePresetId(LiteRtPreset.ID))
    }

    @Test
    fun directoryScanIgnoresPartFilesAndTheBuiltInBundle() = withTempModelsDir { modelsDir ->
        val litertDir = LiteRtPreset.storageDir(modelsDir)
        litertDir.mkdirs()
        java.io.File(litertDir, "sideload-a.litertlm").writeText("a")
        java.io.File(litertDir, "sideload-b.litertlm").writeText("bb")
        java.io.File(litertDir, "gemma-4-E2B-it.litertlm").writeText("builtin")
        java.io.File(litertDir, "half-done.litertlm.part").writeText("partial")
        java.io.File(litertDir, "notes.txt").writeText("ignored")
        val scanned = LiteRtImport.scanImported(modelsDir)
        assertEquals(
            listOf("sideload-a.litertlm", "sideload-b.litertlm"),
            scanned.map { it.fileName },
        )
        assertEquals(listOf("sideload-a", "sideload-b"), scanned.map { it.displayName })
        assertEquals(1L, scanned[0].sizeBytes)
        assertEquals(2L, scanned[1].sizeBytes)
        assertEquals(scanned.map { it.fileName }, scanned.map { it.id })
        // A missing directory scans to an empty list, never throws.
        assertTrue(
            LiteRtImport.scanImported(java.io.File("/nonexistent/models-dir")).isEmpty(),
        )
    }

    @Test
    fun importCopyTargetsDeduplicateWithoutOverwriting() = withTempModelsDir { modelsDir ->
        val litertDir = LiteRtPreset.storageDir(modelsDir)
        litertDir.mkdirs()
        // First copy takes the sanitized base name…
        val first = LiteRtImport.uniqueImportFile(modelsDir, "My Model.litertlm")
        assertEquals("My_Model.litertlm", first.name)
        first.writeText("a")
        // …a second import of the same name never overwrites: -2.
        val second = LiteRtImport.uniqueImportFile(modelsDir, "My Model.litertlm")
        assertEquals("My_Model-2.litertlm", second.name)
        // The built-in bundle name is never a copy target either.
        java.io.File(litertDir, LiteRtPreset.FILE_NAME).writeText("builtin")
        val builtinClash = LiteRtImport.uniqueImportFile(
            modelsDir,
            LiteRtPreset.FILE_NAME,
        )
        assertEquals("gemma-4-E2B-it-2.litertlm", builtinClash.name)
    }

    @Test
    fun activeModelFileSwitchesBetweenBuiltInAndImported() = withTempModelsDir { modelsDir ->
        val litertDir = LiteRtPreset.storageDir(modelsDir)
        litertDir.mkdirs()
        val imported = java.io.File(litertDir, "qwen3.litertlm")
        imported.writeText("bundle")
        // Nothing installed at all: honest null (not downloaded).
        assertNull(LiteRtImport.activeModelFile(modelsDir, LiteRtPreset.ID))
        assertNull(LiteRtImport.activeModelFile(modelsDir, null))
        // Selecting the imported file routes the driver at it…
        assertEquals(
            imported.absolutePath,
            LiteRtImport.activeModelFile(modelsDir, "qwen3.litertlm")?.absolutePath,
        )
        // …while the built-in selection never resolves to the import
        // (the built-in bundle is absent here at its pinned size).
        assertNull(LiteRtImport.activeModelFile(modelsDir, LiteRtPreset.ID))
        // A selection pointing at a file that vanished falls back to
        // the built-in check (null here) — never a dangling path.
        assertNull(LiteRtImport.activeModelFile(modelsDir, "gone.litertlm"))
    }

    @Test
    fun removalNeverTouchesTheBuiltInBundle() = withTempModelsDir { modelsDir ->
        val litertDir = LiteRtPreset.storageDir(modelsDir)
        litertDir.mkdirs()
        val imported = java.io.File(litertDir, "qwen3.litertlm")
        imported.writeText("bundle")
        val builtin = java.io.File(litertDir, LiteRtPreset.FILE_NAME)
        builtin.writeText("builtin")
        // Foreign suffixes and the built-in file name are refused.
        assertFalse(LiteRtImport.removeImportedFile(modelsDir, "notes.txt"))
        assertFalse(LiteRtImport.removeImportedFile(modelsDir, LiteRtPreset.FILE_NAME))
        assertTrue(builtin.isFile)
        // The imported bundle is removed for real.
        assertTrue(LiteRtImport.removeImportedFile(modelsDir, "qwen3.litertlm"))
        assertFalse(imported.exists())
        assertFalse(LiteRtImport.removeImportedFile(modelsDir, "qwen3.litertlm"))
    }

    @Test
    fun activeLiteRtSelectionPersistsAndSanitizes() {
        val context = FakeEngineConfigContext()
        // Unwritten store: built-in Gemma 4 E2B is the active preset.
        assertEquals(
            LiteRtPreset.ID,
            EngineConfigStore.load(context).activeLiteRtPresetId,
        )
        // An imported selection persists and survives a reload.
        EngineConfigStore.save(
            context,
            EngineConfigStore.load(context).copy(
                activeLiteRtPresetId = "qwen3.litertlm",
            ),
        )
        assertEquals(
            "qwen3.litertlm",
            EngineConfigStore.load(context).activeLiteRtPresetId,
        )
        // Garbage stored out-of-band sanitizes back to the built-in
        // preset — never a silent switch to a foreign path.
        val prefs = context.getSharedPreferences(
            "essencia_engine_config",
            Context.MODE_PRIVATE,
        )
        prefs.edit().putString("active_litert_preset", "../../evil").commit()
        assertEquals(
            LiteRtPreset.ID,
            EngineConfigStore.load(context).activeLiteRtPresetId,
        )
        // Removing the active imported file reverts the selection.
        EngineConfigStore.save(
            context,
            EngineConfigStore.load(context).copy(
                activeLiteRtPresetId = "qwen3.litertlm",
            ),
        )
        val modelsDir = java.io.File("/data/data/dev.essencia.mobile/files/models")
        val removed = EngineConfigStore.removeImportedLiteRt(context, modelsDir, "qwen3.litertlm")
        // The file is absent in this fake dir, so nothing was removed…
        assertFalse(removed)
        // …and the selection is untouched; only a real removal reverts.
        assertEquals(
            "qwen3.litertlm",
            EngineConfigStore.load(context).activeLiteRtPresetId,
        )
    }

    @Test
    fun importedPresetsJoinTheExperimentalList() = withTempModelsDir { modelsDir ->
        val litertDir = LiteRtPreset.storageDir(modelsDir)
        litertDir.mkdirs()
        java.io.File(litertDir, "sideload-a.litertlm").writeText("a")
        assertEquals(
            listOf(LiteRtPreset.ID, "sideload-a.litertlm"),
            availablePresetsForEngine(InferenceEngine.LITERT_EXPERIMENTAL, modelsDir),
        )
    }

    // -- Deterministic engine routing (2026-12-20) -------------------------

    @Test
    fun engineRoutingIsDeterministicByExtension() {
        // GGUF packs and whisper bins stay on llama.cpp (Stable)…
        assertEquals(
            InferenceEngine.LLAMA_STABLE,
            engineForModelFile("Qwen3.5-0.8B-Q6_K.gguf"),
        )
        assertEquals(InferenceEngine.LLAMA_STABLE, engineForModelFile("mmproj-F16.gguf"))
        assertEquals(InferenceEngine.LLAMA_STABLE, engineForModelFile("ggml-base-q5_1.bin"))
        // …while .litertlm bundles (built-in Gemma 4 E2B and imports)
        // route to LiteRT-LM (Experimental) — no manual flag involved.
        assertEquals(
            InferenceEngine.LITERT_EXPERIMENTAL,
            engineForModelFile(LiteRtPreset.FILE_NAME),
        )
        assertEquals(InferenceEngine.LITERT_EXPERIMENTAL, engineForModelFile("my-model.litertlm"))
        assertEquals(
            InferenceEngine.LITERT_EXPERIMENTAL,
            engineForModelFile("MY-MODEL.LITERTLM"),
        )
        // Unknown names stay on the stable default (never a silent
        // experimental switch).
        assertEquals(InferenceEngine.LLAMA_STABLE, engineForModelFile("notes.txt"))
    }

    @Test
    fun routingPersistsEngineAndLitertSelection() {
        val context = FakeEngineConfigContext()
        // A .gguf selection routes to Stable; the LiteRT selection is
        // untouched (it is ignored under llama.cpp).
        EngineConfigStore.routeEngineForModelFile(context, "big.gguf")
        val stable = EngineConfigStore.load(context)
        assertEquals(InferenceEngine.LLAMA_STABLE, stable.engine)
        assertEquals(LiteRtPreset.ID, stable.activeLiteRtPresetId)
        // A .litertlm selection routes to Experimental and points the
        // active bundle at the imported file.
        EngineConfigStore.routeEngineForModelFile(context, "qwen3.litertlm")
        val litert = EngineConfigStore.load(context)
        assertEquals(InferenceEngine.LITERT_EXPERIMENTAL, litert.engine)
        assertEquals("qwen3.litertlm", litert.activeLiteRtPresetId)
        // The built-in bundle routes to the built-in selection.
        EngineConfigStore.routeEngineForModelFile(context, LiteRtPreset.FILE_NAME)
        val builtin = EngineConfigStore.load(context)
        assertEquals(InferenceEngine.LITERT_EXPERIMENTAL, builtin.engine)
        assertEquals(LiteRtPreset.ID, builtin.activeLiteRtPresetId)
    }

    @Test
    fun cleanupDeletesOnlyPartsAndUnreferencedCustomFiles() = withTempModelsDir { modelsDir ->
        val customDir = java.io.File(modelsDir, "custom").apply { mkdirs() }
        val litertDir = LiteRtPreset.storageDir(modelsDir).apply { mkdirs() }
        // Junk: .part temp files at every level…
        java.io.File(modelsDir, "half.gguf.part").writeText("p")
        java.io.File(customDir, "old.bin.part").writeText("p")
        java.io.File(litertDir, "stale.litertlm.part").writeText("p")
        // …an unreferenced custom file…
        java.io.File(customDir, "unused.gguf").writeText("u")
        // …and an unreferenced sideloaded bundle.
        java.io.File(litertDir, "sideload.litertlm").writeText("s")
        // Protected: the built-in bundle, the active LiteRT selection,
        // a referenced custom file, and a built-in pack file in the
        // models root (never a cleanup candidate by construction).
        val builtin = java.io.File(litertDir, LiteRtPreset.FILE_NAME)
        builtin.writeText("b")
        val activeImport = java.io.File(litertDir, "active.litertlm")
        activeImport.writeText("a")
        val referenced = java.io.File(customDir, "used.gguf")
        referenced.writeText("r")
        val packFile = java.io.File(modelsDir, "Qwen3.5-0.8B-Q6_K.gguf")
        packFile.writeText("pack")

        val referencedNames = setOf("used.gguf", "active.litertlm", LiteRtPreset.FILE_NAME)
        val plan = UnusedModelFiles.planCleanup(modelsDir, referencedNames)
        val plannedNames = plan.map { it.name }.toSet()
        assertEquals(
            setOf(
                "half.gguf.part",
                "old.bin.part",
                "stale.litertlm.part",
                "unused.gguf",
                "sideload.litertlm",
            ),
            plannedNames,
        )
        // Nothing active/built-in/referenced is ever planned.
        assertFalse(plannedNames.contains(LiteRtPreset.FILE_NAME))
        assertFalse(plannedNames.contains("active.litertlm"))
        assertFalse(plannedNames.contains("used.gguf"))
        assertFalse(plannedNames.contains("Qwen3.5-0.8B-Q6_K.gguf"))
        // Applying removes exactly the planned files and spares the rest.
        val removed = UnusedModelFiles.applyCleanup(modelsDir, referencedNames)
        assertEquals(5, removed)
        assertTrue(builtin.isFile)
        assertTrue(activeImport.isFile)
        assertTrue(referenced.isFile)
        assertTrue(packFile.isFile)
        assertFalse(java.io.File(customDir, "unused.gguf").exists())
        assertFalse(java.io.File(litertDir, "sideload.litertlm").exists())
        assertFalse(java.io.File(modelsDir, "half.gguf.part").exists())
    }

    @Test
    fun autoDiscardScreenshotsPersistsAndResets() {
        val context = FakeEngineConfigContext()
        // Unwritten store loads the default (on).
        assertTrue(EngineConfigStore.load(context).autoDiscardScreenshots)
        // Off persists and survives a reload.
        EngineConfigStore.save(
            context,
            EngineConfigStore.load(context).copy(autoDiscardScreenshots = false),
        )
        assertFalse(EngineConfigStore.load(context).autoDiscardScreenshots)
        // Back on, and reset restores the default.
        EngineConfigStore.save(
            context,
            EngineConfigStore.load(context).copy(autoDiscardScreenshots = true),
        )
        assertTrue(EngineConfigStore.load(context).autoDiscardScreenshots)
        EngineConfigStore.reset(context)
        assertTrue(EngineConfigStore.load(context).autoDiscardScreenshots)
    }

    @Test
    fun liteRtCaptureUseGpuDefaultsOffPersistsResetsAndSurvivesCorruption() {
        val context = FakeEngineConfigContext()
        assertFalse(EngineConfigStore.load(context).liteRtCaptureUseGpu)
        EngineConfigStore.save(
            context,
            EngineConfigStore.load(context).copy(liteRtCaptureUseGpu = true),
        )
        assertTrue(EngineConfigStore.load(context).liteRtCaptureUseGpu)
        EngineConfigStore.save(
            context,
            EngineConfigStore.load(context).copy(liteRtCaptureUseGpu = false),
        )
        assertFalse(EngineConfigStore.load(context).liteRtCaptureUseGpu)
        EngineConfigStore.save(
            context,
            EngineConfigStore.load(context).copy(liteRtCaptureUseGpu = true),
        )
        EngineConfigStore.reset(context)
        assertFalse(EngineConfigStore.load(context).liteRtCaptureUseGpu)

        // Wrong-typed stored value: a strict (real-Android-like)
        // SharedPreferences throws ClassCastException from getBoolean;
        // load() must fall back to false instead of crashing.
        val corrupt = FakeEngineConfigContext()
        corrupt.prefsForTest.edit().putString("litert_capture_use_gpu", "yes").commit()
        assertFalse(EngineConfigStore.load(corrupt).liteRtCaptureUseGpu)
        val strict = FakeEngineConfigContext(strictBooleans = true)
        strict.prefsForTest.edit().putString("litert_capture_use_gpu", "yes").commit()
        assertFalse(EngineConfigStore.load(strict).liteRtCaptureUseGpu)
    }

    @Test
    fun clampsAcceptOnlyOfferedOptions() {
        assertEquals(4096, EngineConfig.clampContextTokens(4096))
        assertEquals(8192, EngineConfig.clampContextTokens(8192))
        assertEquals(4096, EngineConfig.clampContextTokens(0))
        assertEquals(4096, EngineConfig.clampContextTokens(999_999))

        assertEquals(512, EngineConfig.clampMaxTokens(512))
        assertEquals(2048, EngineConfig.clampMaxTokens(2048))
        assertEquals(1024, EngineConfig.clampMaxTokens(-1))

        assertEquals(0.1f, EngineConfig.clampTemperature(0.1f))
        assertEquals(0.3f, EngineConfig.clampTemperature(0.32f))
        assertEquals(0.6f, EngineConfig.clampTemperature(5f))
    }

    @Test
    fun reasoningIsOffForLiteAndRespectsToggleOtherwise() {
        assertEquals(false, EngineConfig.effectiveReasoning("lite", true))
        assertEquals(true, EngineConfig.effectiveReasoning("standard", true))
        assertEquals(false, EngineConfig.effectiveReasoning("standard", false))
        assertEquals(true, EngineConfig.effectiveReasoning(null, true))
    }

    @Test
    fun extraInstructionsSanitizedAndCapped() {
        assertEquals(
            "Keep titles short.\nSecond line",
            EngineConfig.sanitizeExtraInstructions(
                "  Keep titles short.\nSecond line  ",
            ),
        )
        val cleaned = EngineConfig.sanitizeExtraInstructions(
            "a\u0007b\tc",
        )
        assertEquals("ab\tc", cleaned)
        val long = EngineConfig.sanitizeExtraInstructions("x".repeat(900))
        assertTrue(long.length == EngineConfig.MAX_EXTRA_INSTRUCTIONS_CHARS)
    }

    @Test
    fun draftKeepsWhitespaceWhileTyping() {
        // Field-reported 2026-12-15: the editor ran the trimmed
        // save-path sanitizer on every keystroke, so trailing
        // spaces and paragraph breaks vanished as fast as they
        // were typed. The draft must keep them verbatim…
        assertEquals(
            "Keep titles short.\n\n  ",
            EngineConfig.sanitizeExtraInstructionsDraft(
                "Keep titles short.\n\n  ",
            ),
        )
        assertEquals(" a b ", EngineConfig.sanitizeExtraInstructionsDraft(" a b "))
        // …while sharing the control-char filter and the cap.
        assertEquals("ab\tc", EngineConfig.sanitizeExtraInstructionsDraft("a\u0007b\tc"))
        val long = EngineConfig.sanitizeExtraInstructionsDraft("x".repeat(900))
        assertEquals(EngineConfig.MAX_EXTRA_INSTRUCTIONS_CHARS, long.length)
        // And the persisted path still trims what the draft kept.
        assertEquals(
            "Keep titles short.",
            EngineConfig.sanitizeExtraInstructions(
                EngineConfig.sanitizeExtraInstructionsDraft("Keep titles short.  "),
            ),
        )
    }
}

/** Runs [block] against a fresh JVM temp directory standing in for
 *  the models root, then removes it — disk-backed scan/copy/removal
 *  tests without touching the device storage layout. */
private fun withTempModelsDir(block: (java.io.File) -> Unit) {
    val dir = java.nio.file.Files.createTempDirectory("litert-import-test").toFile()
    try {
        block(dir)
    } finally {
        dir.deleteRecursively()
    }
}

/** JVM-safe Context: in-memory SharedPreferences only. */
private class FakeEngineConfigContext(strictBooleans: Boolean = false) : ContextWrapper(null) {
    private val prefs = EngineConfigTestPrefs(strictBooleans)
    val prefsForTest: SharedPreferences get() = prefs

    override fun getApplicationContext(): Context = this
    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = prefs
}

/** Minimal in-memory [SharedPreferences] — same strict-fake pattern
 *  as ModelsControllerTest (no Robolectric in this suite); uniquely
 *  named so it never collides with that file's private fake. */
private class EngineConfigTestPrefs(
    private val strictBooleans: Boolean = false,
) : SharedPreferences {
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

    override fun getBoolean(key: String, defValue: Boolean): Boolean {
        val stored = values[key]
        if (strictBooleans && stored != null && stored !is Boolean) {
            throw ClassCastException("${stored.javaClass.name} cannot be cast to Boolean")
        }
        return stored as? Boolean ?: defValue
    }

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
