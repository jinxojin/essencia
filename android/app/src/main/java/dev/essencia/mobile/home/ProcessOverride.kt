package dev.essencia.mobile.home

import dev.essencia.mobile.library.isBracketOnlyNonSpeech
import dev.essencia.mobile.models.InferenceEngine
import dev.essencia.mobile.models.TapeKindPreference
import uniffi.essencia_core.TimedSegmentFfi

/** One-time processing overrides triggered from the inspector split button. */
data class ProcessOverride(
    val engine: InferenceEngine? = null,
    val retranscribeAudio: Boolean = false,
    val tapeKindOverride: TapeKindPreference? = null,
) {
    val isDefault: Boolean
        get() = engine == null && !retranscribeAudio && tapeKindOverride == null
}

/** Honest availability snapshot for the one-time engine override sheet. */
data class ProcessEngineAvailability(
    val activeEngine: InferenceEngine = InferenceEngine.LLAMA_STABLE,
    val llamaReady: Boolean = false,
    val llamaSummary: String = "Not installed",
    val liteRtReady: Boolean = false,
    val liteRtSummary: String = "Not installed",
    val customEndpointReady: Boolean = false,
    val customEndpointSummary: String = "Not configured",
    val defaultTapeKind: TapeKindPreference = TapeKindPreference.Auto,
) {
    fun isReady(engine: InferenceEngine): Boolean = when (engine) {
        InferenceEngine.LLAMA_STABLE -> llamaReady
        InferenceEngine.LITERT_EXPERIMENTAL -> liteRtReady
        InferenceEngine.CUSTOM_ENDPOINT -> customEndpointReady
    }

    fun summary(engine: InferenceEngine): String = when (engine) {
        InferenceEngine.LLAMA_STABLE -> llamaSummary
        InferenceEngine.LITERT_EXPERIMENTAL -> liteRtSummary
        InferenceEngine.CUSTOM_ENDPOINT -> customEndpointSummary
    }
}

internal fun resolveEffectiveEngine(
    configured: InferenceEngine,
    override: ProcessOverride?,
): InferenceEngine = override?.engine ?: configured

internal fun resolveEffectiveTapeKind(
    configured: TapeKindPreference,
    override: ProcessOverride?,
): TapeKindPreference = override?.tapeKindOverride ?: configured

internal fun shouldRunTapeDiarization(
    isTape: Boolean,
    hasAudio: Boolean,
    existingTranscript: String?,
    retranscribeAudio: Boolean,
    diarizationEnabled: Boolean,
    hasSpeakerModels: Boolean,
    hasSpeechModel: Boolean,
): Boolean =
    isTape &&
        hasAudio &&
        (retranscribeAudio || existingTranscript.isNullOrBlank()) &&
        diarizationEnabled &&
        hasSpeakerModels &&
        hasSpeechModel

internal fun nonSpeechJoinedTranscript(segments: List<TimedSegmentFfi>): String? {
    val joined = segments
        .map { it.text.trim() }
        .filter { it.isNotEmpty() }
        .joinToString(" ")
    return joined.takeIf { it.isNotEmpty() && isBracketOnlyNonSpeech(it) }
}
