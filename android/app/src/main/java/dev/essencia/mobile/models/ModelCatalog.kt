package dev.essencia.mobile.models

/**
 * Preset model packs (ADR-0008): **Lite** and **Standard**, mirroring
 * the desktop app's preset definitions
 * (`open-essential/src/integrations/ai/catalog.rs`) so a model
 * downloaded on one platform is the same artifact on the other:
 *
 * - **Lite** — desktop Lite: Qwen 3.5 0.8B Q4_K_M + fp16 vision
 *   projector + Whisper base Q5_1 (~797 MB). Runs on modest phones.
 * - **Standard** — Qwen 3.5 2B Q4_K_M + its fp16 vision projector +
 *   Whisper small Q5_1 (~2.1 GB). Better text/vision quality and a
 *   step up in transcription accuracy over Lite's Whisper base.
 *
 * Metadata (URL, size, SHA-256, license) is taken from each model's
 * official Hugging Face repo API record at catalog build time — never
 * guessed. Files download from the model's public host at user
 * request; no model bytes ship inside our APK or releases.
 */
enum class ModelTask { TEXT, SPEECH, VISION }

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
    val description: String,
    val models: List<CatalogModel>,
) {
    fun forTask(task: ModelTask): CatalogModel? = models.firstOrNull { it.task == task }
    val totalSizeBytes: Long get() = models.sumOf { it.sizeBytes }
}

object ModelCatalog {
    const val CATALOG_VERSION = 2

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
            description = "Same models as Essencia Desktop's Lite preset: " +
                "Qwen 3.5 0.8B + vision projector + Whisper base. Smallest downloads.",
            models = listOf(
                CatalogModel(
                    id = "qwen3.5-0.8b-q4",
                    task = ModelTask.TEXT,
                    displayName = "Qwen 3.5 0.8B Q4_K_M (GGUF)",
                    downloadUrl = "https://huggingface.co/unsloth/Qwen3.5-0.8B-GGUF" +
                        "/resolve/main/Qwen3.5-0.8B-Q4_K_M.gguf",
                    sourceUrl = "https://huggingface.co/unsloth/Qwen3.5-0.8B-GGUF",
                    sha256 = "bd258782e35f7f458f8aced1adc053e6e92e89bc735ba3be89d38a06121dc517",
                    sizeBytes = 532_517_120,
                    licenseLabel = "Apache-2.0",
                    fileName = "Qwen3.5-0.8B-Q4_K_M.gguf",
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
            description = "Qwen 3.5 2B Q4_K_M + its vision projector + " +
                "Whisper small. Better text/vision quality and transcription accuracy.",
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

    fun modelById(id: String): CatalogModel? =
        PACKS.asSequence().flatMap { it.models.asSequence() }.firstOrNull { it.id == id }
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
