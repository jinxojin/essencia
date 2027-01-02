package dev.essencia.mobile.models

import android.content.ContentUris
import android.content.Context
import android.content.IntentSender
import android.net.Uri
import android.provider.MediaStore
import androidx.compose.runtime.Stable
import dev.essencia.mobile.openableDisplayName
import dev.essencia.mobile.openableSizeBytes
import dev.essencia.mobile.settings.formatBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_mobile.TransportHandle


/** Free-space headroom required above a download or import size. */
internal const val STORAGE_HEADROOM_BYTES = 50_000_000L

/** Returns true when [availableBytes] holds [declaredSizeBytes] plus
 *  [headroomBytes], or when the provider did not report a size. */
internal fun hasEnoughFreeSpace(
    declaredSizeBytes: Long?,
    availableBytes: Long,
    headroomBytes: Long = STORAGE_HEADROOM_BYTES,
): Boolean {
    if (declaredSizeBytes == null || declaredSizeBytes < 0L) return true
    return availableBytes - headroomBytes >= declaredSizeBytes
}

/** Whisper base catalog id queued by [ModelsController.installStandardTier]
 *  (ADR-0108 phase 3 onboarding entry point): the Lite pack's speech
 *  model (ModelCatalog "whisper-base-q5"). */
internal const val STANDARD_TIER_SPEECH_MODEL_ID = "whisper-base-q5"

/** Import surface a picker card opens (2026-12-23 semantic GGUF
 *  handout): the controller validates the probed kind against the
 *  target and rejects honest mismatches with a pointing message. */
enum class ModelImportTarget { ANY, TEXT_VISION, SPEECH, EMBEDDING }

/** Which half of a two-part GGUF pair an import detected. */
enum class GgufPart { TEXT, VISION }

/** Open companion prompt after a one-part GGUF import: the page
 *  renders it as its pairing sheet until the user imports the
 *  companion file or dismisses. [errorMessage] carries a visible
 *  mismatch/import error inside the sheet (2026-12-23 audit: toasts
 *  hide behind the dialog scrim). */
data class PendingGgufPairPrompt(
    val detectedPart: GgufPart,
    val missingPart: GgufPart,
    val imported: CustomModel,
    val errorMessage: String? = null,
)

/** Display name for a slot ref (catalog id or `custom:<file>`), or
 *  "Not set" — shared by the speech row and file lists. */
internal fun slotDisplayName(ref: String?, customs: List<CustomModel>): String {
    if (ref == null) return "Not set"
    return if (ref.startsWith("custom:")) {
        val fileName = ref.removePrefix("custom:")
        customs.firstOrNull { it.fileName == fileName }?.displayName ?: ref
    } else {
        ModelCatalog.modelById(ref)?.displayName ?: ref
    }
}

/** Blocking disk probes — callers run these on the IO dispatcher. */
internal object ModelsDiskProbe {
    fun isInstalled(model: CatalogModel, modelsDir: File): Boolean {
        val file = File(modelsDir, model.fileName)
        return file.isFile && file.length() == model.sizeBytes
    }

    fun probeInstalledModels(modelsDir: File): Set<String> =
        ModelCatalog.PACKS.asSequence()
            .flatMap { it.models.asSequence() }
            .filter { isInstalled(it, modelsDir) }
            .map { it.id }
            .toSet()

    fun isRefInstalled(ref: String, modelsDir: File, customDir: File): Boolean =
        if (ref.startsWith("custom:")) {
            File(customDir, ref.removePrefix("custom:")).isFile
        } else {
            val model = ModelCatalog.modelById(ref) ?: return false
            isInstalled(model, modelsDir)
        }

    fun missingRefs(
        refs: Set<String>,
        modelsDir: File,
        customDir: File,
    ): Set<String> = refs.filterTo(mutableSetOf()) { ref ->
        !isRefInstalled(ref, modelsDir, customDir)
    }

    /** Ensure [dir] (or an existing ancestor) exists before querying
      *  `usableSpace`: Android returns `0L` for uncreated directories,
      *  which falsely blocked downloads on fresh installs. */
    fun availableStorageBytes(dir: File): Long {
        dir.mkdirs()
        val existing = generateSequence(dir) { it.parentFile }
            .firstOrNull { it.exists() } ?: dir
        return existing.usableSpace
    }
}

/** Total bytes under `filesDir/models` (tabular-mono label via
 *  [formatBytes]); the walk covers a handful of model files. Runs on
 *  the IO dispatcher — never inside composition. */
internal fun modelsDirUsageLabel(context: Context): String {
    val dir = File(context.filesDir, "models")
    val bytes = if (dir.isDirectory) {
        dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    } else {
        0L
    }
    return formatBytes(bytes)
}

/** Mono "Customized"/"Advanced" status beside the Details toggle —
 *  customised when any tuning value differs from the defaults. Reads
 *  SharedPreferences: runs on the IO dispatcher, never in composition. */
internal fun engineDetailsStatusLabel(context: Context): String {
    val config = EngineConfigStore.load(context)
    val tuningCustomised = config != EngineConfig(
        engine = config.engine,
        activeLiteRtPresetId = config.activeLiteRtPresetId,
        tapeKindDefault = config.tapeKindDefault,
        tapeDiarizationEnabled = config.tapeDiarizationEnabled,
    )
    return if (tuningCustomised) "Customized" else "Advanced"
}

/**
 * Immutable snapshot of every value the Local Models cards render.
 * Owned by [ModelsController]; Compose collects the flow and never
 * touches disk or SharedPreferences for model/existence checks.
 */
data class ModelsUiState(
    val selectedPackId: String = ModelCatalog.PACKS.first().id,
    val customs: List<CustomModel> = emptyList(),
    val presets: List<ModelPreset> = emptyList(),
    val activeConfigKey: String = "pack:${ModelCatalog.PACKS.first().id}",
    val installedIds: Set<String> = emptySet(),
    val missingRefs: Set<String> = emptySet(),
    val missingActiveTasks: Set<ModelTask> = emptySet(),
    val activeTextModelReady: Boolean = false,
    /** Active text-model identity for the bench-reset rule:
      *  `pack:<id>`, `preset:<id>`, or `litert:<bundleId>`. */
    val activeTextModelKey: String = "",
    /** File name of the active custom text model, or null when the
      *  active slot resolves to a built-in pack model. */
    val activeTextFileName: String? = null,
    /** Human name of the active speech (Whisper) model, or null. */
    val activeSpeechModelName: String? = null,
    /** Ref of the active speech (Whisper) slot (catalog id or
      *  `custom:<file>`), or null when unset. */
    val activeSpeechRef: String? = null,
    /** Imported/sideloaded `.litertlm` bundles under `models/litert/`. */
    val litertImports: List<LiteRtImportedModel> = emptyList(),
    /** Built-in Gemma 4 E2B bundle downloaded at its pinned size. */
    val litertBuiltinInstalled: Boolean = false,
    val litertDownloading: Boolean = false,
    val litertProgress: Float = 0f,
    /** Opt-in OpenAI-compatible custom endpoint (non-secret fields;
     *  API key stays in Android Keystore via [CustomEndpointStore]). */
    val customEndpoint: CustomEndpointConfig = CustomEndpointConfig(),
    val customEndpointHasApiKey: Boolean = false,
    /** Standalone embedding model (ADR-0109 phase 3): the verified
      *  file is installed, its own download channel, and honest index
      *  counts from the core (null when the workspace is closed or the
      *  stats probe failed — never fabricated). */
    val embeddingInstalled: Boolean = false,
    /** Built-in E5 file present at its pinned size (independent of the
     *  active selection — a custom semantic model can be active while
     *  the built-in is absent). */
    val embeddingBuiltinInstalled: Boolean = false,
    /** Active semantic embedding ref (catalog id or `custom:<file>`). */
    val activeEmbeddingRef: String = ModelCatalog.EMBEDDING_MODEL.id,
    val embeddingDownloading: Boolean = false,
    val embeddingProgress: Float = 0f,
    val embeddingIndexedCount: Long? = null,
    val embeddingTotalCount: Long? = null,
    /** Standalone opt-in speaker diarization models (ADR-0112) — now
     *  resolved through the shared built-in/custom ONNX helper (Pass 1.7). */
    val diarizationInstalled: Boolean = false,
    val diarizationDownloading: Boolean = false,
    val diarizationProgress: Float = 0f,
    val diarizationError: String? = null,
    val tapeDiarizationEnabled: Boolean = false,
    /** Active speaker-model source (`BuiltIn` or `Custom` ONNX). */
    val speakerModelMode: SpeakerModelMode = SpeakerModelMode.BuiltIn,
    /** Persisted metadata for imported custom speaker ONNX slots. */
    val customSpeakerSegmentation: CustomSpeakerModel? = null,
    val customSpeakerEmbedding: CustomSpeakerModel? = null,
    val customSpeakerSegmentationPresent: Boolean = false,
    val customSpeakerEmbeddingPresent: Boolean = false,
    /** Built-in catalog speaker files present at pinned sizes (distinct
     *  from [diarizationInstalled], which can be true via custom files). */
    val builtinSpeakerModelsInstalled: Boolean = false,
    /** Open two-part GGUF companion prompt (2026-12-23): the page
     *  renders it as the pairing sheet; null when none is open. */
    val pendingGgufPairPrompt: PendingGgufPairPrompt? = null,
    val pendingDeleteCustom: CustomModel? = null,
    val pendingConsentCustom: CustomModel? = null,
    val downloadingId: String? = null,
    val downloadProgress: Float = 0f,
    val benchRunning: Boolean = false,
    val benchSummary: String? = null,
    val showImportedFiles: Boolean = false,
    val message: String? = null,
    val messageIsError: Boolean = false,
    /** Total `filesDir/models` usage label — computed on [ModelsController.ioDispatcher]
      *  inside [ModelsController.refreshInstalledModels], never in composition. */
    val modelDirUsageLabel: String = "",
    /** Mono "Customized"/"Advanced" status for the engine Details toggle —
      *  computed on the IO dispatcher like [modelDirUsageLabel]. */
    val detailsStatusLabel: String = "Advanced",
) {
    /** Shared Pass 1.7 readiness alias — same single source of truth as
     *  [diarizationInstalled]. */
    val speakerModelsReady: Boolean
        get() = diarizationInstalled

    /** Live download readout for a single progress chrome: the built-in
     *  LiteRT bundle download wins when multiple channels are somehow
     *  live, then the embedding model, else the queued model download. Null when nothing downloads.
     *  Pure snapshot derivation — never disk IO. */
    val activeDownloadProgress: Float?
        get() = when {
            litertDownloading -> litertProgress
            embeddingDownloading -> embeddingProgress
            diarizationDownloading -> diarizationProgress
            downloadingId != null -> downloadProgress
            else -> null
        }

    /** Display name of whatever [activeDownloadProgress] tracks (the
     *  LiteRT bundle label, the embedding model's display name, speaker
     *  models, then the catalog display name with the raw id fallback);
     *  null when nothing downloads. */
    val activeDownloadLabel: String?
        get() = when {
            litertDownloading -> LiteRtPreset.LABEL
            embeddingDownloading -> ModelCatalog.EMBEDDING_MODEL.displayName
            diarizationDownloading -> "Speaker models"
            downloadingId != null ->
                ModelCatalog.modelById(downloadingId)?.displayName ?: downloadingId
            else -> null
        }
}

/**
 * Applies a configuration switch and re-reads the per-config bench
 * summary from the registry. Pure snapshot transition so the reset
 * rules stay unit-testable.
 */
internal fun ModelsUiState.withConfigRefresh(
    activeConfigKey: String,
    benchSummary: String?,
    selectedPackId: String = this.selectedPackId,
    customs: List<CustomModel> = this.customs,
): ModelsUiState = copy(
    selectedPackId = selectedPackId,
    activeConfigKey = activeConfigKey,
    benchSummary = benchSummary,
    customs = customs,
)

/** Guard shared by the UI state and [ModelsController.maybeAutoBench]. */
internal fun ModelsUiState.canAutoBench(hasTransport: Boolean): Boolean =
    !benchRunning && benchSummary == null && hasTransport

