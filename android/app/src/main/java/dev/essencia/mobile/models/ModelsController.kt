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

/**
 * State holder for the Local Models cards (embedded Settings > Local
 * Models). Owns download queues, engine checks, custom import/MediaStore
 * deletion, and all disk existence probes. Disk checks always run on
 * [ioDispatcher] and land in the immutable [ModelsUiState] snapshot.
 */
@Stable
class ModelsController(
    context: Context,
    private val scope: CoroutineScope,
    /** Live transport getter (the scaffold owns the null -> opened
     *  workspace transition): read at bench time, never captured once
     *  by a remembered controller. */
    private val transport: () -> TransportHandle?,
    /** Live core handle getter for the embedding-index stats
      *  (ADR-0109 phase 3): read on [ioDispatcher] during refresh; a
      *  null handle keeps the counts honestly unset. */
    private val core: () -> CoreHandle? = { null },
    private val onActiveConfigChange: () -> Unit,
    /** Embedding-model delete landed (review nit 8, ADR-0109 §3): the
      *  scaffold clears the indexer's query-vector LRU so stale vectors
      *  never serve a re-downloaded model's queries. */
    private val onEmbeddingDeleted: () -> Unit = {},
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val appContext = context.applicationContext
    private val registry = ModelRegistry(appContext)
    private val modelsDir = File(appContext.filesDir, "models")
    private val customDir = File(modelsDir, "custom")
    private val cancelFlag = AtomicBoolean(false)

    private val _state = MutableStateFlow(
        ModelsUiState(
            selectedPackId = registry.selectedPackId,
            customs = registry.customs(),
            presets = registry.presets(),
            activeConfigKey = registry.activeConfigKey,
            benchSummary = registry.benchSummary,
            activeTextModelKey = currentTextModelKey(),
            activeSpeechRef = registry.slotRef(ModelTask.SPEECH),
            activeSpeechModelName = registry.slotRef(ModelTask.SPEECH)?.let {
                slotDisplayName(it, registry.customs())
            },
            activeEmbeddingRef = registry.activeEmbeddingRef
                ?: ModelCatalog.EMBEDDING_MODEL.id,
            // Disk-backed speaker state lands through refreshInstalledModels()
            // on the IO dispatcher; construction stays free of file I/O.
            speakerModelMode = registry.speakerModelMode,
            customSpeakerSegmentation =
                registry.customSpeakerModel(SpeakerModelSlot.Segmentation),
            customSpeakerEmbedding =
                registry.customSpeakerModel(SpeakerModelSlot.Embedding),
            tapeDiarizationEnabled = EngineConfigStore.loadTapeDiarizationEnabled(appContext),
        ),
    )
    val state: StateFlow<ModelsUiState> = _state.asStateFlow()

    private data class DiskSnapshot(
        val installedIds: Set<String>,
        val missingRefs: Set<String>,
        val missingActiveTasks: Set<ModelTask>,
        val activeTextModelReady: Boolean,
    )

    /**
     * Snapshot of catalog model ids present on disk right now (file
     * exists at the catalog size). Runs on [ioDispatcher].
     */
    suspend fun probeInstalledModels(): Set<String> = withContext(ioDispatcher) {
        ModelsDiskProbe.probeInstalledModels(modelsDir)
    }

    /**
     * Re-probes model files on [ioDispatcher]. Invoked at initial
     * composition and after every action that changes files or slots.
     */
    fun refreshInstalledModels() {
        scope.launch {
            val installed = probeInstalledModels()
            val snapshot = withContext(ioDispatcher) {
                val refs = buildSet {
                    registry.presets().forEach { preset ->
                        ModelTask.entries.forEach { task ->
                            preset.refFor(task)?.let { add(it) }
                        }
                    }
                    ModelTask.entries.forEach { task ->
                        registry.slotRef(task)?.let { add(it) }
                    }
                }
                DiskSnapshot(
                    installedIds = installed,
                    missingRefs = ModelsDiskProbe.missingRefs(refs, modelsDir, customDir),
                    missingActiveTasks = ModelTask.entries.filterTo(mutableSetOf()) {
                        registry.isSlotMissing(it)
                    },
                    activeTextModelReady =
                        registry.resolvedModelPath(ModelTask.TEXT) != null,
                )
            }
            val litert = withContext(ioDispatcher) {
                val modelFile = LiteRtPreset.modelFile(modelsDir)
                Triple(
                    LiteRtImport.scanImported(modelsDir),
                    modelFile.isFile && modelFile.length() == LiteRtPreset.SIZE_BYTES,
                    registry.slotRef(ModelTask.SPEECH),
                )
            }
            // Embedding model (ADR-0109 phase 3, extended 2026-12-23):
            // built-in file probe, the active semantic ref (built-in or
            // custom), its honest install state, and index counts from
            // the core — all off the composition thread. A closed
            // workspace keeps the counts null; nothing is fabricated.
            val embedding = withContext(ioDispatcher) {
                val builtinInstalled =
                    ModelsDiskProbe.isInstalled(ModelCatalog.EMBEDDING_MODEL, modelsDir)
                val activeRef = registry.activeEmbeddingRef
                    ?: ModelCatalog.EMBEDDING_MODEL.id
                val activeReady =
                    registry.resolvedModelPath(ModelTask.EMBEDDING) != null
                val stats = if (activeReady) {
                    runCatching {
                        core()?.embeddingIndexStats(activeRef)
                    }.getOrNull()
                } else {
                    null
                }
                Triple(builtinInstalled, activeRef, activeReady) to stats
            }
            // Storage + engine-detail labels: filesystem walk and
            // SharedPreferences read, off the composition thread.
            val labels = withContext(ioDispatcher) {
                modelsDirUsageLabel(appContext) to engineDetailsStatusLabel(appContext)
            }
            val endpoint = withContext(ioDispatcher) {
                CustomEndpointStore.load(appContext) to CustomEndpointStore.hasApiKey(appContext)
            }
            val diarization = withContext(ioDispatcher) {
                val speaker = registry.speakerModelSnapshot()
                val installed = speaker.resolved != null
                val persistedEnabled = EngineConfigStore.loadTapeDiarizationEnabled(appContext)
                // Honesty rule (ADR-0112 + Pass 1.7): missing resolved
                // models always turn Identify speakers OFF.
                val effectiveEnabled = if (!installed && persistedEnabled) {
                    EngineConfigStore.saveTapeDiarizationEnabled(appContext, false)
                    false
                } else {
                    persistedEnabled
                }
                speaker to effectiveEnabled
            }
            val activeKey = currentTextModelKey()
            val textReady = if (activeKey == "endpoint") {
                endpoint.first.isConfigured
            } else {
                snapshot.activeTextModelReady
            }
            _state.update {
                it.copy(
                    installedIds = snapshot.installedIds,
                    missingRefs = snapshot.missingRefs,
                    missingActiveTasks = snapshot.missingActiveTasks,
                    activeTextModelReady = textReady,
                    presets = registry.presets(),
                    litertImports = litert.first,
                    litertBuiltinInstalled = litert.second,
                    customEndpoint = endpoint.first,
                    customEndpointHasApiKey = endpoint.second,
                    embeddingBuiltinInstalled = embedding.first.first,
                    activeEmbeddingRef = embedding.first.second,
                    embeddingInstalled = embedding.first.third,
                    embeddingIndexedCount = embedding.second?.indexedCount,
                    embeddingTotalCount = embedding.second?.totalActiveCount,
                    diarizationInstalled = diarization.first.resolved != null,
                    speakerModelMode = diarization.first.mode,
                    customSpeakerSegmentation = diarization.first.customSegmentation,
                    customSpeakerEmbedding = diarization.first.customEmbedding,
                    customSpeakerSegmentationPresent =
                        diarization.first.customSegmentationPresent,
                    customSpeakerEmbeddingPresent =
                        diarization.first.customEmbeddingPresent,
                    builtinSpeakerModelsInstalled = diarization.first.builtinInstalled,
                    tapeDiarizationEnabled = diarization.second,
                    activeSpeechRef = litert.third,
                    activeSpeechModelName = litert.third?.let {
                        slotDisplayName(it, registry.customs())
                    },
                    activeTextModelKey = activeKey,
                    activeTextFileName = registry.resolvedModelPath(ModelTask.TEXT)
                        ?.let { File(it).name },
                    modelDirUsageLabel = labels.first,
                    detailsStatusLabel = labels.second,
                )
            }
        }
    }

    // -- Snapshot-derived helpers (no disk IO) ---------------------------

    fun isPackActive(packId: String): Boolean =
        state.value.activeTextModelKey == "pack:$packId"

    /** "In: Big (text), Quiet (speech)" — or "Not in any preset".
     *  Semantic GGUFs read their standalone slot instead (2026-12-23
     *  audit): they never live in a preset. */
    fun usedByLine(custom: CustomModel): String {
        val ref = ModelRegistry.customRef(custom.fileName)
        if (custom.kind == CustomModelKind.GGUF_EMBEDDING) {
            return if (state.value.activeEmbeddingRef == ref) {
                "Active semantic model"
            } else {
                "Unused"
            }
        }
        if (custom.kind == CustomModelKind.WHISPER_BIN &&
            state.value.activeSpeechRef == ref
        ) {
            return "Active speech model"
        }
        val hits = state.value.presets.flatMap { preset ->
            ModelTask.entries.mapNotNull { task ->
                if (preset.refFor(task) == ref) {
                    "${preset.name} (${task.name.lowercase()})"
                } else {
                    null
                }
            }
        }
        return if (hits.isEmpty()) {
            if (custom.kind == CustomModelKind.WHISPER_BIN) "Unused" else "Not in any preset"
        } else {
            "In: ${hits.joinToString(", ")}"
        }
    }

    // -- State transitions ------------------------------------------------

    fun setMessage(text: String?, isError: Boolean = false) {
        _state.update { it.copy(message = text, messageIsError = isError) }
    }

    fun clearMessage() {
        setMessage(null)
    }

    fun toggleShowImportedFiles() {
        _state.update { it.copy(showImportedFiles = !it.showImportedFiles) }
    }

    fun requestDeleteCustom(custom: CustomModel?) {
        _state.update { it.copy(pendingDeleteCustom = custom) }
    }

    /** Clears the open two-part GGUF companion prompt (2026-12-23). */
    fun dismissGgufPairPrompt() {
        _state.update { it.copy(pendingGgufPairPrompt = null) }
    }

    /** Clears an inline mismatch error on the open GGUF companion prompt. */
    fun clearGgufPairPromptError() {
        _state.update { current ->
            current.copy(
                pendingGgufPairPrompt = current.pendingGgufPairPrompt?.copy(errorMessage = null),
            )
        }
    }

    /** Clears a speaker-model error displayed inside the picker sheet. */
    fun clearDiarizationError() {
        _state.update { it.copy(diarizationError = null) }
    }

    fun cancelDownloads() {
        cancelFlag.set(true)
    }

    // -- Engine routing (auto, 2026-12-20) --------------------------------

    /** Active text-model identity for the bench-reset rule: the
      *  LiteRT bundle when the experimental engine is persisted,
      *  otherwise the registry config key. */
    private fun currentTextModelKey(): String {
        val engineConfig = EngineConfigStore.load(appContext)
        return when (engineConfig.engine) {
            InferenceEngine.LITERT_EXPERIMENTAL ->
                "litert:${engineConfig.activeLiteRtPresetId}"
            InferenceEngine.CUSTOM_ENDPOINT -> "endpoint"
            InferenceEngine.LLAMA_STABLE -> registry.activeConfigKey
        }
    }

    /** Bench-reset rule (2026-12-20): calibration (summary, backend,
      *  threads pair) is cleared only when the active text model
      *  actually changes; a no-op re-select of the same model keeps it. */
    private fun resetBenchCalibrationIfNeeded(previousKey: String, nextKey: String) {
        if (previousKey.isEmpty() || previousKey == nextKey) return
        registry.benchSummary = null
        registry.benchBackend = null
        registry.benchThreads = 0
        registry.benchThreadsBatch = 0
    }

    /** Activate the Lite tier (built-in GGUF pack). No-op when it is
      *  already active — the bench calibration survives a no-op
      *  re-select; a real switch resets it and auto-downloads missing
      *  ingredients (ADR-0032). GGUF routes to llama.cpp (Stable). */
    fun usePack(pack: ModelPack) {
        val newKey = "pack:${pack.id}"
        if (state.value.activeTextModelKey == newKey && registry.isPackActive(pack.id)) {
            refreshInstalledModels()
            return
        }
        val previousKey = state.value.activeTextModelKey
        registry.selectedPackId = pack.id
        EngineConfigStore.routeEngineForModelFile(appContext, packFileName(pack))
        resetBenchCalibrationIfNeeded(previousKey, newKey)
        _state.update {
            it.withConfigRefresh(
                activeConfigKey = registry.activeConfigKey,
                benchSummary = registry.benchSummary,
                selectedPackId = pack.id,
            ).copy(activeTextModelKey = newKey)
        }
        onActiveConfigChange()
        scope.launch {
            val missing = withContext(ioDispatcher) {
                pack.models.filter { !ModelsDiskProbe.isInstalled(it, modelsDir) }
            }
            if (missing.isNotEmpty()) {
                startDownloads(missing, "${pack.displayName} pack is ready.")
            } else {
                maybeAutoBench()
            }
            refreshInstalledModels()
        }
    }

    /** Built-in text model file name of a pack (routing key). */
    private fun packFileName(pack: ModelPack): String =
        pack.forTask(ModelTask.TEXT)?.fileName ?: ""

    /** Activate the Lite tier from onboarding (ADR-0108 phase 4 fix):
      *  [usePack] no-ops when pack:lite is already the fresh-install
      *  default, which silently dropped Step 1's download — this entry
      *  point always queues the pack's missing files. Same routing and
      *  calibration rules as [usePack]: a real switch resets the bench
      *  calibration, an already-active Lite tier keeps it. */
    fun installLiteTier() {
        val pack = ModelCatalog.packById("lite") ?: return
        val newKey = "pack:${pack.id}"
        val previousKey = state.value.activeTextModelKey
        registry.selectedPackId = pack.id
        EngineConfigStore.routeEngineForModelFile(appContext, packFileName(pack))
        resetBenchCalibrationIfNeeded(previousKey, newKey)
        _state.update {
            it.withConfigRefresh(
                activeConfigKey = registry.activeConfigKey,
                benchSummary = registry.benchSummary,
                selectedPackId = pack.id,
            ).copy(activeTextModelKey = newKey)
        }
        onActiveConfigChange()
        scope.launch {
            val missing = withContext(ioDispatcher) {
                pack.models.filter { !ModelsDiskProbe.isInstalled(it, modelsDir) }
            }
            if (missing.isNotEmpty()) {
                startDownloads(missing, "${pack.displayName} pack is ready.")
            } else {
                maybeAutoBench()
            }
            refreshInstalledModels()
        }
    }

    /** One-tap Lite text pick from the picker's download section
     *  (2026-12-23): activate `pack:lite` (routing to llama.cpp, bench
     *  reset on a real switch), then download the missing non-speech
     *  Lite files or auto-bench when everything is on disk. */
    fun selectAndDownloadLiteText() {
        val pack = ModelCatalog.packById("lite") ?: return
        val newKey = "pack:${pack.id}"
        val previousKey = state.value.activeTextModelKey
        registry.selectedPackId = pack.id
        EngineConfigStore.routeEngineForModelFile(appContext, packFileName(pack))
        resetBenchCalibrationIfNeeded(previousKey, newKey)
        _state.update {
            it.withConfigRefresh(
                activeConfigKey = registry.activeConfigKey,
                benchSummary = registry.benchSummary,
                selectedPackId = pack.id,
            ).copy(activeTextModelKey = newKey)
        }
        onActiveConfigChange()
        scope.launch {
            val missing = withContext(ioDispatcher) {
                pack.models.filter {
                    it.task != ModelTask.SPEECH &&
                        !ModelsDiskProbe.isInstalled(it, modelsDir)
                }
            }
            if (missing.isNotEmpty()) {
                startDownloads(missing, "Lite pack is ready.")
            } else {
                maybeAutoBench()
            }
            refreshInstalledModels()
        }
    }

    /** Activate the Standard tier: the built-in Gemma 4 E2B bundle.
      *  Persists the LiteRT-LM engine + built-in bundle selection via
      *  the deterministic router; the registry config (llama fallback
      *  path) stays untouched. No-op on re-select. */
    fun useRecommendedTier() = useLitertBundle(LiteRtPreset.ID)

    /** One-tap Standard tier (ADR-0108 phase 3 onboarding entry point):
     *  activates the Standard bundle, downloads the built-in bundle
     *  when missing, then downloads the Lite pack's Whisper base when
     *  missing — strictly sequential (ADR-0032 one-at-a-time) so both
     *  progress channels stay honest. An already-running download is
     *  left intact and the remainder of the tier is skipped for this
     *  call (the onboarding surface gates its button while busy). */
    fun installStandardTier() {
        useRecommendedTier()
        scope.launch {
            // Live probe, not the snapshot flag (ADR-0108 phase 4 fix):
            // refreshInstalledModels is async, so the state can lag the
            // disk — a bundle already at its exact pinned size must skip
            // the download.
            val bundleInstalled = withContext(ioDispatcher) {
                val file = LiteRtPreset.modelFile(modelsDir)
                file.isFile && file.length() == LiteRtPreset.SIZE_BYTES
            }
            if (!bundleInstalled) {
                val litertJob = downloadLitertBuiltin() ?: return@launch
                litertJob.join()
                // Never chain Whisper (or announce "Standard tier is
                // ready.") if the bundle download was cancelled, failed,
                // or left anything but the exact-size bundle on disk.
                val bundleReady = !cancelFlag.get() &&
                    withContext(ioDispatcher) {
                        val file = LiteRtPreset.modelFile(modelsDir)
                        file.isFile && file.length() == LiteRtPreset.SIZE_BYTES
                    }
                if (!bundleReady) return@launch
            }
            val whisper = ModelCatalog.modelById(STANDARD_TIER_SPEECH_MODEL_ID)
                ?: return@launch
            val whisperInstalled = withContext(ioDispatcher) {
                ModelsDiskProbe.isInstalled(whisper, modelsDir)
            }
            if (whisperInstalled) return@launch
            startDownloads(listOf(whisper), "Standard tier is ready.")
        }
    }

    /** Activate a `.litertlm` bundle (built-in id or an imported
      *  file name) as the text model: engine routes to LiteRT-LM
      *  (Experimental) and [EngineConfig.activeLiteRtPresetId] points
      *  at the bundle. No-op on re-select of the same bundle. */
    fun useLitertBundle(bundleId: String) {
        val newKey = "litert:$bundleId"
        if (state.value.activeTextModelKey == newKey) {
            refreshInstalledModels()
            return
        }
        val previousKey = state.value.activeTextModelKey
        EngineConfigStore.routeEngineForModelFile(
            appContext,
            if (bundleId == LiteRtPreset.ID) LiteRtPreset.FILE_NAME else bundleId,
        )
        resetBenchCalibrationIfNeeded(previousKey, newKey)
        _state.update { it.copy(activeTextModelKey = newKey) }
        onActiveConfigChange()
        refreshInstalledModels()
    }

    /** Activate a custom text model file. `.litertlm` routes through
      *  [useLitertBundle]; a GGUF activates (or reuses) a preset whose
      *  text slot points at the imported file and routes to llama.cpp
      *  (Stable). No-op when that file is already the active text
      *  model — the bench calibration survives. */
    fun useCustomTextFile(fileName: String) {
        if (LiteRtImport.isLitertFile(fileName)) {
            useLitertBundle(fileName)
            return
        }
        val current = state.value
        if (current.activeTextModelKey.startsWith("preset:") &&
            current.activeTextFileName == fileName
        ) {
            refreshInstalledModels()
            return
        }
        val ref = ModelRegistry.customRef(fileName)
        val preset = registry.presets().firstOrNull { it.textRef == ref }
            ?: ModelPreset(
                id = java.util.UUID.randomUUID().toString(),
                name = uniquePresetName(fileName.substringBeforeLast('.', fileName)),
                textRef = ref,
                // Keep the active Whisper pick (2026-12-23): switching
                // to a custom text GGUF never wipes the speech slot.
                speechRef = registry.slotRef(ModelTask.SPEECH),
                visionRef = null,
            ).also { registry.addPreset(it) }
        val previousKey = current.activeTextModelKey
        val newKey = "preset:${preset.id}"
        registry.activatePreset(preset.id)
        EngineConfigStore.routeEngineForModelFile(appContext, fileName)
        resetBenchCalibrationIfNeeded(previousKey, newKey)
        _state.update {
            it.withConfigRefresh(
                activeConfigKey = registry.activeConfigKey,
                benchSummary = registry.benchSummary,
            ).copy(activeTextModelKey = newKey)
        }
        onActiveConfigChange()
        maybeAutoBench()
        refreshInstalledModels()
    }

    /** Preset names are unique (registry rule): append -2, -3, … */
    private fun uniquePresetName(base: String): String {
        val existing = registry.presets().map { it.name }.toSet()
        if (base !in existing) return base
        var counter = 2
        while ("$base-$counter" in existing) counter++
        return "$base-$counter"
    }

    /** Persist and activate the opt-in OpenAI-compatible custom endpoint.
     *  When [clearApiKey] is true the stored key is deleted; otherwise a
     *  non-blank [apiKey] replaces it and a null/blank value keeps the
     *  existing saved key untouched. */
    fun useCustomEndpoint(
        config: CustomEndpointConfig,
        apiKey: String? = null,
        clearApiKey: Boolean = false,
    ) {
        val previousKey = currentTextModelKey()
        CustomEndpointStore.save(appContext, config)
        if (clearApiKey) {
            CustomEndpointStore.clearApiKey(appContext)
        } else if (!apiKey.isNullOrBlank()) {
            CustomEndpointStore.saveApiKey(appContext, apiKey)
        }
        val current = EngineConfigStore.load(appContext)
        EngineConfigStore.save(
            appContext,
            current.copy(engine = InferenceEngine.CUSTOM_ENDPOINT),
        )
        resetBenchCalibrationIfNeeded(previousKey, "endpoint")
        onActiveConfigChange()
        refreshInstalledModels()
    }

    /** Activate a Whisper model for transcription (Speech card) or
      *  pass `null` to turn speech off, without mutating the active
      *  pack/preset or text bench calibration. */
    fun useSpeechModel(ref: String?) {
        registry.setActiveSpeechRef(ref)
        _state.update {
            it.copy(
                activeSpeechRef = ref,
                activeSpeechModelName = ref?.let { r ->
                    slotDisplayName(r, registry.customs())
                },
            )
        }
        onActiveConfigChange()
        refreshInstalledModels()
    }

    // -- Semantic (embedding) selection (2026-12-23) ----------------------

    /** Absolute path of the active semantic model file, or null when
     *  its slot is unset or the file is missing. */
    fun resolvedEmbeddingModelPath(): String? =
        registry.resolvedModelPath(ModelTask.EMBEDDING)

    /** Activate a semantic embedding ref (catalog id or
     *  `custom:<fileName>`): drops the resident embedder and the
     *  query-vector LRU so no stale vector serves the new model
     *  (ADR-0011/0109 §4 RAM honesty). */
    fun useEmbeddingModel(ref: String) {
        registry.activeEmbeddingRef = ref
        // Never fails (no-op in pure builds): the resident embedder of
        // the previous model must not keep serving after a switch.
        uniffi.essencia_mobile.unloadEmbeddingEngine()
        onEmbeddingDeleted()
        _state.update { it.copy(activeEmbeddingRef = ref) }
        refreshInstalledModels()
    }

    /** One-tap built-in semantic pick: activate the catalog E5 model
     *  and start its download when missing. */
    fun selectAndDownloadEmbeddingBuiltin() {
        useEmbeddingModel(ModelCatalog.EMBEDDING_MODEL.id)
        downloadEmbedding()
    }

    // -- Downloads ---------------------------------------------------------

    /**
     * Downloads [queue] sequentially in one foreground coroutine
     * (ADR-0032): one model at a time so progress/cancel stay honest,
     * the free-space guard runs before each file, and a failure or
     * cancel stops the rest of the queue.
     */
    fun startDownloads(queue: List<CatalogModel>, completionMessage: String?) {
        if (_state.value.downloadingId != null || _state.value.embeddingDownloading ||
            _state.value.litertDownloading || queue.isEmpty()
        ) {
            return
        }
        cancelFlag.set(false)
        _state.update {
            it.copy(downloadingId = queue.first().id, downloadProgress = 0f)
        }
        scope.launch {
            var completedAll = true
            try {
                for (model in queue) {
                    if (cancelFlag.get()) {
                        setMessage("Download cancelled.")
                        completedAll = false
                        break
                    }
                    val needed = withContext(ioDispatcher) {
                        (
                            model.sizeBytes -
                                File(modelsDir, model.fileName + ".part").length()
                            ).coerceAtLeast(0L)
                    }
                    val usableSpace = withContext(ioDispatcher) {
                        ModelsDiskProbe.availableStorageBytes(modelsDir)
                    }
                    if (usableSpace < needed + 50_000_000L) {
                        setMessage(
                            "Not enough free space on this phone " +
                                "for ${model.displayName}.",
                            isError = true,
                        )
                        completedAll = false
                        break
                    }
                    _state.update {
                        it.copy(downloadingId = model.id, downloadProgress = 0f)
                    }
                    withContext(ioDispatcher) {
                        ModelDownloader.download(
                            url = model.downloadUrl,
                            dest = File(modelsDir, model.fileName),
                            expectedSha256 = model.sha256,
                            expectedSizeBytes = model.sizeBytes,
                            isCancelled = { cancelFlag.get() },
                            onProgress = { downloaded, total ->
                                if (total > 0) {
                                    val progress =
                                        (downloaded.toFloat() / total.toFloat())
                                            .coerceIn(0f, 1f)
                                    _state.update { it.copy(downloadProgress = progress) }
                                }
                            },
                        )
                    }
                    refreshInstalledModels()
                }
                if (completedAll) {
                    setMessage(
                        completionMessage ?: "Installed ${queue.last().displayName}.",
                    )
                    if (completionMessage != null) maybeAutoBench()
                }
            } catch (e: CancellationException) {
                setMessage("Download cancelled.")
            } catch (e: Exception) {
                setMessage(e.message ?: "download failed", isError = true)
            } finally {
                _state.update { it.copy(downloadingId = null) }
                refreshInstalledModels()
            }
        }
    }

    fun startDownload(model: CatalogModel) {
        startDownloads(listOf(model), null)
    }

    /** Download the built-in Gemma 4 E2B bundle: checksum-verified,
      *  `.part` + resume, honest progress (the retired experimental
      *  card's exact download chrome). Returns the download job so
      *  sequential callers ([installStandardTier]) can join it, or
      *  null when a bundle download is already running. */
    fun downloadLitertBuiltin(): Job? {
        if (_state.value.litertDownloading || _state.value.embeddingDownloading ||
            _state.value.downloadingId != null
        ) {
            return null
        }
        cancelFlag.set(false)
        _state.update { it.copy(litertDownloading = true, litertProgress = 0f) }
        val modelFile = LiteRtPreset.modelFile(modelsDir)
        return scope.launch {
            try {
                val needed = withContext(ioDispatcher) {
                    (
                        LiteRtPreset.SIZE_BYTES -
                            File(
                                modelFile.parentFile,
                                LiteRtPreset.FILE_NAME + ".part",
                            ).length()
                        ).coerceAtLeast(0L)
                }
                val usable = withContext(ioDispatcher) {
                    ModelsDiskProbe.availableStorageBytes(modelsDir)
                }
                if (usable < needed + 50_000_000L) {
                    setMessage(
                        "Not enough free space on this phone " +
                            "for ${LiteRtPreset.LABEL}.",
                        isError = true,
                    )
                    return@launch
                }
                withContext(ioDispatcher) {
                    ModelDownloader.download(
                        url = LiteRtPreset.DOWNLOAD_URL,
                        dest = modelFile,
                        expectedSha256 = LiteRtPreset.SHA256,
                        expectedSizeBytes = LiteRtPreset.SIZE_BYTES,
                        isCancelled = { cancelFlag.get() },
                        onProgress = { downloadedBytes, total ->
                            if (total > 0) {
                                _state.update {
                                    it.copy(
                                        litertProgress = (downloadedBytes.toFloat() /
                                            total.toFloat()).coerceIn(0f, 1f),
                                    )
                                }
                            }
                        },
                    )
                }
                setMessage("Installed ${LiteRtPreset.LABEL}.")
            } catch (e: CancellationException) {
                setMessage("Download cancelled.")
            } catch (e: Exception) {
                setMessage(e.message ?: "download failed", isError = true)
            } finally {
                _state.update { it.copy(litertDownloading = false) }
                refreshInstalledModels()
            }
        }
    }

    /** Delete the built-in Gemma 4 E2B bundle file (the retired
      *  experimental card's Delete action, unchanged semantics). */
    fun deleteLitertBuiltin() {
        scope.launch {
            withContext(ioDispatcher) { LiteRtPreset.modelFile(modelsDir).delete() }
            setMessage("Deleted ${LiteRtPreset.LABEL}.")
            refreshInstalledModels()
        }
    }

    /** Download the standalone embedding model (ADR-0109 phase 3):
      *  the same checksum-verified `.part` + resume path as every other
      *  catalog file, on its own progress channel (LiteRT-style). The
      *  shared [cancelFlag] cancels it via [cancelDownloads]; a queued
      *  pack download or a live bundle download blocks the start so the
      *  ADR-0032 one-at-a-time invariant holds across all three
      *  channels. */
    fun downloadEmbedding() {
        if (_state.value.embeddingDownloading || _state.value.downloadingId != null ||
            _state.value.litertDownloading
        ) {
            return
        }
        val model = ModelCatalog.EMBEDDING_MODEL
        cancelFlag.set(false)
        _state.update { it.copy(embeddingDownloading = true, embeddingProgress = 0f) }
        scope.launch {
            try {
                val needed = withContext(ioDispatcher) {
                    (
                        model.sizeBytes -
                            File(modelsDir, model.fileName + ".part").length()
                        ).coerceAtLeast(0L)
                }
                val usable = withContext(ioDispatcher) {
                    ModelsDiskProbe.availableStorageBytes(modelsDir)
                }
                if (usable < needed + 50_000_000L) {
                    setMessage(
                        "Not enough free space on this phone for ${model.displayName}.",
                        isError = true,
                    )
                    return@launch
                }
                withContext(ioDispatcher) {
                    ModelDownloader.download(
                        url = model.downloadUrl,
                        dest = File(modelsDir, model.fileName),
                        expectedSha256 = model.sha256,
                        expectedSizeBytes = model.sizeBytes,
                        isCancelled = { cancelFlag.get() },
                        onProgress = { downloadedBytes, total ->
                            if (total > 0) {
                                _state.update {
                                    it.copy(
                                        embeddingProgress = (downloadedBytes.toFloat() /
                                            total.toFloat()).coerceIn(0f, 1f),
                                    )
                                }
                            }
                        },
                    )
                }
                setMessage("Installed ${model.displayName}.")
            } catch (e: CancellationException) {
                setMessage("Download cancelled.")
            } catch (e: Exception) {
                setMessage(e.message ?: "download failed", isError = true)
            } finally {
                _state.update { it.copy(embeddingDownloading = false) }
                refreshInstalledModels()
            }
        }
    }

    /** Delete the embedding model file. Stored vectors stay in the DB
      *  (no core delete API); search falls back to FTS while the model
      *  is absent, and a re-download revalidates every row by content
      *  hash, so the leftovers are inert. The resident embedder is
      *  dropped with the file (ADR-0011/0109 §4 RAM honesty) and the
      *  scaffold's query-vector LRU is cleared via [onEmbeddingDeleted]
      *  (review nit 8). */
    fun deleteEmbedding() {
        val model = ModelCatalog.EMBEDDING_MODEL
        scope.launch {
            withContext(ioDispatcher) { File(modelsDir, model.fileName).delete() }
            // Never fails (no-op in pure builds): a deleted model file
            // must not keep the resident embedding engine loaded.
            uniffi.essencia_mobile.unloadEmbeddingEngine()
            onEmbeddingDeleted()
            _state.update {
                it.copy(embeddingIndexedCount = null, embeddingTotalCount = null)
            }
            setMessage("Deleted ${model.displayName}.")
            refreshInstalledModels()
        }
    }

    // -- Speaker models: unified built-in + custom ONNX (Pass 1.7) ---------

    /** Single shared path-resolution entry point for all diarization
     *  consumers (Tape pass, enrollment, inspector Save voice). */
    fun resolveSpeakerModelPaths(): SpeakerModelPaths? =
        registry.resolveSpeakerModelPaths()

    /** Select Built-in vs Custom ONNX speaker models. */
    fun useSpeakerModelMode(mode: SpeakerModelMode) {
        scope.launch {
            withContext(ioDispatcher) { registry.speakerModelMode = mode }
            _state.update { it.copy(diarizationError = null) }
            refreshInstalledModels()
        }
    }

    /** Import one custom speaker `.onnx` model via SAF into app-private
     *  `models/speaker-custom/`. Non-`.onnx` or empty picks are rejected
     *  with an honest in-sheet banner error. On success the persisted
     *  mode switches to `Custom` so the collapsed row stays honest. */
    fun importSpeakerModel(uri: Uri, slot: SpeakerModelSlot) {
        scope.launch {
            var target: File? = null
            try {
                val imported = withContext(ioDispatcher) {
                    val displayName = openableDisplayName(appContext, uri)
                        ?.takeIf { it.isNotBlank() }
                        ?: "model.onnx"
                    val declaredSize = openableSizeBytes(appContext, uri)
                    ModelImport.validateSpeakerModelFile(displayName, declaredSize)
                        ?.let { throw IllegalArgumentException(it) }
                    val dir = registry.speakerCustomDir().apply { mkdirs() }
                    val availableBytes = ModelsDiskProbe.availableStorageBytes(dir)
                    if (!hasEnoughFreeSpace(declaredSize, availableBytes)) {
                        throw ModelDownloadException(
                            "Import failed. Free up space, then pick the file again.",
                        )
                    }
                    val dest = registry.uniqueSpeakerImportFile(displayName)
                    target = dest
                    val input = appContext.contentResolver.openInputStream(uri)
                        ?: throw IllegalStateException("could not open selected file")
                    input.use { stream ->
                        dest.outputStream().use { out -> stream.copyTo(out) }
                    }
                    if (!dest.isFile || dest.length() <= 0L) {
                        throw IllegalArgumentException(
                            ModelImport.SPEAKER_ONNX_INVALID_MESSAGE,
                        )
                    }
                    CustomSpeakerModel(
                        originalFileName = displayName,
                        storedFileName = dest.name,
                        sizeBytes = dest.length(),
                    )
                }
                withContext(ioDispatcher) {
                    registry.saveCustomSpeakerModel(slot, imported)
                    registry.speakerModelMode = SpeakerModelMode.Custom
                }
                _state.update {
                    it.copy(diarizationError = null, speakerModelMode = SpeakerModelMode.Custom)
                }
                setMessage("Imported ${imported.originalFileName}.")
                refreshInstalledModels()
            } catch (e: CancellationException) {
                withContext(NonCancellable + ioDispatcher) { target?.delete() }
                throw e
            } catch (e: Exception) {
                withContext(NonCancellable + ioDispatcher) { target?.delete() }
                val reason = e.message ?: ModelImport.SPEAKER_ONNX_INVALID_MESSAGE
                _state.update { it.copy(diarizationError = reason) }
                setMessage(reason, isError = true)
            }
        }
    }

    /** Remove one imported custom speaker ONNX slot. Files are deleted
     *  from app-private storage; when no custom slots remain the active
     *  mode returns to `BuiltIn` so the status copy stays honest. */
    fun removeSpeakerModel(slot: SpeakerModelSlot) {
        scope.launch {
            withContext(ioDispatcher) {
                registry.customSpeakerModel(slot)?.let { model ->
                    val stored = model.storedFileName
                    if (stored.isNotEmpty() && stored == File(stored).name) {
                        File(registry.speakerCustomDir(), stored).delete()
                    }
                }
                registry.clearCustomSpeakerModel(slot)
                if (registry.customSpeakerModel(SpeakerModelSlot.Segmentation) == null &&
                    registry.customSpeakerModel(SpeakerModelSlot.Embedding) == null
                ) {
                    registry.speakerModelMode = SpeakerModelMode.BuiltIn
                }
            }
            _state.update {
                it.copy(
                    diarizationError = null,
                    speakerModelMode = registry.speakerModelMode,
                )
            }
            setMessage("Removed custom speaker model.")
            refreshInstalledModels()
        }
    }

    /** Toggle `Identify speakers` (ADR-0112): enabling without installed
     *  models downloads the verified ~32 MB pack and enables ON only after
     *  SHA-256 verification succeeds. */
    fun setTapeDiarizationEnabled(enabled: Boolean) {
        if (enabled && !_state.value.diarizationInstalled) {
            downloadDiarizationModels(enableOnSuccess = true)
            return
        }
        scope.launch {
            withContext(ioDispatcher) {
                EngineConfigStore.saveTapeDiarizationEnabled(appContext, enabled)
            }
            _state.update {
                it.copy(
                    tapeDiarizationEnabled = enabled,
                    diarizationError = null,
                )
            }
        }
    }

    /** Download the standalone ~32 MB speaker model pack sequentially
     *  with combined byte progress and shared cancel support (ADR-0112). */
    fun downloadDiarizationModels(enableOnSuccess: Boolean = false) {
        if (_state.value.diarizationDownloading || _state.value.embeddingDownloading ||
            _state.value.downloadingId != null || _state.value.litertDownloading
        ) {
            return
        }
        val models = ModelCatalog.DIARIZATION_MODELS
        val totalPackBytes = ModelCatalog.DIARIZATION_TOTAL_BYTES.coerceAtLeast(1L)
        cancelFlag.set(false)
        _state.update {
            it.copy(
                diarizationDownloading = true,
                diarizationProgress = 0f,
                diarizationError = null,
            )
        }
        scope.launch {
            try {
                val needed = withContext(ioDispatcher) {
                    models.sumOf { model ->
                        if (ModelsDiskProbe.isInstalled(model, modelsDir)) {
                            0L
                        } else {
                            (
                                model.sizeBytes -
                                    File(modelsDir, model.fileName + ".part").length()
                                ).coerceAtLeast(0L)
                        }
                    }
                }
                val usable = withContext(ioDispatcher) {
                    ModelsDiskProbe.availableStorageBytes(modelsDir)
                }
                if (usable < needed + 50_000_000L) {
                    _state.update {
                        it.copy(
                            diarizationError =
                                "Not enough free space for speaker models. " +
                                    "Free at least 85 MB, then tap Download.",
                        )
                    }
                    return@launch
                }
                withContext(ioDispatcher) {
                    var completedBytes = 0L
                    for (model in models) {
                        val dest = File(modelsDir, model.fileName)
                        if (ModelsDiskProbe.isInstalled(model, modelsDir)) {
                            completedBytes += model.sizeBytes
                            val fraction =
                                (completedBytes.toFloat() / totalPackBytes.toFloat())
                                    .coerceIn(0f, 1f)
                            _state.update { it.copy(diarizationProgress = fraction) }
                            continue
                        }
                        val baseBytes = completedBytes
                        ModelDownloader.download(
                            url = model.downloadUrl,
                            dest = dest,
                            expectedSha256 = model.sha256,
                            expectedSizeBytes = model.sizeBytes,
                            isCancelled = { cancelFlag.get() },
                            onProgress = { downloadedBytes, _ ->
                                val fraction =
                                    ((baseBytes + downloadedBytes).toFloat() /
                                        totalPackBytes.toFloat()).coerceIn(0f, 1f)
                                _state.update { it.copy(diarizationProgress = fraction) }
                            },
                        )
                        completedBytes += model.sizeBytes
                    }
                }
                if (enableOnSuccess) {
                    withContext(ioDispatcher) {
                        EngineConfigStore.saveTapeDiarizationEnabled(appContext, true)
                    }
                    _state.update { it.copy(tapeDiarizationEnabled = true) }
                }
                setMessage("Installed speaker models.")
            } catch (e: CancellationException) {
                setMessage("Download cancelled.")
            } catch (e: Exception) {
                val reason = e.message ?: "network error"
                _state.update {
                    it.copy(
                        diarizationError =
                            "Speaker model download failed ($reason). Check your network, then tap Download.",
                    )
                }
            } finally {
                _state.update { it.copy(diarizationDownloading = false) }
                refreshInstalledModels()
            }
        }
    }

    /** Delete both speaker diarization ONNX files and flip
     *  `Identify speakers` OFF (Honesty Rule, ADR-0112). */
    fun deleteDiarizationModels() {
        scope.launch {
            val stillReady = withContext(ioDispatcher) {
                registry.deleteDiarizationModels()
                val ready = registry.resolveSpeakerModelPaths() != null
                if (!ready) {
                    EngineConfigStore.saveTapeDiarizationEnabled(appContext, false)
                }
                ready
            }
            _state.update {
                it.copy(
                    diarizationInstalled = stillReady,
                    tapeDiarizationEnabled = if (stillReady) {
                        it.tapeDiarizationEnabled
                    } else {
                        false
                    },
                    diarizationError = null,
                )
            }
            setMessage("Deleted speaker models.")
            refreshInstalledModels()
        }
    }

    /** Delete one built-in catalog speech file (Manage model files,
     *  2026-12-23). When the deleted model was the active speech pick,
     *  fall back to another installed speech model, else clear the
     *  slot honestly. */
    fun deleteCatalogSpeechModel(model: CatalogModel) {
        scope.launch {
            withContext(ioDispatcher) { File(modelsDir, model.fileName).delete() }
            if (registry.slotRef(ModelTask.SPEECH) == model.id) {
                val fallback = ModelCatalog.PACKS
                    .flatMap { it.models }
                    .firstOrNull {
                        it.task == ModelTask.SPEECH &&
                            ModelsDiskProbe.isInstalled(it, modelsDir)
                    }
                useSpeechModel(fallback?.id)
            }
            setMessage("Deleted ${model.displayName}.")
            refreshInstalledModels()
        }
    }

    /** Delete the installed ingredient files of a built-in pack tier
      *  (text + vision only — the speech model stays for the Speech
      *  card). */
    fun deletePackTierFiles(packId: String) {
        val pack = ModelCatalog.packById(packId) ?: return
        val files = pack.models
            .filter { it.task != ModelTask.SPEECH }
            .map { File(modelsDir, it.fileName) }
        scope.launch {
            val removed = withContext(ioDispatcher) {
                files.count { it.delete() }
            }
            setMessage(
                if (removed > 0) {
                    "Deleted ${pack.displayName} model files."
                } else {
                    "No ${pack.displayName} files to delete."
                },
            )
            refreshInstalledModels()
        }
    }

    // -- Custom models ----------------------------------------------------

    /** Copies a picked file into `models/custom/`, probes its kind,
     *  and routes it: speech and semantic imports activate their slot
     *  at once; text GGUFs activate and open the companion prompt when
     *  the vision projector is missing; vision projectors wait for the
     *  companion text model. [target] validates the probed kind
     *  against the picker card that opened it (2026-12-23). */
    fun importCustom(uri: Uri, target: ModelImportTarget = ModelImportTarget.ANY) {
        scope.launch {
            var createdTarget: File? = null
            try {
                val (imported, combined) = withContext(ioDispatcher) {
                    copyAndProbeCustom(uri) { createdTarget = it }
                }
                validateImportTarget(imported, target)
                registry.addCustom(imported)
                _state.update { it.copy(customs = registry.customs()) }
                when (imported.kind) {
                    CustomModelKind.WHISPER_BIN -> {
                        useSpeechModel(ModelRegistry.customRef(imported.fileName))
                        setMessage("Imported ${imported.displayName}.")
                    }
                    CustomModelKind.GGUF_EMBEDDING -> {
                        useEmbeddingModel(ModelRegistry.customRef(imported.fileName))
                        setMessage("Imported ${imported.displayName}.")
                    }
                    CustomModelKind.GGUF_TEXT -> {
                        useCustomTextFile(imported.fileName)
                        if (combined) {
                            // One file carries text + projector tensors:
                            // no companion prompt needed.
                            setMessage(
                                "Imported ${imported.displayName} (text and vision).",
                            )
                        } else {
                            _state.update {
                                it.copy(
                                    pendingGgufPairPrompt = PendingGgufPairPrompt(
                                        detectedPart = GgufPart.TEXT,
                                        missingPart = GgufPart.VISION,
                                        imported = imported,
                                    ),
                                )
                            }
                        }
                    }
                    CustomModelKind.GGUF_VISION -> {
                        // Registered only: the companion text model
                        // arrives through the pairing sheet.
                        _state.update {
                            it.copy(
                                pendingGgufPairPrompt = PendingGgufPairPrompt(
                                    detectedPart = GgufPart.VISION,
                                    missingPart = GgufPart.TEXT,
                                    imported = imported,
                                ),
                            )
                        }
                    }
                    CustomModelKind.GGUF -> {
                        // Legacy unclassifiable file: register only,
                        // the user picks its slot (pre-2026-12-23 rule).
                        setMessage("Imported ${imported.displayName}.")
                    }
                }
                refreshInstalledModels()
            } catch (e: CancellationException) {
                withContext(NonCancellable + ioDispatcher) {
                    createdTarget?.delete()
                }
                throw e
            } catch (e: Exception) {
                withContext(ioDispatcher) {
                    createdTarget?.delete()
                }
                setMessage(e.message ?: "import failed", isError = true)
            }
        }
    }

    /** Imports the missing half of a two-part GGUF pair (2026-12-23):
     *  validates the probed kind against [prompt], pairs both files
     *  into one preset, activates it on llama.cpp, and clears the
     *  prompt. A mismatch deletes the copy and keeps the prompt open
     *  with an honest "what was detected" message. */
    fun importCompanionGguf(uri: Uri, prompt: PendingGgufPairPrompt) {
        // A fresh pick clears any previous in-sheet error (2026-12-23
        // audit): the banner shows one honest failure at a time.
        _state.update {
            it.copy(pendingGgufPairPrompt = it.pendingGgufPairPrompt?.copy(errorMessage = null))
        }
        scope.launch {
            var createdTarget: File? = null
            try {
                val (imported, _) = withContext(ioDispatcher) {
                    copyAndProbeCustom(uri) { createdTarget = it }
                }
                when (prompt.missingPart) {
                    GgufPart.VISION -> {
                        // Legacy unprobed GGUF serves text+vision
                        // (pre-probe imports, ModelImport doc): it may
                        // pair as the projector half (2026-12-24 audit).
                        if (imported.kind != CustomModelKind.GGUF_VISION &&
                            imported.kind != CustomModelKind.GGUF
                        ) {
                            throw ModelDownloadException(companionMismatch(imported, vision = true))
                        }
                        registry.addCustom(imported)
                        _state.update { it.copy(customs = registry.customs()) }
                        val textRef = ModelRegistry.customRef(prompt.imported.fileName)
                        val visionRef = ModelRegistry.customRef(imported.fileName)
                        val previousKey = state.value.activeTextModelKey
                        val existing = registry.presets().firstOrNull {
                            it.textRef == textRef
                        }
                        val presetId = if (existing != null) {
                            registry.updatePreset(existing.copy(visionRef = visionRef))
                            existing.id
                        } else {
                            val preset = ModelPreset(
                                id = java.util.UUID.randomUUID().toString(),
                                name = uniquePresetName(
                                    prompt.imported.fileName.substringBeforeLast(
                                        '.',
                                        prompt.imported.fileName,
                                    ),
                                ),
                                textRef = textRef,
                                speechRef = registry.slotRef(ModelTask.SPEECH),
                                visionRef = visionRef,
                            )
                            registry.addPreset(preset)
                            preset.id
                        }
                        registry.activatePreset(presetId)
                        EngineConfigStore.routeEngineForModelFile(
                            appContext,
                            prompt.imported.fileName,
                        )
                        // Bench-reset rule parity with the TEXT arm
                        // (2026-12-24 audit): a real pairing switch
                        // clears the old calibration, a no-op keeps it.
                        resetBenchCalibrationIfNeeded(previousKey, "preset:$presetId")
                        _state.update {
                            it.withConfigRefresh(
                                activeConfigKey = registry.activeConfigKey,
                                benchSummary = registry.benchSummary,
                            ).copy(
                                activeTextModelKey = "preset:$presetId",
                                pendingGgufPairPrompt = null,
                            )
                        }
                        onActiveConfigChange()
                        maybeAutoBench()
                        refreshInstalledModels()
                        setMessage(
                            "Paired ${prompt.imported.displayName} " +
                                "with ${imported.displayName}.",
                        )
                    }
                    GgufPart.TEXT -> {
                        if (imported.kind != CustomModelKind.GGUF_TEXT &&
                            imported.kind != CustomModelKind.GGUF
                        ) {
                            throw ModelDownloadException(companionMismatch(imported, vision = false))
                        }
                        registry.addCustom(imported)
                        _state.update { it.copy(customs = registry.customs()) }
                        val textRef = ModelRegistry.customRef(imported.fileName)
                        val visionRef =
                            ModelRegistry.customRef(prompt.imported.fileName)
                        val previousKey = state.value.activeTextModelKey
                        val existing = registry.presets().firstOrNull {
                            it.textRef == textRef
                        }
                        val presetId = if (existing != null) {
                            registry.updatePreset(
                                existing.copy(
                                    visionRef = visionRef,
                                    speechRef = existing.speechRef
                                        ?: registry.slotRef(ModelTask.SPEECH),
                                ),
                            )
                            existing.id
                        } else {
                            val preset = ModelPreset(
                                id = java.util.UUID.randomUUID().toString(),
                                name = uniquePresetName(
                                    imported.fileName.substringBeforeLast('.', imported.fileName),
                                ),
                                textRef = textRef,
                                speechRef = registry.slotRef(ModelTask.SPEECH),
                                visionRef = visionRef,
                            )
                            registry.addPreset(preset)
                            preset.id
                        }
                        registry.activatePreset(presetId)
                        EngineConfigStore.routeEngineForModelFile(appContext, imported.fileName)
                        resetBenchCalibrationIfNeeded(previousKey, "preset:$presetId")
                        _state.update {
                            it.withConfigRefresh(
                                activeConfigKey = registry.activeConfigKey,
                                benchSummary = registry.benchSummary,
                            ).copy(
                                activeTextModelKey = "preset:$presetId",
                                pendingGgufPairPrompt = null,
                            )
                        }
                        onActiveConfigChange()
                        maybeAutoBench()
                        refreshInstalledModels()
                        setMessage(
                            "Paired ${imported.displayName} " +
                                "with ${prompt.imported.displayName}.",
                        )
                    }
                }
            } catch (e: CancellationException) {
                withContext(NonCancellable + ioDispatcher) {
                    createdTarget?.delete()
                }
                throw e
            } catch (e: Exception) {
                withContext(ioDispatcher) {
                    createdTarget?.delete()
                }
                // Visible in-sheet error (2026-12-23 audit): the toast
                // alone hides behind the dialog scrim, so the mismatch
                // lands on the open prompt and the sheet banner.
                val message = e.message ?: "import failed"
                _state.update {
                    it.copy(
                        pendingGgufPairPrompt = it.pendingGgufPairPrompt
                            ?.copy(errorMessage = message),
                    )
                }
                setMessage(message, isError = true)
            }
        }
    }

    /** Honest mismatch message for a companion import: names the
     *  detected kind and the file the user must pick (2026-12-23). */
    private fun companionMismatch(imported: CustomModel, vision: Boolean): String {
        val wanted = if (vision) "vision projector" else "text model"
        val pick = if (vision) "mmproj GGUF file" else "text GGUF file"
        val detected = when (imported.kind) {
            CustomModelKind.GGUF, CustomModelKind.GGUF_TEXT -> "a text model"
            CustomModelKind.GGUF_EMBEDDING -> "a semantic model"
            CustomModelKind.GGUF_VISION -> "a vision projector"
            CustomModelKind.WHISPER_BIN -> "a speech model"
        }
        return "Detected $detected, not a $wanted. Pick the matching $pick."
    }

    /** Copies the picked file into `models/custom/` under a unique
     *  name, reads the 16 MiB probe window, and classifies the kind.
     *  [onTarget] publishes the copy path so callers can clean it up
     *  on failure. Throws [ModelDownloadException] for unknown magic
     *  bytes. Runs on the IO dispatcher. */
    private fun copyAndProbeCustom(
        uri: Uri,
        onTarget: (File) -> Unit,
    ): Pair<CustomModel, Boolean> {
        customDir.mkdirs()
        val displayName = openableDisplayName(appContext, uri) ?: "model"
        // Pre-copy guard (2026-12-24 audit): declared size against the
        // target's free space, extension against the first magic bytes —
        // a bad pick never streams into internal storage. The size
        // lookup degrades to "unknown" when the provider reports none.
        val declaredSize = openableSizeBytes(appContext, uri)
        val availableBytes = ModelsDiskProbe.availableStorageBytes(customDir)
        var fileName = ModelImport.safeFileName(displayName)
        var target = File(customDir, fileName)
        var counter = 2
        while (target.exists()) {
            fileName = "model-$counter-${ModelImport.safeFileName(displayName)}"
            target = File(customDir, fileName)
            counter++
        }
        onTarget(target)
        val input = appContext.contentResolver.openInputStream(uri)
            ?: throw ModelDownloadException("could not open selected file")
        input.use { stream ->
            // Header read + prefix-preserving copy (2026-12-25 review
            // fix): read up to 4 magic bytes (SAF short-read safe),
            // precheck them, then write those exact bytes to the target
            // before streaming the rest — the imported file keeps every
            // byte. A rejected pick writes nothing at all.
            val header = ModelImport.readHeader(stream)
            val rejection = ModelImport.precheckPick(
                fileName = displayName,
                declaredSizeBytes = declaredSize,
                availableBytes = availableBytes,
                header = header,
            )
            if (rejection != null) throw ModelDownloadException(rejection)
            target.outputStream().use { out ->
                // Streaming cap: a provider that under-reports or
                // omits its size cannot fill storage; the throw
                // lands in the caller's partial-target cleanup.
                ModelImport.writeHeaderAndCopy(
                    header,
                    stream,
                    out,
                    maxBytes = ModelImport.importCapBytes(availableBytes),
                )
            }
        }
        val header = target.inputStream().use { stream ->
            // 16 MiB window: magic check needs 4 bytes, the GGUF
            // text/projector/semantic probe needs the header
            // (metadata + tensor names).
            val bytes = ByteArray(16 * 1024 * 1024)
            var offset = 0
            while (offset < bytes.size) {
                val read = stream.read(bytes, offset, bytes.size - offset)
                if (read < 0) break
                offset += read
            }
            bytes.copyOf(offset)
        }
        val kind = ModelImport.detectKind(header)?.let { detected ->
            if (detected == CustomModelKind.GGUF) {
                ModelImport.classifyGguf(header, fileName)
            } else {
                detected
            }
        }
        if (kind == null) {
            target.delete()
            throw ModelDownloadException(
                "Not a GGUF or whisper.cpp model file.",
            )
        }
        return CustomModel(
            displayName = displayName,
            fileName = fileName,
            kind = kind,
            sizeBytes = target.length(),
        ) to ModelImport.isCombinedTextVisionGguf(header)
    }

    /** Honest target validation (2026-12-23): rejects a probed kind
     *  that does not belong to the picker card, with a message that
     *  names what was detected and where to import it. */
    private fun validateImportTarget(imported: CustomModel, target: ModelImportTarget) {
        if (target == ModelImportTarget.ANY) return
        val rejection = when (target) {
            ModelImportTarget.TEXT_VISION -> when (imported.kind) {
                CustomModelKind.WHISPER_BIN ->
                    "Detected a speech model. Import it from Speech recognition."
                CustomModelKind.GGUF_EMBEDDING ->
                    "Detected a semantic model. Import it from Semantic search."
                else -> null
            }
            ModelImportTarget.SPEECH -> when (imported.kind) {
                CustomModelKind.WHISPER_BIN -> null
                CustomModelKind.GGUF,
                CustomModelKind.GGUF_TEXT ->
                    "Detected a text GGUF. Import it from Text/Vision model."
                CustomModelKind.GGUF_VISION ->
                    "Detected a vision projector. Import it from Text/Vision model."
                CustomModelKind.GGUF_EMBEDDING ->
                    "Detected a semantic model. Import it from Semantic search."
            }
            ModelImportTarget.EMBEDDING -> when (imported.kind) {
                CustomModelKind.GGUF_EMBEDDING -> null
                CustomModelKind.GGUF,
                CustomModelKind.GGUF_TEXT ->
                    "Detected a text GGUF, not a semantic model."
                CustomModelKind.GGUF_VISION ->
                    "Detected a vision projector, not a semantic model."
                CustomModelKind.WHISPER_BIN ->
                    "Detected a speech model, not a semantic model."
            }
            ModelImportTarget.ANY -> null
        }
        if (rejection != null) throw ModelDownloadException(rejection)
    }

    /** Import a `.litertlm` bundle into `models/litert/` (the retired
      *  experimental card's import path: suffix-validated, deduplicated
      *  copy, built-in bundle never overwritten) and activate it. */
    fun importLitert(uri: Uri) {
        scope.launch {
            var target: File? = null
            try {
                val entry = withContext(ioDispatcher) {
                    val displayName = openableDisplayName(appContext, uri) ?: "model"
                    // Honest suffix validation: .gguf / .bin / .part are
                    // not LiteRT-LM bundles.
                    if (!LiteRtImport.isLitertFile(displayName)) {
                        throw IllegalArgumentException(
                            "Only .litertlm files can be imported here.",
                        )
                    }
                    val litertDir = LiteRtPreset.storageDir(modelsDir)
                    val declaredSize = openableSizeBytes(appContext, uri)
                    val availableBytes = ModelsDiskProbe.availableStorageBytes(litertDir)
                    if (!hasEnoughFreeSpace(declaredSize, availableBytes)) {
                        throw ModelDownloadException(
                            "Not enough free space on this phone for $displayName.",
                        )
                    }
                    val dest = LiteRtImport.uniqueImportFile(modelsDir, displayName)
                    target = dest
                    val input = appContext.contentResolver.openInputStream(uri)
                        ?: throw IllegalStateException("could not open selected file")
                    input.use { stream -> dest.outputStream().use { out -> stream.copyTo(out) } }
                    LiteRtImportedModel(
                        fileName = dest.name,
                        displayName = dest.name.substringBeforeLast('.', dest.name),
                        sizeBytes = dest.length(),
                    )
                }
                useLitertBundle(entry.fileName)
                setMessage("Imported ${entry.displayName}.")
            } catch (e: CancellationException) {
                withContext(NonCancellable + ioDispatcher) { target?.delete() }
                setMessage("Import cancelled.")
            } catch (e: Exception) {
                // Clean up the partial copy — never leave .part debris.
                withContext(NonCancellable + ioDispatcher) { target?.delete() }
                setMessage(e.message ?: "import failed", isError = true)
            }
        }
    }

    // Two-tier custom removal (2026-12-15): Remove from app deletes
    // only the app-private copy (+ unregisters, clears slots);
    // Delete from phone also deletes the Downloads original via
    // MediaStore (direct delete, else the system consent dialog).
    fun removeCustomFromApp(custom: CustomModel, doneMessage: String) {
        scope.launch {
            withContext(ioDispatcher) {
                File(customDir, custom.fileName).delete()
            }
            registry.removeCustom(custom.fileName)
            // A deleted semantic GGUF must not keep serving its
            // resident embedder or stale query vectors (2026-12-23
            // audit): drop both and clear the honest index counts.
            if (custom.kind == CustomModelKind.GGUF_EMBEDDING) {
                uniffi.essencia_mobile.unloadEmbeddingEngine()
                onEmbeddingDeleted()
            }
            _state.update {
                it.withConfigRefresh(
                    activeConfigKey = registry.activeConfigKey,
                    benchSummary = registry.benchSummary,
                    customs = registry.customs(),
                ).copy(
                    pendingDeleteCustom = null,
                    pendingConsentCustom = null,
                    message = doneMessage,
                    messageIsError = false,
                ).let { cleared ->
                    if (custom.kind == CustomModelKind.GGUF_EMBEDDING) {
                        cleared.copy(
                            embeddingIndexedCount = null,
                            embeddingTotalCount = null,
                        )
                    } else {
                        cleared
                    }
                }
            }
            onActiveConfigChange()
            refreshInstalledModels()
        }
    }

    fun onDeleteConsentResult(granted: Boolean) {
        val custom = _state.value.pendingConsentCustom
        _state.update { it.copy(pendingConsentCustom = null) }
        if (custom != null) {
            removeCustomFromApp(
                custom,
                if (granted) {
                    "Deleted ${custom.displayName} from this phone."
                } else {
                    "Removed ${custom.displayName} from Essencia. Download kept."
                },
            )
        } else {
            _state.update { it.copy(pendingDeleteCustom = null) }
        }
    }

    fun requestDeleteFromPhone(
        custom: CustomModel,
        onConsentRequest: (IntentSender) -> Unit,
    ) {
        scope.launch {
            val uri = withContext(ioDispatcher) { findDownloadCopy(appContext, custom) }
            if (uri == null) {
                removeCustomFromApp(custom, "Deleted ${custom.displayName} from this phone.")
                return@launch
            }
            try {
                val deleted = withContext(ioDispatcher) {
                    appContext.contentResolver.delete(uri, null, null) > 0
                }
                removeCustomFromApp(
                    custom,
                    if (deleted) {
                        "Deleted ${custom.displayName} from this phone."
                    } else {
                        "Removed ${custom.displayName} from Essencia. Download kept."
                    },
                )
            } catch (e: SecurityException) {
                _state.update { it.copy(pendingConsentCustom = custom) }
                val request = MediaStore.createDeleteRequest(
                    appContext.contentResolver,
                    listOf(uri),
                )
                onConsentRequest(request.intentSender)
            }
        }
    }

    /** Remove an imported `.litertlm` bundle (built-in file untouched;
      *  the store reverts the selection when the removed file was
      *  active). The controller follows that revert: the active key,
      *  bench calibration, and resident engine stay honest
      *  (2026-12-24 audit). */
    fun removeLitertImport(fileName: String) {
        scope.launch {
            val previousKey = state.value.activeTextModelKey
            var removed = false
            val newKey = withContext(ioDispatcher) {
                removed = EngineConfigStore.removeImportedLiteRt(appContext, modelsDir, fileName)
                if (removed) currentTextModelKey() else previousKey
            }
            // Active-selection revert (2026-12-24 audit): follow the
            // store's built-in fallback, reset the bench calibration on
            // a real change, and drop the resident engine so the
            // deleted bundle never keeps serving.
            if (removed && newKey != previousKey) {
                resetBenchCalibrationIfNeeded(previousKey, newKey)
                _state.update { it.copy(activeTextModelKey = newKey) }
                onActiveConfigChange()
            }
            setMessage(
                if (removed) "Removed $fileName." else "Could not remove $fileName.",
                isError = !removed,
            )
            refreshInstalledModels()
        }
    }

    // -- Engine check -----------------------------------------------------

    /** Runs the engine check against the active config's text model. */
    fun runEngineCheck() {
        val currentTransport = transport() ?: return
        if (_state.value.benchRunning) return
        _state.update { it.copy(benchRunning = true) }
        // Global toast floats above the dock for the whole run
        // (2026-12-15): the disabled button alone read as "stuck".
        setMessage("Running engine check…")
        scope.launch {
            val report = try {
                val path = withContext(ioDispatcher) {
                    registry.resolvedModelPath(ModelTask.TEXT)
                }
                if (path == null) {
                    _state.update { it.copy(benchRunning = false) }
                    setMessage(null)
                    return@launch
                }
                // Result reports through the floating global toast
                // (2026-12-15): pinned above the dock until dismissed,
                // winner + every candidate tried; only the winner
                // summary is persisted.
                val outcome = withContext(ioDispatcher) {
                    currentTransport.benchmarkTextModel(path)
                }
                registry.benchSummary = outcome.summary
                registry.benchBackend = outcome.backend.ifEmpty { null }
                registry.benchThreads = outcome.threads.toInt()
                registry.benchThreadsBatch = outcome.threadsBatch.toInt()
                outcome.summary +
                    outcome.candidates.takeIf { it.isNotEmpty() }?.let { "\n$it" }.orEmpty()
            } catch (e: CancellationException) {
                // Cancellation must dismiss the "Running engine
                // check…" toast too — leaving it pinned reads as a
                // stuck check after the run is gone.
                _state.update { it.copy(benchRunning = false) }
                setMessage(null)
                throw e
            } catch (e: Exception) {
                e.message ?: "engine check failed"
            }
            _state.update {
                it.copy(
                    benchRunning = false,
                    benchSummary = registry.benchSummary,
                )
            }
            setMessage(report)
            refreshInstalledModels()
        }
    }

    /**
     * Bench automatically when a configuration without one becomes
     * active (ADR-0081): calibrated threads belong to a config, and
     * reusing another model's bench would silently mis-size the
     * engine. No-op without transport or an installed text model.
     */
    private fun maybeAutoBench() {
        if (!_state.value.canAutoBench(hasTransport = transport() != null)) return
        scope.launch {
            val ready = withContext(ioDispatcher) {
                registry.resolvedModelPath(ModelTask.TEXT) != null
            }
            if (ready) runEngineCheck()
        }
    }
}

/** Finds the Downloads original of an imported custom by display
 *  name (+ file name) and exact size — the file Delete-from-phone
 *  targets. Best-effort: imports copied from elsewhere (share
 *  intents, cloud providers) simply find nothing. */
private fun findDownloadCopy(
    context: Context,
    custom: CustomModel,
): Uri? {
    val resolver = context.contentResolver
    val projection = arrayOf(MediaStore.MediaColumns._ID)
    val selection = "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND " +
        "${MediaStore.MediaColumns.SIZE}=?"
    for (name in listOf(custom.displayName, custom.fileName).distinct()) {
        resolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            projection,
            selection,
            arrayOf(name, custom.sizeBytes.toString()),
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                return ContentUris.withAppendedId(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    cursor.getLong(0),
                )
            }
        }
    }
    return null
}

