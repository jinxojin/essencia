package dev.essencia.mobile.models

/**
 * Preset model packs (ADR-0008): **Lite** and **Standard**, mirroring
 * the desktop app's preset definitions
 * (`essencia-desktop/src/integrations/ai/catalog.rs`) so a model
 * downloaded on one platform is the same artifact on the other:
 *
 * - **Lite** — desktop Lite: Qwen 3.5 0.8B Q6_K + fp16 vision
 *   projector + Whisper base Q5_1 (~904 MB). Runs on modest phones.
 *   (Q6_K since 2026-12-15: bench-best with the rules-only prompt;
 *   the retired Q4_K_M file is deleted on registry init unless a
 *   custom import references it — customs live in custom/.)
 * - **Standard** — Qwen 3.5 2B Q4_K_M + its fp16 vision projector +
 *   Whisper small Q5_1 (~2.1 GB). Better text/vision quality and a
 *   step up in transcription accuracy over Lite's Whisper base.
 *
 * Metadata (URL, size, SHA-256, license) is taken from each model's
 * official Hugging Face repo API record at catalog build time — never
 * guessed. Files download from the model's public host at user
 * request; no model bytes ship inside our APK or releases.
 */
enum class ModelTask { TEXT, SPEECH, VISION, EMBEDDING, DIARIZATION }

data class CatalogModel(
    val id: String,
    val task: ModelTask,
    val displayName: String,
    /** Public download URL (follows to the model's CDN). */
    val downloadUrl: String,
    /** Public source page for license/provenance inspection. */
    val sourceUrl: String,
    val sha256: String,
    val sizeBytes: Long,
    val licenseLabel: String,
    /** Local file name under filesDir/models/. */
    val fileName: String,
)

data class ModelPack(
    val id: String,
    val displayName: String,
    val models: List<CatalogModel>,
) {
    fun forTask(task: ModelTask): CatalogModel? = models.firstOrNull { it.task == task }
    val totalSizeBytes: Long get() = models.sumOf { it.sizeBytes }
}

object ModelCatalog {
    const val CATALOG_VERSION = 3

    /** Standalone opt-in embedding model (ADR-0109 phase 3) — not a
      *  pack ingredient: semantic search downloads it on request, and
      *  it never participates in pack sizing or presets. Metadata is
      *  the verified HF API record for
      *  `TwinSunsLLC/multilingual-e5-small-gguf` (Q8_0, 384 dims, E5
      *  profile, non-causal BERT with `token_type_count = 2` verified
      *  against llama-cpp-2 0.1.161). */
    val EMBEDDING_MODEL = CatalogModel(
        id = "multilingual-e5-small-q8",
        task = ModelTask.EMBEDDING,
        displayName = "multilingual-e5-small Q8_0 (GGUF)",
        downloadUrl = "https://huggingface.co/TwinSunsLLC/multilingual-e5-small-gguf" +
            "/resolve/main/multilingual-e5-small-q8_0.gguf",
        sourceUrl = "https://huggingface.co/TwinSunsLLC/multilingual-e5-small-gguf",
        sha256 = "e011debc1208e31bf7b6aebee2d9fc8bd2ca11694a77ed66ac9d0c9d0a877c93",
        sizeBytes = 132_439_008L,
        licenseLabel = "MIT",
        fileName = "multilingual-e5-small-q8_0.gguf",
    )

    /** Vector width of [EMBEDDING_MODEL] (pinned to the GGUF's output). */
    const val EMBEDDING_DIMS = 384

    /** Standalone opt-in speaker diarization models (ADR-0112) — never
     *  part of [PACKS] or [ModelPreset] slots. Metadata verified against
     *  live upstream bytes on 2026-12-30. */
    val DIARIZATION_SEGMENTATION_MODEL = CatalogModel(
        id = "diarization-pyannote-seg-3",
        task = ModelTask.DIARIZATION,
        displayName = "Pyannote Segmentation 3.0 (ONNX)",
        downloadUrl = "https://huggingface.co/csukuangfj/sherpa-onnx-pyannote-segmentation-3-0" +
            "/resolve/main/model.onnx",
        sourceUrl = "https://huggingface.co/csukuangfj/sherpa-onnx-pyannote-segmentation-3-0",
        sha256 = "220ad67ca923bef2fa91f2390c786097bf305bceb5e261d4af67b38e938e1079",
        sizeBytes = 5_992_913L,
        licenseLabel = "MIT",
        fileName = "sherpa-onnx-pyannote-segmentation-3-0.onnx",
    )

    val DIARIZATION_EMBEDDING_MODEL = CatalogModel(
        id = "diarization-wespeaker-resnet34",
        task = ModelTask.DIARIZATION,
        displayName = "WeSpeaker ResNet34-LM (ONNX)",
        downloadUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download" +
            "/speaker-recongition-models/wespeaker_en_voxceleb_resnet34_LM.onnx",
        sourceUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/tag/speaker-recongition-models",
        sha256 = "ce2c5db3fb2c438f1d58de35577c951bc27ea0d41ef74968de4a480a1a59e39b",
        sizeBytes = 26_530_589L,
        licenseLabel = "Apache-2.0",
        fileName = "wespeaker_en_voxceleb_resnet34_LM.onnx",
    )

    val DIARIZATION_MODELS: List<CatalogModel> = listOf(
        DIARIZATION_SEGMENTATION_MODEL,
        DIARIZATION_EMBEDDING_MODEL,
    )

    val DIARIZATION_TOTAL_BYTES: Long = DIARIZATION_MODELS.sumOf { it.sizeBytes }

    // Desktop Lite preset's Whisper model (Lite pack only).
    private val whisperBaseQ5 = CatalogModel(
        id = "whisper-base-q5",
        task = ModelTask.SPEECH,
        displayName = "Whisper base Q5_1 (ggml)",
        downloadUrl = "https://huggingface.co/ggerganov/whisper.cpp" +
            "/resolve/main/ggml-base-q5_1.bin",
        sourceUrl = "https://huggingface.co/ggerganov/whisper.cpp",
        sha256 = "422f1ae452ade6f30a004d7e5c6a43195e4433bc370bf23fac9cc591f01a8898",
        sizeBytes = 59_707_625,
        licenseLabel = "MIT",
        fileName = "ggml-base-q5_1.bin",
    )

    // Standard pack step-up: Whisper small Q5_1 (multilingual).
    private val whisperSmallQ5 = CatalogModel(
        id = "whisper-small-q5",
        task = ModelTask.SPEECH,
        displayName = "Whisper small Q5_1, multilingual (ggml)",
        downloadUrl = "https://huggingface.co/ggerganov/whisper.cpp" +
            "/resolve/main/ggml-small-q5_1.bin",
        sourceUrl = "https://huggingface.co/ggerganov/whisper.cpp",
        sha256 = "ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb",
        sizeBytes = 190_085_487,
        licenseLabel = "MIT",
        fileName = "ggml-small-q5_1.bin",
    )

    val PACKS: List<ModelPack> = listOf(
        ModelPack(
            id = "lite",
            displayName = "Lite",
            models = listOf(
                CatalogModel(
                    id = "qwen3.5-0.8b-q6",
                    task = ModelTask.TEXT,
                    displayName = "Qwen 3.5 0.8B Q6_K (GGUF)",
                    downloadUrl = "https://huggingface.co/unsloth/Qwen3.5-0.8B-GGUF" +
                        "/resolve/main/Qwen3.5-0.8B-Q6_K.gguf",
                    sourceUrl = "https://huggingface.co/unsloth/Qwen3.5-0.8B-GGUF",
                    sha256 = "8408c5c222111cec253682b49eece2a02ed641ded68490001ec4ee160e71098e",
                    sizeBytes = 639_029_504,
                    licenseLabel = "Apache-2.0",
                    fileName = "Qwen3.5-0.8B-Q6_K.gguf",
                ),
                CatalogModel(
                    id = "qwen3.5-0.8b-mmproj-f16",
                    task = ModelTask.VISION,
                    displayName = "Qwen 3.5 0.8B vision projector (fp16)",
                    downloadUrl = "https://huggingface.co/unsloth/Qwen3.5-0.8B-GGUF" +
                        "/resolve/main/mmproj-F16.gguf",
                    sourceUrl = "https://huggingface.co/unsloth/Qwen3.5-0.8B-GGUF",
                    sha256 = "56e4c6cfe73b0c82e3e82bc518d7591997e61d81f723fc41a586f4fa69ea2453",
                    sizeBytes = 204_987_232,
                    licenseLabel = "Apache-2.0",
                    fileName = "mmproj-Qwen3.5-0.8B-F16.gguf",
                ),
                whisperBaseQ5,
            ),
        ),
        ModelPack(
            id = "standard",
            displayName = "Standard",
            models = listOf(
                CatalogModel(
                    id = "qwen3.5-2b-q4",
                    task = ModelTask.TEXT,
                    displayName = "Qwen 3.5 2B Q4_K_M (GGUF)",
                    downloadUrl = "https://huggingface.co/unsloth/Qwen3.5-2B-GGUF" +
                        "/resolve/main/Qwen3.5-2B-Q4_K_M.gguf",
                    sourceUrl = "https://huggingface.co/unsloth/Qwen3.5-2B-GGUF",
                    sha256 = "aaf42c8b7c3cab2bf3d69c355048d4a0ee9973d48f16c731c0520ee914699223",
                    sizeBytes = 1_280_835_840,
                    licenseLabel = "Apache-2.0",
                    fileName = "Qwen3.5-2B-Q4_K_M.gguf",
                ),
                CatalogModel(
                    id = "qwen3.5-2b-mmproj-f16",
                    task = ModelTask.VISION,
                    displayName = "Qwen 3.5 2B vision projector (fp16)",
                    downloadUrl = "https://huggingface.co/unsloth/Qwen3.5-2B-GGUF" +
                        "/resolve/main/mmproj-F16.gguf",
                    sourceUrl = "https://huggingface.co/unsloth/Qwen3.5-2B-GGUF",
                    sha256 = "7035e9cb8d7c6a9681d07eef9a364783e86ea4cd73faab2eabb4f43a101830c7",
                    sizeBytes = 668_227_264,
                    licenseLabel = "Apache-2.0",
                    fileName = "mmproj-Qwen3.5-2B-F16.gguf",
                ),
                whisperSmallQ5,
            ),
        ),
    )

    fun packById(id: String): ModelPack? = PACKS.firstOrNull { it.id == id }

    /** Catalog model by id — pack ingredients plus standalone opt-in
      *  [EMBEDDING_MODEL] (ADR-0109) and [DIARIZATION_MODELS] (ADR-0112). */
    fun modelById(id: String): CatalogModel? =
        PACKS.asSequence().flatMap { it.models.asSequence() }
            .firstOrNull { it.id == id }
            ?: EMBEDDING_MODEL.takeIf { it.id == id }
            ?: DIARIZATION_MODELS.firstOrNull { it.id == id }

    /** Pack owning [modelId], or null — the text/vision pairing key:
     *  a pack's projector only matches that pack's text model. */
    fun packIdForModel(modelId: String): String? =
        PACKS.firstOrNull { pack -> pack.models.any { it.id == modelId } }?.id
}

/** Human-readable size for UI copy (MB/GB). */
fun formatModelSize(bytes: Long): String {
    val mb = bytes / 1_000_000.0
    return if (mb >= 1000) {
        String.format("%.2f GB", mb / 1000.0)
    } else {
        String.format("%.0f MB", mb)
    }
}
