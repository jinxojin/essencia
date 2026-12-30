package dev.essencia.mobile.models

import android.content.Context
import java.util.UUID

/** A user-imported custom model file (ADR-0008 §4). */
data class CustomModel(
    val displayName: String,
    /** File name under `filesDir/models/custom/` (sanitized at import). */
    val fileName: String,
    val kind: CustomModelKind,
    val sizeBytes: Long,
)

/**
 * A user-named model preset (ADR-0081): one model pick per task.
 * Refs reuse the existing encoding — `custom:<fileName>` for an
 * imported file, a catalog model id for a downloaded pack model,
 * or null for "not set". Prompts/pipeline are identical for every
 * model; a preset stores file picks only.
 */
data class ModelPreset(
    val id: String,
    val name: String,
    val textRef: String?,
    val speechRef: String?,
    val visionRef: String?,
) {
    fun refFor(task: ModelTask): String? = when (task) {
        ModelTask.TEXT -> textRef
        ModelTask.SPEECH -> speechRef
        ModelTask.VISION -> visionRef
        // Presets carry no embedding slot (ADR-0109 phase 3): the
        // embedding model is a standalone opt-in download, never a
        // preset selection.
        ModelTask.EMBEDDING -> null
        ModelTask.DIARIZATION -> null
    }

    fun withRef(task: ModelTask, ref: String?): ModelPreset = when (task) {
        ModelTask.TEXT -> copy(textRef = ref)
        ModelTask.SPEECH -> copy(speechRef = ref)
        ModelTask.VISION -> copy(visionRef = ref)
        // Unreachable from production callers (they only write a ref
        // that [refFor] reported non-null); honest failure beats a
        // silently dropped write.
        ModelTask.EMBEDDING ->
            throw IllegalArgumentException("presets have no embedding slot")
        ModelTask.DIARIZATION ->
            throw IllegalArgumentException("presets have no diarization slot")
    }
}

/**
 * Model selection registry (ADR-0008 §3/§4, ADR-0081): the active
 * configuration — a builtin pack (`pack:<id>`) or a user preset
 * (`preset:<id>`) — plus builtin-pack selection, named presets,
 * per-config calibration, and the custom-import list. Plain
 * SharedPreferences — model *files* are not secrets; the prefs
 * file is still inside the backup-excluded data.
 *
 * One-time migration (ADR-0081): pre-preset per-task overrides are
 * synthesized into a "My models" preset (slots = override ?: the
 * selected pack's model) and made active; legacy bench values move
 * to the then-active config's per-config keys. All local to prefs.
 */
class ModelRegistry(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val appFilesDir = context.filesDir

    init {
        migrateIfNeeded()
        retireCatalogFiles()
    }

    /**
     * Deletes pack files retired from [ModelCatalog] (currently the
     * Lite Q4_K_M text model, replaced by Q6_K in catalog v3).
     * Pack files live in [modelsDir] root and resolve only through
     * the catalog, so a retired name is unreachable by construction;
     * custom imports live under custom/ and are never touched.
     * Unlink is a metadata operation — safe on the constructing
     * thread at registry creation.
     */
    private fun retireCatalogFiles() {
        for (name in RETIRED_PACK_FILES) {
            val file = java.io.File(modelsDir(), name)
            if (file.isFile) file.delete()
        }
    }

    fun modelsDir(): java.io.File = java.io.File(appFilesDir, "models")

    fun customDir(): java.io.File = java.io.File(modelsDir(), "custom")

    // -- Speaker diarization models (ADR-0112, standalone opt-in) --------

    fun diarizationSegmentationFile(): java.io.File =
        java.io.File(modelsDir(), ModelCatalog.DIARIZATION_SEGMENTATION_MODEL.fileName)

    fun diarizationEmbeddingFile(): java.io.File =
        java.io.File(modelsDir(), ModelCatalog.DIARIZATION_EMBEDDING_MODEL.fileName)

    fun speakerCustomDir(): java.io.File = java.io.File(modelsDir(), "speaker-custom")

    /** Built-in speaker catalog files at their exact pinned sizes. */
    fun builtinSpeakerModelsInstalled(): Boolean =
        ModelCatalog.DIARIZATION_MODELS.all { model ->
            ModelsDiskProbe.isInstalled(model, modelsDir())
        }

    /** Legacy built-in-only check kept for existing callers/tests. */
    fun diarizationModelsInstalled(): Boolean = builtinSpeakerModelsInstalled()

    /** Active speaker model source (`BuiltIn` default, `Custom` when the
     *  user imported or selected custom ONNX slots). */
    var speakerModelMode: SpeakerModelMode
        get() = SpeakerModelMode.fromStorageKey(prefs.getString(KEY_SPEAKER_MODE, null))
        set(value) {
            prefs.edit().putString(KEY_SPEAKER_MODE, value.storageKey).commit()
        }

    fun customSpeakerModel(slot: SpeakerModelSlot): CustomSpeakerModel? {
        val prefix = speakerCustomPrefix(slot)
        val original = prefs.getString(prefix + "_original", null)?.takeIf { it.isNotBlank() }
            ?: return null
        val stored = prefs.getString(prefix + "_stored", null)?.takeIf { it.isNotBlank() }
            ?: return null
        val size = prefs.getLong(prefix + "_size", -1L)
        if (size <= 0L) return null
        return CustomSpeakerModel(
            originalFileName = original,
            storedFileName = stored,
            sizeBytes = size,
        )
    }

    fun saveCustomSpeakerModel(slot: SpeakerModelSlot, model: CustomSpeakerModel) {
        val prefix = speakerCustomPrefix(slot)
        prefs.edit()
            .putString(prefix + "_original", model.originalFileName)
            .putString(prefix + "_stored", model.storedFileName)
            .putLong(prefix + "_size", model.sizeBytes)
            .commit()
    }

    fun clearCustomSpeakerModel(slot: SpeakerModelSlot) {
        val prefix = speakerCustomPrefix(slot)
        prefs.edit()
            .remove(prefix + "_original")
            .remove(prefix + "_stored")
            .remove(prefix + "_size")
            .commit()
    }

    /** On-disk custom file for [slot], or null when metadata is absent,
     *  the stored name is unsafe, or the copied file is missing/empty. */
    fun customSpeakerFile(slot: SpeakerModelSlot): java.io.File? {
        val model = customSpeakerModel(slot) ?: return null
        val stored = model.storedFileName
        if (stored.isEmpty() || stored != java.io.File(stored).name) return null
        val file = java.io.File(speakerCustomDir(), stored)
        if (!file.isFile || file.length() <= 0L) return null
        return file
    }

    /** Unique copy target under `models/speaker-custom/`; never overwrites
     *  an existing import or the other slot's file. */
    fun uniqueSpeakerImportFile(displayName: String): java.io.File {
        val safe = ModelImport.safeFileName(displayName)
        val base = if (safe.endsWith(".onnx", ignoreCase = true)) {
            safe.dropLast(".onnx".length)
        } else {
            safe
        }.ifEmpty { "speaker" }
        val dir = speakerCustomDir().apply { mkdirs() }
        var candidate = java.io.File(dir, "$base.onnx")
        var counter = 2
        while (candidate.exists()) {
            candidate = java.io.File(dir, "$base-$counter.onnx")
            counter++
        }
        return candidate
    }

    /**
     * Single source of truth for active speaker model files. `BuiltIn` needs
     * both catalog files at their pinned sizes. `Custom` uses each imported
     * custom `.onnx` when its copied file is present, falling back per slot
     * to the installed built-in file.
     */
    fun resolveSpeakerModelPaths(): SpeakerModelPaths? {
        val builtinSeg = diarizationSegmentationFile().takeIf {
            ModelsDiskProbe.isInstalled(ModelCatalog.DIARIZATION_SEGMENTATION_MODEL, modelsDir())
        }
        val builtinEmb = diarizationEmbeddingFile().takeIf {
            ModelsDiskProbe.isInstalled(ModelCatalog.DIARIZATION_EMBEDDING_MODEL, modelsDir())
        }
        if (speakerModelMode == SpeakerModelMode.BuiltIn) {
            if (builtinSeg == null || builtinEmb == null) return null
            return SpeakerModelPaths(
                segmentationPath = builtinSeg.absolutePath,
                embeddingPath = builtinEmb.absolutePath,
            )
        }
        val seg = customSpeakerFile(SpeakerModelSlot.Segmentation) ?: builtinSeg ?: return null
        val emb = customSpeakerFile(SpeakerModelSlot.Embedding) ?: builtinEmb ?: return null
        return SpeakerModelPaths(
            segmentationPath = seg.absolutePath,
            embeddingPath = emb.absolutePath,
        )
    }

    fun speakerModelSnapshot(): SpeakerModelSnapshot {
        val builtinSeg = ModelsDiskProbe.isInstalled(
            ModelCatalog.DIARIZATION_SEGMENTATION_MODEL,
            modelsDir(),
        )
        val builtinEmb = ModelsDiskProbe.isInstalled(
            ModelCatalog.DIARIZATION_EMBEDDING_MODEL,
            modelsDir(),
        )
        return SpeakerModelSnapshot(
            mode = speakerModelMode,
            customSegmentation = customSpeakerModel(SpeakerModelSlot.Segmentation),
            customEmbedding = customSpeakerModel(SpeakerModelSlot.Embedding),
            customSegmentationPresent =
                customSpeakerFile(SpeakerModelSlot.Segmentation) != null,
            customEmbeddingPresent =
                customSpeakerFile(SpeakerModelSlot.Embedding) != null,
            builtinInstalled = builtinSeg && builtinEmb,
            resolved = resolveSpeakerModelPaths(),
        )
    }

    /** Deletes only the built-in catalog speaker files + `.part` files;
     *  custom imports under `speaker-custom/` stay untouched. */
    fun deleteDiarizationModels() {
        for (model in ModelCatalog.DIARIZATION_MODELS) {
            val file = java.io.File(modelsDir(), model.fileName)
            if (file.isFile) file.delete()
            val part = java.io.File(modelsDir(), model.fileName + ".part")
            if (part.isFile) part.delete()
        }
    }

    private fun speakerCustomPrefix(slot: SpeakerModelSlot): String =
        "speaker_custom_${slot.storageKey}"

    // -- Active configuration -------------------------------------------

    /** `pack:<id>` or `preset:<id>` — the single selection pointer. */
    val activeConfigKey: String
        get() = prefs.getString(KEY_ACTIVE_CONFIG, null)
            ?: "pack:${prefs.getString(KEY_PACK, ModelCatalog.PACKS.first().id) ?: "lite"}"

    /** Active semantic embedding ref (catalog id or `custom:<fileName>`).
     *  Defaults to [ModelCatalog.EMBEDDING_MODEL.id] so existing installs
     *  stay active (2026-12-23: the semantic slot is a standalone
     *  selection, never a preset slot). */
    var activeEmbeddingRef: String?
        get() = prefs.getString(KEY_ACTIVE_EMBEDDING, null)
            ?: ModelCatalog.EMBEDDING_MODEL.id
        set(value) {
            val editor = prefs.edit()
            if (value == null) editor.remove(KEY_ACTIVE_EMBEDDING)
            else editor.putString(KEY_ACTIVE_EMBEDDING, value)
            editor.commit()
        }

    /** Persists an explicit standalone speech ref (catalog id,
     *  `custom:<fileName>`, or `null` to turn speech off). Setting
     *  [KEY_ACTIVE_SPEECH_EXPLICIT] keeps an explicit `null` from
     *  falling back to the active pack's Whisper model. */
    fun setActiveSpeechRef(ref: String?) {
        val editor = prefs.edit()
            .putBoolean(KEY_ACTIVE_SPEECH_EXPLICIT, true)
        if (ref == null) editor.remove(KEY_ACTIVE_SPEECH)
        else editor.putString(KEY_ACTIVE_SPEECH, ref)
        editor.commit()
    }

    /**
     * Builtin pack currently governing the active text model, or null
     * when a preset/custom selection has no catalog pack. Presets
     * resolve through their text ref so the Lite-only reasoning gate
     * still applies when a preset uses the Lite model.
     */
    val activePackId: String?
        get() {
            val config = activeConfigKey
            if (config.startsWith("pack:")) {
                return (ModelCatalog.packById(config.removePrefix("pack:"))
                    ?: ModelCatalog.PACKS.first()).id
            }
            return catalogPackIdForRef(slotRef(ModelTask.TEXT))
        }

    fun activatePack(packId: String) {
        // selectedPackId's setter keeps the active pointer in sync.
        selectedPackId = packId
    }

    fun activatePreset(presetId: String) {
        if (presetById(presetId) == null) return
        prefs.edit().putString(KEY_ACTIVE_CONFIG, "preset:$presetId").commit()
    }

    fun isPackActive(packId: String): Boolean = activeConfigKey == "pack:$packId"

    /** Reasoning is always disabled for the Lite (0.8B) pack. */
    fun isReasoningAllowed(): Boolean = activePackId != "lite"

    /** Last builtin pack chosen (fallback when a preset is deleted). */
    var selectedPackId: String
        get() = prefs.getString(KEY_PACK, ModelCatalog.PACKS.first().id) ?: "lite"
        set(value) {
            prefs.edit()
                .putString(KEY_PACK, value)
                .putString(KEY_ACTIVE_CONFIG, "pack:$value")
                .commit()
        }

    // -- Presets ---------------------------------------------------------

    fun presets(): List<ModelPreset> =
        deserializePresets(prefs.getString(KEY_PRESETS, null))

    fun presetById(id: String): ModelPreset? = presets().firstOrNull { it.id == id }

    fun addPreset(preset: ModelPreset) {
        val clean = validatedPreset(preset, excludeId = null)
        savePresets(presets() + clean)
    }

    fun updatePreset(preset: ModelPreset) {
        val clean = validatedPreset(preset, excludeId = preset.id)
        val updated = presets().map { if (it.id == preset.id) clean else it }
        if (updated.none { it.id == preset.id }) {
            throw IllegalArgumentException("Preset no longer exists.")
        }
        savePresets(updated)
    }

    private fun savePresets(list: List<ModelPreset>) {
        prefs.edit().putString(KEY_PRESETS, serializePresets(list)).commit()
    }

    /**
     * Sanitizes the name and validates slot refs (custom refs must
     * name a registered import; catalog refs must exist). Throws
     * IllegalArgumentException with a user-facing message.
     */
    private fun validatedPreset(preset: ModelPreset, excludeId: String?): ModelPreset {
        val name = sanitizePresetName(preset.name)
        presetNameError(name, presets(), excludeId)?.let {
            throw IllegalArgumentException(it)
        }
        for (task in ModelTask.entries) {
            val ref = preset.refFor(task) ?: continue
            val known = if (ref.startsWith("custom:")) {
                val fileName = ref.removePrefix("custom:")
                customs().any { it.fileName == fileName }
            } else {
                ModelCatalog.modelById(ref) != null
            }
            if (!known) {
                throw IllegalArgumentException("Unknown model for ${task.name.lowercase()}.")
            }
        }
        // Pairing guard (2026-12-15): catalog text/vision must come
        // from the same pack — a mismatched projector fails to load
        // in mtmd and vision silently degrades to text-only.
        presetPairingError(preset.textRef, preset.visionRef)?.let {
            throw IllegalArgumentException(it)
        }
        return preset.copy(name = name)
    }

    // -- Resolution ------------------------------------------------------

    /** The configured ref for [task] under the active config, if any. */
    fun slotRef(task: ModelTask): String? {
        // The semantic slot is standalone (ADR-0109, extended
        // 2026-12-23): it resolves the active embedding ref before any
        // preset/pack lookup, so catalog E5 and custom GGUF imports
        // resolve through the same path.
        if (task == ModelTask.EMBEDDING) return activeEmbeddingRef
        if (task == ModelTask.DIARIZATION) return null
        // Standalone speech choice (including explicit null when the
        // last speech model is deleted) wins over preset/pack lookup
        // while keeping backwards compatibility when unset.
        if (task == ModelTask.SPEECH &&
            prefs.getBoolean(KEY_ACTIVE_SPEECH_EXPLICIT, false)
        ) {
            return prefs.getString(KEY_ACTIVE_SPEECH, null)
        }
        val config = activeConfigKey
        return if (config.startsWith("preset:")) {
            presetById(config.removePrefix("preset:"))?.refFor(task)
        } else {
            val pack = ModelCatalog.packById(config.removePrefix("pack:"))
                ?: ModelCatalog.PACKS.first()
            pack.forTask(task)?.id
        }
    }

    /**
     * Absolute path of the installed model file selected for [task]
     * under the active config, or null when the slot is unset or
     * its file is missing (pack files must match the catalog size;
     * the downloader verifies SHA-256 before rename, so size is a
     * cheap integrity re-check). Missing files never silently
     * substitute another model (ADR-0081).
     */
    fun resolvedModelPath(task: ModelTask): String? {
        val ref = slotRef(task) ?: return null
        if (ref.startsWith("custom:")) {
            val file = java.io.File(customDir(), ref.removePrefix("custom:"))
            return if (file.isFile) file.absolutePath else null
        }
        val model = ModelCatalog.modelById(ref) ?: return null
        val file = java.io.File(modelsDir(), model.fileName)
        return if (file.isFile && file.length() == model.sizeBytes) {
            file.absolutePath
        } else {
            null
        }
    }

    /** Human name of the configured model for [task], or null if unset. */
    fun resolvedModelName(task: ModelTask): String? {
        val ref = slotRef(task) ?: return null
        return if (ref.startsWith("custom:")) {
            val fileName = ref.removePrefix("custom:")
            customs().firstOrNull { it.fileName == fileName }?.displayName ?: ref
        } else {
            ModelCatalog.modelById(ref)?.displayName ?: ref
        }
    }

    /** True when a model is configured for [task] but its file is absent. */
    fun isSlotMissing(task: ModelTask): Boolean =
        slotRef(task) != null && resolvedModelPath(task) == null

    // -- Customs -----------------------------------------------------------

    fun customs(): List<CustomModel> {
        val loaded = deserializeCustoms(prefs.getString(KEY_CUSTOMS, null))
        // One-time kind upgrade (2026-12-15): pre-probe GGUF imports
        // serve both slots; re-classify from the file header when
        // present and persist, so pickers stop offering text files
        // as projectors. Probe failures keep the legacy kind.
        if (loaded.any { it.kind == CustomModelKind.GGUF }) {
            val upgraded = loaded.map { custom ->
                if (custom.kind != CustomModelKind.GGUF) {
                    custom
                } else {
                    val probed = probeCustomKind(custom)
                    if (probed == CustomModelKind.GGUF) custom else custom.copy(kind = probed)
                }
            }
            if (upgraded != loaded) {
                prefs.edit().putString(KEY_CUSTOMS, serializeCustoms(upgraded)).commit()
                return upgraded
            }
        }
        return loaded
    }

    /** Reads the first 16 MiB of a custom file and classifies its GGUF kind. */
    private fun probeCustomKind(custom: CustomModel): CustomModelKind {
        val file = java.io.File(customDir(), custom.fileName)
        if (!file.isFile) return CustomModelKind.GGUF
        return try {
            val window = ByteArray(16 * 1024 * 1024)
            var offset = 0
            file.inputStream().use { stream ->
                while (offset < window.size) {
                    val read = stream.read(window, offset, window.size - offset)
                    if (read < 0) break
                    offset += read
                }
            }
            ModelImport.classifyGguf(window.copyOf(offset), custom.fileName)
        } catch (e: Exception) {
            CustomModelKind.GGUF
        }
    }

    fun addCustom(model: CustomModel) {
        val updated = customs().filter { it.fileName != model.fileName } + model
        prefs.edit().putString(KEY_CUSTOMS, serializeCustoms(updated)).commit()
    }

    fun removeCustom(fileName: String) {
        val updated = customs().filter { it.fileName != fileName }
        prefs.edit().putString(KEY_CUSTOMS, serializeCustoms(updated)).commit()
        // Clear any legacy task override pointing at the removed file.
        val editor = prefs.edit()
        for (key in listOf(KEY_OVERRIDE_TEXT, KEY_OVERRIDE_SPEECH, KEY_OVERRIDE_VISION)) {
            if (prefs.getString(key, null) == customRef(fileName)) {
                editor.remove(key)
            }
        }
        if (prefs.getBoolean(KEY_ACTIVE_SPEECH_EXPLICIT, false) &&
            prefs.getString(KEY_ACTIVE_SPEECH, null) == customRef(fileName)
        ) {
            editor.remove(KEY_ACTIVE_SPEECH)
        }
        editor.commit()
        // A deleted custom file that was the active semantic model
        // falls back to the built-in E5 (2026-12-23).
        if (activeEmbeddingRef == customRef(fileName)) {
            activeEmbeddingRef = ModelCatalog.EMBEDDING_MODEL.id
        }
        // Clear the slot in every preset that referenced the file.
        val ref = customRef(fileName)
        val current = presets()
        val cleared = current.map { preset ->
            var next = preset
            for (task in ModelTask.entries) {
                if (next.refFor(task) == ref) next = next.withRef(task, null)
            }
            next
        }
        if (cleared != current) savePresets(cleared)
    }

    /**
     * Legacy per-task override ref (pre-ADR-0081; migrated once at
     * construction, kept readable for the migration itself).
     */
    fun taskOverride(task: ModelTask): String? =
        overrideKey(task)?.let { prefs.getString(it, null) }

    // -- Calibration (per active config, ADR-0081) -------------------------

    private fun benchKey(base: String, config: String = activeConfigKey): String =
        "${base}_$config"

    /** Calibration summary for the active config, if run. */
    var benchSummary: String?
        get() = prefs.getString(benchKey(KEY_BENCH_SUMMARY), null)
        set(value) {
            val editor = prefs.edit()
            if (value == null) {
                editor.remove(benchKey(KEY_BENCH_SUMMARY))
            } else {
                editor.putString(benchKey(KEY_BENCH_SUMMARY), value)
            }
            editor.commit()
        }

    /** Winning backend label for the active config (`cpu`/`gpu`/`npu`), if any. */
    var benchBackend: String?
        get() = prefs.getString(benchKey(KEY_BENCH_BACKEND), null)
        set(value) {
            val editor = prefs.edit()
            if (value == null) {
                editor.remove(benchKey(KEY_BENCH_BACKEND))
            } else {
                editor.putString(benchKey(KEY_BENCH_BACKEND), value)
            }
            editor.commit()
        }

    /** Winning decode thread count for the active config (0 = unset/default). */
    var benchThreads: Int
        get() = prefs.getInt(benchKey(KEY_BENCH_THREADS), 0)
        set(value) {
            prefs.edit().putInt(benchKey(KEY_BENCH_THREADS), value).commit()
        }

    /** Winning prefill/batch thread count (0 = unset; falls back to [benchThreads]). */
    var benchThreadsBatch: Int
        get() = prefs.getInt(benchKey(KEY_BENCH_THREADS_BATCH), 0)
        set(value) {
            prefs.edit().putInt(benchKey(KEY_BENCH_THREADS_BATCH), value).commit()
        }

    // -- One-time migration from loose overrides (ADR-0081) ----------------

    private fun migrateIfNeeded() {
        if (prefs.getBoolean(KEY_MIGRATED_V1, false)) return
        val packId = prefs.getString(KEY_PACK, ModelCatalog.PACKS.first().id) ?: "lite"
        val overrides = ModelTask.entries.associateWith { taskOverride(it) }
        val preset = migratedPreset(overrides, packId)
        val active = if (preset != null) "preset:${preset.id}" else "pack:$packId"
        val editor = prefs.edit()
        if (preset != null) {
            val existing = deserializePresets(prefs.getString(KEY_PRESETS, null))
            editor.putString(KEY_PRESETS, serializePresets(existing + preset))
        }
        editor.putString(KEY_ACTIVE_CONFIG, active)
        // Move legacy (global) bench values onto the migrated config.
        for (base in listOf(KEY_BENCH_SUMMARY, KEY_BENCH_BACKEND)) {
            prefs.getString(base, null)?.let { editor.putString(benchKey(base, active), it) }
            editor.remove(base)
        }
        if (prefs.contains(KEY_BENCH_THREADS)) {
            editor.putInt(benchKey(KEY_BENCH_THREADS, active), prefs.getInt(KEY_BENCH_THREADS, 0))
            editor.remove(KEY_BENCH_THREADS)
        }
        for (key in listOf(KEY_OVERRIDE_TEXT, KEY_OVERRIDE_SPEECH, KEY_OVERRIDE_VISION)) {
            editor.remove(key)
        }
        editor.putBoolean(KEY_MIGRATED_V1, true)
        editor.commit()
    }

    companion object {
        /** Pack text files retired from the catalog (deleted from
         *  modelsDir root on init; see [retireCatalogFiles]). */
        private val RETIRED_PACK_FILES = listOf("Qwen3.5-0.8B-Q4_K_M.gguf")

        const val PREFS_NAME = "essencia_models"
        private const val KEY_BENCH_SUMMARY = "bench_summary"
        private const val KEY_BENCH_BACKEND = "bench_backend"
        private const val KEY_BENCH_THREADS = "bench_threads"
        private const val KEY_BENCH_THREADS_BATCH = "bench_threads_batch"
        private const val KEY_PACK = "pack_id"
        private const val KEY_CUSTOMS = "customs"
        private const val KEY_PRESETS = "presets"
        private const val KEY_ACTIVE_CONFIG = "active_config"
        private const val KEY_ACTIVE_EMBEDDING = "active_embedding_ref"
        private const val KEY_ACTIVE_SPEECH = "active_speech_ref"
        private const val KEY_ACTIVE_SPEECH_EXPLICIT = "active_speech_explicit"
        private const val KEY_MIGRATED_V1 = "migrated_presets_v1"
        private const val KEY_OVERRIDE_TEXT = "override_text"
        private const val KEY_OVERRIDE_SPEECH = "override_speech"
        private const val KEY_OVERRIDE_VISION = "override_vision"
        private const val KEY_SPEAKER_MODE = "speaker_model_mode"

        /** Name given to the preset synthesized from legacy overrides. */
        const val MIGRATED_PRESET_NAME = "My models"

        fun customRef(fileName: String): String = "custom:$fileName"

        /**
         * Effective prefill/batch thread count for the FFI request:
         * a stored [threadsBatch] of 0 (pre-split installs, never
         * benched with the split candidate) falls back to the decode
         * [threads] so the engine behaves exactly as before.
         */
        fun effectiveThreadsBatch(threads: Int, threadsBatch: Int): Int =
            if (threadsBatch > 0) threadsBatch else threads

        /**
         * Pack id of a catalog ref, or null for unset/custom/unknown
         * refs — the pairing key the slot picker greys mismatches
         * against (custom imports can't be verified as matching or
         * mismatching without probing GGUF metadata, so they stay
         * selectable under the picker's hint text).
         */
        fun catalogPackIdForRef(ref: String?): String? {
            if (ref == null || ref.startsWith("custom:")) return null
            return ModelCatalog.packIdForModel(ref)
        }

        /** User-facing error when catalog text+vision refs come from
         *  different packs, else null. Pure counterpart of the
         *  picker's disabled rows. */
        fun presetPairingError(textRef: String?, visionRef: String?): String? {
            val textPack = catalogPackIdForRef(textRef) ?: return null
            val visionPack = catalogPackIdForRef(visionRef) ?: return null
            return if (textPack != visionPack) {
                "The vision projector must match the text model's pack."
            } else {
                null
            }
        }

        fun overrideKey(task: ModelTask): String? = when (task) {
            ModelTask.TEXT -> KEY_OVERRIDE_TEXT
            ModelTask.SPEECH -> KEY_OVERRIDE_SPEECH
            ModelTask.VISION -> KEY_OVERRIDE_VISION
            // Legacy per-task overrides predate embeddings (ADR-0109);
            // the migration map simply carries no embedding override.
            ModelTask.EMBEDDING -> null
            ModelTask.DIARIZATION -> null
        }

        /** Trims, collapses line breaks/unit separators, caps length. */
        fun sanitizePresetName(raw: String): String = raw
            .replace('\u0001', ' ')
            .replace('\n', ' ')
            .replace('\r', ' ')
            .trim()
            .take(48)

        /** Validation error for [name] against [existing] presets, or null. */
        fun presetNameError(
            name: String,
            existing: List<ModelPreset>,
            excludeId: String?,
        ): String? = when {
            name.isBlank() -> "Give the preset a name."
            existing.any {
                it.id != excludeId && it.name.equals(name, ignoreCase = true)
            } -> "A preset with this name already exists."
            else -> null
        }

        /**
         * The preset synthesized from pre-ADR-0081 loose overrides:
         * each slot is the task override when set, else the selected
         * pack's catalog model for that task. Null when no override
         * was ever set (nothing to preserve).
         */
        fun migratedPreset(
            overrides: Map<ModelTask, String?>,
            packId: String,
        ): ModelPreset? {
            if (overrides.values.all { it == null }) return null
            val pack = ModelCatalog.packById(packId) ?: ModelCatalog.PACKS.first()
            fun slot(task: ModelTask): String? =
                overrides[task] ?: pack.forTask(task)?.id
            return ModelPreset(
                id = UUID.randomUUID().toString(),
                name = MIGRATED_PRESET_NAME,
                textRef = slot(ModelTask.TEXT),
                speechRef = slot(ModelTask.SPEECH),
                visionRef = slot(ModelTask.VISION),
            )
        }

        // Line-per-model, unit-separator fields (display names are
        // sanitized to [A-Za-z0-9._-] at import, so \u0001 cannot occur).
        private const val SEP = "\u0001"
        private const val LINE = "\n"

        fun serializeCustoms(models: List<CustomModel>): String = models.joinToString(LINE) { m ->
            listOf(m.displayName, m.fileName, m.kind.name, m.sizeBytes.toString()).joinToString(SEP)
        }

        fun deserializeCustoms(serialized: String?): List<CustomModel> {
            if (serialized.isNullOrBlank()) return emptyList()
            return serialized.split(LINE).mapNotNull { line ->
                val parts = line.split(SEP)
                if (parts.size != 4) return@mapNotNull null
                val kind = CustomModelKind.entries.firstOrNull { it.name == parts[2] } ?: return@mapNotNull null
                CustomModel(
                    displayName = parts[0],
                    fileName = parts[1],
                    kind = kind,
                    sizeBytes = parts[3].toLongOrNull() ?: 0L,
                )
            }
        }

        fun serializePresets(presets: List<ModelPreset>): String =
            presets.joinToString(LINE) { p ->
                listOf(
                    p.id,
                    p.name,
                    p.textRef.orEmpty(),
                    p.speechRef.orEmpty(),
                    p.visionRef.orEmpty(),
                ).joinToString(SEP)
            }

        fun deserializePresets(serialized: String?): List<ModelPreset> {
            if (serialized.isNullOrBlank()) return emptyList()
            return serialized.split(LINE).mapNotNull { line ->
                val parts = line.split(SEP)
                if (parts.size != 5) return@mapNotNull null
                ModelPreset(
                    id = parts[0],
                    name = parts[1],
                    textRef = parts[2].takeIf { it.isNotEmpty() },
                    speechRef = parts[3].takeIf { it.isNotEmpty() },
                    visionRef = parts[4].takeIf { it.isNotEmpty() },
                )
            }
        }
    }
}
