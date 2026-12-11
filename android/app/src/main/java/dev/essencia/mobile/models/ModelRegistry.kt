package dev.essencia.mobile.models

import android.content.Context

/** A user-imported custom model file (ADR-0008 §4). */
data class CustomModel(
    val displayName: String,
    /** File name under `filesDir/models/custom/` (sanitized at import). */
    val fileName: String,
    val kind: CustomModelKind,
    val sizeBytes: Long,
)

/**
 * Model selection registry (ADR-0008 §3/§4): which pack is selected,
 * per-task overrides (catalog id or `custom:<fileName>`), and the
 * custom-import list. Plain SharedPreferences — model *files* are not
 * secrets; the prefs file is still inside the backup-excluded data.
 */
class ModelRegistry(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val appFilesDir = context.filesDir

    fun modelsDir(): java.io.File = java.io.File(appFilesDir, "models")

    fun customDir(): java.io.File = java.io.File(modelsDir(), "custom")

    /**
     * Absolute path of the installed model file selected for [task]
     * (per-task custom override, else the selected pack's file), or
     * null when nothing usable is installed. Pack files must match
     * the catalog size (the downloader verifies SHA-256 before
     * rename, so size is a cheap integrity re-check).
     */
    fun resolvedModelPath(task: ModelTask): String? {
        val overrideRef = taskOverride(task)
        if (overrideRef != null && overrideRef.startsWith("custom:")) {
            val file = java.io.File(customDir(), overrideRef.removePrefix("custom:"))
            return if (file.isFile) file.absolutePath else null
        }
        val pack = ModelCatalog.packById(selectedPackId) ?: ModelCatalog.PACKS.first()
        val model = pack.forTask(task) ?: return null
        val file = java.io.File(modelsDir(), model.fileName)
        return if (file.isFile && file.length() == model.sizeBytes) {
            file.absolutePath
        } else {
            null
        }
    }

    var selectedPackId: String
        get() = prefs.getString(KEY_PACK, ModelCatalog.PACKS.first().id) ?: "lite"
        set(value) {
            prefs.edit().putString(KEY_PACK, value).commit()
        }

    fun customs(): List<CustomModel> =
        deserializeCustoms(prefs.getString(KEY_CUSTOMS, null))

    fun addCustom(model: CustomModel) {
        val updated = customs().filter { it.fileName != model.fileName } + model
        prefs.edit().putString(KEY_CUSTOMS, serializeCustoms(updated)).commit()
    }

    fun removeCustom(fileName: String) {
        val updated = customs().filter { it.fileName != fileName }
        prefs.edit().putString(KEY_CUSTOMS, serializeCustoms(updated)).commit()
        // Clear any task override pointing at the removed file.
        val editor = prefs.edit()
        for (key in listOf(KEY_OVERRIDE_TEXT, KEY_OVERRIDE_SPEECH, KEY_OVERRIDE_VISION)) {
            if (prefs.getString(key, null) == customRef(fileName)) {
                editor.remove(key)
            }
        }
        editor.commit()
    }

    /** Per-task override ref: catalog model id, `custom:<fileName>`, or null (use pack). */
    fun taskOverride(task: ModelTask): String? = prefs.getString(overrideKey(task), null)

    fun setTaskOverride(task: ModelTask, ref: String?) {
        val editor = prefs.edit()
        if (ref == null) editor.remove(overrideKey(task)) else editor.putString(overrideKey(task), ref)
        editor.commit()
    }

    /** Calibration summary persisted after a bench run (ADR-0008 §6). */
    var benchSummary: String?
        get() = prefs.getString(KEY_BENCH_SUMMARY, null)
        set(value) {
            val editor = prefs.edit()
            if (value == null) editor.remove(KEY_BENCH_SUMMARY) else editor.putString(KEY_BENCH_SUMMARY, value)
            editor.commit()
        }

    /** Winning backend label from calibration (`cpu`/`gpu`/`npu`), if any. */
    var benchBackend: String?
        get() = prefs.getString(KEY_BENCH_BACKEND, null)
        set(value) {
            val editor = prefs.edit()
            if (value == null) editor.remove(KEY_BENCH_BACKEND) else editor.putString(KEY_BENCH_BACKEND, value)
            editor.commit()
        }

    /** Winning thread count from calibration (0 = unset/default). */
    var benchThreads: Int
        get() = prefs.getInt(KEY_BENCH_THREADS, 0)
        set(value) {
            prefs.edit().putInt(KEY_BENCH_THREADS, value).commit()
        }

    companion object {
        const val PREFS_NAME = "essencia_models"
        private const val KEY_BENCH_SUMMARY = "bench_summary"
        private const val KEY_BENCH_BACKEND = "bench_backend"
        private const val KEY_BENCH_THREADS = "bench_threads"
        private const val KEY_PACK = "pack_id"
        private const val KEY_CUSTOMS = "customs"
        private const val KEY_OVERRIDE_TEXT = "override_text"
        private const val KEY_OVERRIDE_SPEECH = "override_speech"
        private const val KEY_OVERRIDE_VISION = "override_vision"

        fun customRef(fileName: String): String = "custom:$fileName"

        fun overrideKey(task: ModelTask): String = when (task) {
            ModelTask.TEXT -> KEY_OVERRIDE_TEXT
            ModelTask.SPEECH -> KEY_OVERRIDE_SPEECH
            ModelTask.VISION -> KEY_OVERRIDE_VISION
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
    }
}
