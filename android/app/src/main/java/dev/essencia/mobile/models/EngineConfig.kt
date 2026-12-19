package dev.essencia.mobile.models

import android.content.Context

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
            .commit()
    }

    fun reset(context: Context) {
        save(context, EngineConfig())
    }

    private fun prefs(context: Context) = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
