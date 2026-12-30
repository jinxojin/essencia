package dev.essencia.mobile.models

import android.content.Context

/** Active source for speaker diarization models (ADR-0112 / Pass 1.7). */
enum class SpeakerModelMode(val storageKey: String, val label: String) {
    BuiltIn("built_in", "Built-in"),
    Custom("custom", "Custom"),
    ;

    companion object {
        fun fromStorageKey(raw: String?): SpeakerModelMode =
            entries.firstOrNull { it.storageKey.equals(raw?.trim(), ignoreCase = true) }
                ?: BuiltIn
    }
}

/** The two speaker ONNX slots a custom setup can import. */
enum class SpeakerModelSlot(val storageKey: String, val label: String) {
    Segmentation("seg", "Segmentation"),
    Embedding("emb", "Embedding"),
}

/** Metadata for one imported custom speaker `.onnx` model. Files live
 *  under `filesDir/models/speaker-custom/`; the stored file name is the
 *  stable identity, and the original name is kept for honest display. */
data class CustomSpeakerModel(
    val originalFileName: String,
    val storedFileName: String,
    val sizeBytes: Long,
)

/** Resolved on-disk paths for one diarization pass / embedding call. */
data class SpeakerModelPaths(
    val segmentationPath: String,
    val embeddingPath: String,
)

/** Complete speaker-model persistence + disk projection for [ModelsUiState]. */
data class SpeakerModelSnapshot(
    val mode: SpeakerModelMode = SpeakerModelMode.BuiltIn,
    val customSegmentation: CustomSpeakerModel? = null,
    val customEmbedding: CustomSpeakerModel? = null,
    val customSegmentationPresent: Boolean = false,
    val customEmbeddingPresent: Boolean = false,
    val builtinInstalled: Boolean = false,
    val resolved: SpeakerModelPaths? = null,
)

/**
 * Single path-resolution entry point for mobile speaker models (Pass 1.7):
 * `BuiltIn` mode requires both built-in catalog files at their pinned sizes;
 * `Custom` mode prefers each imported custom `.onnx` slot and falls back to
 * the corresponding installed built-in file, so either one or both models can
 * be replaced. Returns null when either slot cannot resolve honestly.
 */
fun resolveSpeakerModelPaths(context: Context): SpeakerModelPaths? =
    ModelRegistry(context).resolveSpeakerModelPaths()
