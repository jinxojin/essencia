package dev.essencia.mobile.models

import android.content.Context
import java.io.File

/**
 * Which on-device text engine processes captures (experimental
 * selector, 2026-12-19). [LLAMA_STABLE] is the linked llama.cpp
 * engine and the only default — GGUF packs, presets, and Engine
 * check all stay exactly as they were. [LITERT_EXPERIMENTAL] routes
 * generation through the LiteRT-LM SDK bridge
 * (`home/LiteRtEngineDriver.kt`) over the Gemma 4 E2B experimental
 * preset, reusing the same pipeline.rs/extraction.rs stages;
 * whisper.cpp remains the universal audio engine for both.
 */
enum class InferenceEngine(val storageKey: String, val label: String) {
    LLAMA_STABLE("llama_stable", "llama.cpp (Stable)"),
    LITERT_EXPERIMENTAL("litert_experimental", "LiteRT-LM (Experimental)"),
    ;

    companion object {
        /** Storage key parse: unknown/absent values fall back to the
          *  stable default (never silently switch engines). */
        fun fromStorageKey(key: String?): InferenceEngine =
            entries.firstOrNull { it.storageKey == key } ?: LLAMA_STABLE
    }
}

/**
 * The Gemma 4 E2B experimental preset (LiteRT-LM only): a single
 * `.litertlm` bundle (text + vision) under the engine-scoped
 * `models/litert/` subdirectory — it never collides with GGUF packs
 * (models/ root) or custom imports (models/custom/). Metadata is the
 * pinned Hugging Face record for
 * `litert-community/gemma-4-E2B-it-litert-lm`, fetched live at
 * catalog build time — never guessed. Audio is NOT in this preset:
 * Whisper handles transcription for every engine.
 */
object LiteRtPreset {
    const val ID = "gemma4-e2b-experimental"
    const val LABEL = "Gemma 4 E2B (Experimental)"
    const val FILE_NAME = "gemma-4-E2B-it.litertlm"
    const val FILE_SUFFIX = ".litertlm"
    const val RELATIVE_SUBDIR = "litert"
    // Pinned to the exact HF commit OID (ADR-0104, 2026-12-19): the
    // container format must match the bundled runtime loader, so a
    // `main` drift could silently break the exact-size probe and the
    // format-1.9 requirement. This blob is byte-identical to the
    // pinned SIZE_BYTES/SHA256 below.
    const val DOWNLOAD_URL =
        "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm" +
            "/resolve/c6a1202a829ddd234650c1adaebfa7215c935c8b/" +
            "gemma-4-E2B-it.litertlm"
    const val SOURCE_URL =
        "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm"
    const val SHA256 =
        "3bbd6af6e175fec302cf1a0ebbbf13a0dd15a446215e20abec980042d9f27415"
    const val SIZE_BYTES = 2_481_831_936L
    const val LICENSE_LABEL = "Gemma"

    /** User-facing size/RAM/engine copy for the experimental row. */
    const val DESCRIPTION =
        "~2.5 GB download · 8 GB+ RAM recommended · " +
            "Vision + Text via GPU/CPU; Whisper handles audio"

    /** Engine-scoped storage directory: `<modelsDir>/litert/`. */
    fun storageDir(modelsDir: File): File = File(modelsDir, RELATIVE_SUBDIR)

    /** Absolute path of the preset bundle for [modelsDir]. */
    fun modelFile(modelsDir: File): File = File(storageDir(modelsDir), FILE_NAME)
}

/** One imported or adb-sideloaded `.litertlm` bundle under
 *  `models/litert/` (custom import, 2026-12-20). The file name is the
 *  stable identity — copies are deduplicated and never overwrite the
 *  built-in Gemma 4 E2B bundle or each other. */
data class LiteRtImportedModel(
    val fileName: String,
    val displayName: String,
    val sizeBytes: Long,
) {
    val id: String get() = fileName
}

/** Pure registry logic for custom `.litertlm` imports (2026-12-20):
 *  suffix validation, the `models/litert/` directory scan (built-in
 *  bundle and `.part` temp files excluded — adb-pushed files appear on
 *  the next Settings load), deduplicated copy targets, active-selection
 *  resolution, and removal that never touches the built-in Gemma 4 E2B
 *  bundle. Unit-tested on the JVM, no Android dependencies. */
object LiteRtImport {

    /** Case-insensitive `.litertlm` suffix check — `.gguf`, `.bin`,
     *  `.part`, and anything else is rejected on import and scan. */
    fun isLitertFile(fileName: String): Boolean =
        fileName.endsWith(LiteRtPreset.FILE_SUFFIX, ignoreCase = true)

    /** Storage-safe active preset id: the built-in id or a bare
     *  `.litertlm` file name with no path separators; anything else
     *  falls back to the built-in preset (never a silent switch to a
     *  foreign path). */
    fun sanitizeActivePresetId(raw: String?): String {
        if (raw == null || raw == LiteRtPreset.ID) return LiteRtPreset.ID
        val safe = raw.substringAfterLast('/').substringAfterLast('\\')
        if (!isLitertFile(safe) || safe != raw) return LiteRtPreset.ID
        return safe
    }

    /** Scan `<modelsDir>/litert/` for usable bundles: the built-in
     *  Gemma 4 E2B file name and `.part` download temp files are
     *  ignored, everything else ending in `.litertlm` is a candidate
     *  (document-picker imports AND adb-pushed sideloads). Sorted by
     *  file name so the list is stable. */
    fun scanImported(modelsDir: File): List<LiteRtImportedModel> =
        LiteRtPreset.storageDir(modelsDir)
            .listFiles()
            ?.filter { file ->
                file.isFile &&
                    file.name != LiteRtPreset.FILE_NAME &&
                    !file.name.endsWith(".part") &&
                    isLitertFile(file.name)
            }
            ?.sortedBy { it.name }
            ?.map { file ->
                LiteRtImportedModel(
                    fileName = file.name,
                    displayName = file.name.substringBeforeLast(
                        '.',
                        file.name,
                    ),
                    sizeBytes = file.length(),
                )
            }
            .orEmpty()

    /** Deduplicated copy target inside `models/litert/`: never
     *  overwrites an existing file (built-in bundle included); a
     *  collision appends `-2`, `-3`, … to the sanitized base name. */
    fun uniqueImportFile(modelsDir: File, displayName: String): File {
        val safe = ModelImport.safeFileName(displayName)
        val base = if (safe.endsWith(LiteRtPreset.FILE_SUFFIX, ignoreCase = true)) {
            safe.dropLast(LiteRtPreset.FILE_SUFFIX.length)
        } else {
            safe
        }.ifEmpty { "model" }
        val dir = LiteRtPreset.storageDir(modelsDir)
        var candidate = File(dir, base + LiteRtPreset.FILE_SUFFIX)
        var counter = 2
        while (candidate.exists()) {
            candidate = File(dir, "$base-$counter${LiteRtPreset.FILE_SUFFIX}")
            counter++
        }
        return candidate
    }

    /** The active bundle file for the experimental engine: the selected
     *  imported/sideloaded `.litertlm` when present on disk, else the
     *  built-in Gemma 4 E2B when downloaded at the exact pinned size,
     *  else null (user-fixable "not downloaded / not imported" state).
     *  Pure disk probe used by CaptureProcessor routing and the probe. */
    fun activeModelFile(modelsDir: File, activePresetId: String?): File? {
        if (activePresetId != null && activePresetId != LiteRtPreset.ID) {
            val candidate = File(LiteRtPreset.storageDir(modelsDir), activePresetId)
            if (candidate.isFile && isLitertFile(candidate.name)) return candidate
        }
        val builtin = LiteRtPreset.modelFile(modelsDir)
        if (builtin.isFile && builtin.length() == LiteRtPreset.SIZE_BYTES) {
            return builtin
        }
        return null
    }

    /** Remove an imported bundle file. The built-in Gemma 4 E2B file is
     *  NEVER deleted here (returns false); non-`.litertlm` names too.
     *  True only when the file was actually removed. */
    fun removeImportedFile(modelsDir: File, fileName: String): Boolean {
        if (fileName == LiteRtPreset.FILE_NAME || !isLitertFile(fileName)) {
            return false
        }
        val file = File(LiteRtPreset.storageDir(modelsDir), fileName)
        return file.isFile && file.delete()
    }
}

/** Visible model entries per engine: llama.cpp keeps the GGUF packs
  *  (Lite/Standard + custom imports) untouched; the experimental
  *  engine lists the built-in Gemma 4 E2B bundle plus every imported /
  *  adb-sideloaded `.litertlm` found under `models/litert/`. */
fun availablePresetsForEngine(
    engine: InferenceEngine,
    modelsDir: File? = null,
): List<String> = when (engine) {
    InferenceEngine.LLAMA_STABLE ->
        ModelCatalog.PACKS.map { it.id } + listOf("custom")
    InferenceEngine.LITERT_EXPERIMENTAL ->
        listOf(LiteRtPreset.ID) + modelsDir
            ?.let(LiteRtImport::scanImported)
            ?.map { it.id }
            .orEmpty()
}

/** Engine-scoped model storage root: llama.cpp packs live in
  *  `modelsDir` itself, LiteRT-LM bundles in `modelsDir/litert/`. */
fun storageDirForEngine(modelsDir: File, engine: InferenceEngine): File = when (engine) {
    InferenceEngine.LLAMA_STABLE -> modelsDir
    InferenceEngine.LITERT_EXPERIMENTAL -> LiteRtPreset.storageDir(modelsDir)
}

/**
 * Basic on-device engine tuning (ADR-0084), stored in plain
 * SharedPreferences — none of this is secret.
 *
 * Defaults are the values the engine already used before this
 * section existed (4096-token context, 1024-token replies,
 * temperature 0.1), so "Automatic" changes nothing. Context is a
 * power-user knob: Essencia captures are short, and the default
 * covers them; larger contexts cost memory and speed.
 *
 * The prompt is deliberately *additional* instructions appended
 * to Essencia's built-in extraction prompt (which owns the strict
 * JSON contract) — never a replacement for it (ADR-0081: prompts
 * are identical for every model).
 */
data class EngineConfig(
    val extraInstructions: String = "",
    val contextTokens: Int = DEFAULT_CONTEXT_TOKENS,
    val maxTokens: Int = DEFAULT_MAX_TOKENS,
    val temperature: Float = DEFAULT_TEMPERATURE,
    val enableReasoning: Boolean = DEFAULT_ENABLE_REASONING,
    val autoDiscardScreenshots: Boolean = DEFAULT_AUTO_DISCARD_SCREENSHOTS,
    val engine: InferenceEngine = DEFAULT_ENGINE,
    /** Active LiteRT-LM bundle (experimental engine only, custom
     *  import 2026-12-20): [LiteRtPreset.ID] for the built-in Gemma 4
     *  E2B bundle, or an imported `.litertlm` file name. Ignored under
     *  llama.cpp (Stable). */
    val activeLiteRtPresetId: String = LiteRtPreset.ID,
) {
    companion object {
        const val DEFAULT_CONTEXT_TOKENS = 4096
        const val DEFAULT_MAX_TOKENS = 1024
        const val DEFAULT_TEMPERATURE = 0.1f
        /** Default OFF on mobile CPU (2.5x latency / 3.3x tokens); configurable in Advanced mode. */
        const val DEFAULT_ENABLE_REASONING = false
        /** Non-destructive auto-discard on by default: irrelevant
         *  screenshots are hidden after processing, never deleted —
         *  the blob stays on disk and the inspector offers a
         *  one-tap restore. Off = the image stays attached. */
        const val DEFAULT_AUTO_DISCARD_SCREENSHOTS = true
        /** The linked llama.cpp engine is always the default. */
        val DEFAULT_ENGINE = InferenceEngine.LLAMA_STABLE

        /** Reasoning is always disabled for the Lite (0.8B) pack. */
        fun effectiveReasoning(packId: String?, enableReasoning: Boolean): Boolean =
            enableReasoning && packId != "lite"

        const val MAX_EXTRA_INSTRUCTIONS_CHARS = 500

        /** Offered context sizes; [DEFAULT_CONTEXT_TOKENS] is "Automatic". */
        val CONTEXT_OPTIONS = listOf(4096, 8192, 16384)

        /** Offered reply lengths; [DEFAULT_MAX_TOKENS] is "Automatic". */
        val MAX_TOKEN_OPTIONS = listOf(512, 1024, 2048)

        /** Offered temperatures; [DEFAULT_TEMPERATURE] is "Stable". */
        val TEMPERATURE_OPTIONS = listOf(0.1f, 0.3f, 0.6f)

        /**
         * Trims, drops control characters except line breaks/tabs,
         * and caps length. Pure — shared by save and load paths.
         */
        fun sanitizeExtraInstructions(raw: String): String = raw
            .filter { it == '\n' || it == '\t' || !it.isISOControl() }
            .trim()
            .take(MAX_EXTRA_INSTRUCTIONS_CHARS)

        /**
         * Keystroke sanitizing for the editor draft: the same
         * control-char filter and length cap as
         * [sanitizeExtraInstructions] but deliberately *without*
         * the trim — trimming on every keystroke deletes the
         * trailing space/line break the user just typed, making
         * them impossible to enter (field-reported 2026-12-15).
         * Whitespace is trimmed on the save/load path instead.
         */
        fun sanitizeExtraInstructionsDraft(raw: String): String = raw
            .filter { it == '\n' || it == '\t' || !it.isISOControl() }
            .take(MAX_EXTRA_INSTRUCTIONS_CHARS)

        /** Nearest offered option, or the default for unknown values. */
        fun clampContextTokens(value: Int): Int =
            if (value in CONTEXT_OPTIONS) value else DEFAULT_CONTEXT_TOKENS

        fun clampMaxTokens(value: Int): Int =
            if (value in MAX_TOKEN_OPTIONS) value else DEFAULT_MAX_TOKENS

        fun clampTemperature(value: Float): Float =
            TEMPERATURE_OPTIONS.minByOrNull { kotlin.math.abs(it - value) }
                ?: DEFAULT_TEMPERATURE
    }
}

/** SharedPreferences-backed [EngineConfig] persistence. */
object EngineConfigStore {

    private const val PREFS_NAME = "essencia_engine_config"
    private const val KEY_EXTRA = "extra_instructions"
    private const val KEY_CONTEXT = "context_tokens"
    private const val KEY_MAX_TOKENS = "max_tokens"
    private const val KEY_TEMPERATURE = "temperature"
    private const val KEY_ENABLE_REASONING = "enable_reasoning"
    private const val KEY_AUTO_DISCARD = "auto_discard_screenshots"
    private const val KEY_INFERENCE_ENGINE = "inference_engine"
    private const val KEY_ACTIVE_LITERT = "active_litert_preset"

    fun load(context: Context): EngineConfig {
        val prefs = prefs(context)
        return EngineConfig(
            extraInstructions = EngineConfig.sanitizeExtraInstructions(
                prefs.getString(KEY_EXTRA, "") ?: "",
            ),
            contextTokens = EngineConfig.clampContextTokens(
                prefs.getInt(KEY_CONTEXT, EngineConfig.DEFAULT_CONTEXT_TOKENS),
            ),
            maxTokens = EngineConfig.clampMaxTokens(
                prefs.getInt(KEY_MAX_TOKENS, EngineConfig.DEFAULT_MAX_TOKENS),
            ),
            temperature = EngineConfig.clampTemperature(
                prefs.getFloat(KEY_TEMPERATURE, EngineConfig.DEFAULT_TEMPERATURE),
            ),
            enableReasoning = prefs.getBoolean(
                KEY_ENABLE_REASONING,
                EngineConfig.DEFAULT_ENABLE_REASONING,
            ),
            autoDiscardScreenshots = prefs.getBoolean(
                KEY_AUTO_DISCARD,
                EngineConfig.DEFAULT_AUTO_DISCARD_SCREENSHOTS,
            ),
            engine = InferenceEngine.fromStorageKey(
                prefs.getString(KEY_INFERENCE_ENGINE, null),
            ),
            activeLiteRtPresetId = LiteRtImport.sanitizeActivePresetId(
                prefs.getString(KEY_ACTIVE_LITERT, null),
            ),
        )
    }

    fun save(context: Context, config: EngineConfig) {
        prefs(context).edit()
            .putString(
                KEY_EXTRA,
                EngineConfig.sanitizeExtraInstructions(config.extraInstructions),
            )
            .putInt(KEY_CONTEXT, EngineConfig.clampContextTokens(config.contextTokens))
            .putInt(KEY_MAX_TOKENS, EngineConfig.clampMaxTokens(config.maxTokens))
            .putFloat(KEY_TEMPERATURE, EngineConfig.clampTemperature(config.temperature))
            .putBoolean(KEY_ENABLE_REASONING, config.enableReasoning)
            .putBoolean(KEY_AUTO_DISCARD, config.autoDiscardScreenshots)
            .putString(KEY_INFERENCE_ENGINE, config.engine.storageKey)
            .putString(
                KEY_ACTIVE_LITERT,
                LiteRtImport.sanitizeActivePresetId(config.activeLiteRtPresetId),
            )
            .commit()
    }

    /** One-tap engine fallback (experimental failure path): switch the
      *  persisted engine back to llama.cpp (Stable), keeping every
      *  other tuning value exactly as it is. */
    fun fallbackToStableEngine(context: Context): EngineConfig {
        val next = load(context).copy(engine = InferenceEngine.LLAMA_STABLE)
        save(context, next)
        return next
    }

    /** Remove an imported `.litertlm` bundle (custom import,
      *  2026-12-20): deletes the copied file under `models/litert/` —
      *  the built-in Gemma 4 E2B bundle is never touched — and reverts
      *  the active selection to the built-in preset when the removed
      *  file was active. Returns true when a file was removed. */
    fun removeImportedLiteRt(context: Context, modelsDir: File, fileName: String): Boolean {
        val removed = LiteRtImport.removeImportedFile(modelsDir, fileName)
        if (removed && load(context).activeLiteRtPresetId == fileName) {
            save(
                context,
                load(context).copy(activeLiteRtPresetId = LiteRtPreset.ID),
            )
        }
        return removed
    }

    fun reset(context: Context) {
        save(context, EngineConfig())
    }

    private fun prefs(context: Context) = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
