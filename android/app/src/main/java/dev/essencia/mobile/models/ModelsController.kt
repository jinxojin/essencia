package dev.essencia.mobile.models

import android.content.ContentUris
import android.content.Context
import android.content.IntentSender
import android.net.Uri
import android.provider.MediaStore
import dev.essencia.mobile.openableDisplayName
import dev.essencia.mobile.setup.formatBytes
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

/** Name of the dedicated preset carrying the active Whisper
 *  (speech) selection — the Speech card activates it internally. */
internal const val SPEECH_PRESET_NAME = "Speech"

/** Whisper base catalog id queued by [ModelsController.installStandardTier]
 *  (ADR-0108 phase 3 onboarding entry point): the Lite pack's speech
 *  model (ModelCatalog "whisper-base-q5"). */
internal const val STANDARD_TIER_SPEECH_MODEL_ID = "whisper-base-q5"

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

/** Mono "Customised"/"Advanced" status beside the Details toggle —
 *  customised when any tuning value differs from the defaults. Reads
 *  SharedPreferences: runs on the IO dispatcher, never in composition. */
internal fun engineDetailsStatusLabel(context: Context): String {
    val config = EngineConfigStore.load(context)
    val tuningCustomised = config != EngineConfig(
        engine = config.engine,
        activeLiteRtPresetId = config.activeLiteRtPresetId,
    )
    return if (tuningCustomised) "Customised" else "Advanced"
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
    /** Standalone embedding model (ADR-0109 phase 3): the verified
      *  file is installed, its own download channel, and honest index
      *  counts from the core (null when the workspace is closed or the
      *  stats probe failed — never fabricated). */
    val embeddingInstalled: Boolean = false,
    val embeddingDownloading: Boolean = false,
    val embeddingProgress: Float = 0f,
    val embeddingIndexedCount: Long? = null,
    val embeddingTotalCount: Long? = null,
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
    /** Mono "Customised"/"Advanced" status for the engine Details toggle —
      *  computed on the IO dispatcher like [modelDirUsageLabel]. */
    val detailsStatusLabel: String = "Advanced",
) {
    /** Live download readout for a single progress chrome: the built-in
     *  LiteRT bundle download wins when multiple channels are somehow
     *  live, then the embedding model, else the queued model download. Null when nothing downloads.
     *  Pure snapshot derivation — never disk IO. */
    val activeDownloadProgress: Float?
        get() = when {
            litertDownloading -> litertProgress
            embeddingDownloading -> embeddingProgress
            downloadingId != null -> downloadProgress
            else -> null
        }

    /** Display name of whatever [activeDownloadProgress] tracks (the
     *  LiteRT bundle label, the embedding model's display name, then
     *  the catalog display name with the raw id fallback); null when
     *  nothing downloads. */
    val activeDownloadLabel: String?
        get() = when {
            litertDownloading -> LiteRtPreset.LABEL
            embeddingDownloading -> ModelCatalog.EMBEDDING_MODEL.displayName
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
            // Embedding model (ADR-0109 phase 3): exact-size file probe
            // plus honest index counts from the core — both off the
            // composition thread. A closed workspace keeps the counts
            // null; nothing is ever fabricated.
            val embedding = withContext(ioDispatcher) {
                val installed =
                    ModelsDiskProbe.isInstalled(ModelCatalog.EMBEDDING_MODEL, modelsDir)
                val stats = if (installed) {
                    runCatching {
                        core()?.embeddingIndexStats(ModelCatalog.EMBEDDING_MODEL.id)
                    }.getOrNull()
                } else {
                    null
                }
                installed to stats
            }
            // Storage + engine-detail labels: filesystem walk and
            // SharedPreferences read, off the composition thread.
            val labels = withContext(ioDispatcher) {
                modelsDirUsageLabel(appContext) to engineDetailsStatusLabel(appContext)
            }
            _state.update {
                it.copy(
                    installedIds = snapshot.installedIds,
                    missingRefs = snapshot.missingRefs,
                    missingActiveTasks = snapshot.missingActiveTasks,
                    activeTextModelReady = snapshot.activeTextModelReady,
                    presets = registry.presets(),
                    litertImports = litert.first,
                    litertBuiltinInstalled = litert.second,
                    embeddingInstalled = embedding.first,
                    embeddingIndexedCount = embedding.second?.indexedCount,
                    embeddingTotalCount = embedding.second?.totalActiveCount,
                    activeSpeechRef = litert.third,
                    activeSpeechModelName = litert.third?.let {
                        slotDisplayName(it, registry.customs())
                    },
                    activeTextModelKey = currentTextModelKey(),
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

    /** "In: Big (text), Quiet (speech)" — or "Not in any preset". */
    fun usedByLine(custom: CustomModel): String {
        val ref = ModelRegistry.customRef(custom.fileName)
        val hits = state.value.presets.flatMap { preset ->
            ModelTask.entries.mapNotNull { task ->
                if (preset.refFor(task) == ref) {
                    "${preset.name} (${task.name.lowercase()})"
                } else {
                    null
                }
            }
        }
        return if (hits.isEmpty()) "Not in any preset" else "In: ${hits.joinToString(", ")}"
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

    fun cancelDownloads() {
        cancelFlag.set(true)
    }

    // -- Engine routing (auto, 2026-12-20) --------------------------------

    /** Active text-model identity for the bench-reset rule: the
      *  LiteRT bundle when the experimental engine is persisted,
      *  otherwise the registry config key. */
    private fun currentTextModelKey(): String {
        val engineConfig = EngineConfigStore.load(appContext)
        return if (engineConfig.engine == InferenceEngine.LITERT_EXPERIMENTAL) {
            "litert:${engineConfig.activeLiteRtPresetId}"
        } else {
            registry.activeConfigKey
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

    /** Activate the Recommended tier: the built-in Gemma 4 E2B bundle.
      *  Persists the LiteRT-LM engine + built-in bundle selection via
      *  the deterministic router; the registry config (llama fallback
      *  path) stays untouched. No-op on re-select. */
    fun useRecommendedTier() = useLitertBundle(LiteRtPreset.ID)

    /** One-tap Standard tier (ADR-0108 phase 3 onboarding entry point):
     *  activates the Recommended bundle, downloads the built-in bundle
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
                speechRef = null,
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

    /** Activate a Whisper model for transcription (Speech card) without
      *  touching the active text/vision picks: a dedicated "Speech"
      *  preset carries the speech ref plus copies of the current
      *  text/vision slots. Speech changes never reset the text bench
      *  (the rule keys on the text model only). */
    fun useSpeechModel(ref: String?) {
        val textRef = registry.slotRef(ModelTask.TEXT)
        val visionRef = registry.slotRef(ModelTask.VISION)
        val existing = registry.presets().firstOrNull { it.name == SPEECH_PRESET_NAME }
        val presetId = if (existing != null) {
            registry.updatePreset(
                existing.copy(textRef = textRef, visionRef = visionRef, speechRef = ref),
            )
            existing.id
        } else {
            val preset = ModelPreset(
                id = java.util.UUID.randomUUID().toString(),
                name = SPEECH_PRESET_NAME,
                textRef = textRef,
                speechRef = ref,
                visionRef = visionRef,
            )
            registry.addPreset(preset)
            preset.id
        }
        registry.activatePreset(presetId)
        _state.update {
            it.withConfigRefresh(
                activeConfigKey = registry.activeConfigKey,
                benchSummary = registry.benchSummary,
            )
        }
        onActiveConfigChange()
        refreshInstalledModels()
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
            queue.isEmpty()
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
        if (_state.value.litertDownloading || _state.value.embeddingDownloading) return null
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

    fun importCustom(uri: Uri) {
        scope.launch {
            var createdTarget: File? = null
            try {
                val imported = withContext(ioDispatcher) {
                    customDir.mkdirs()
                    val displayName = openableDisplayName(appContext, uri) ?: "model"
                    var fileName = ModelImport.safeFileName(displayName)
                    var target = File(customDir, fileName)
                    var counter = 2
                    while (target.exists()) {
                        fileName = "model-$counter-${ModelImport.safeFileName(displayName)}"
                        target = File(customDir, fileName)
                        counter++
                    }
                    createdTarget = target
                    val input = appContext.contentResolver.openInputStream(uri)
                        ?: throw ModelDownloadException("could not open selected file")
                    input.use { stream -> target.outputStream().use { stream.copyTo(it) } }
                    val header = target.inputStream().use { stream ->
                        // 16 MiB window: magic check needs 4 bytes, the
                        // GGUF text/projector probe needs the header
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
                    CustomModel(
                        displayName = displayName,
                        fileName = fileName,
                        kind = kind,
                        sizeBytes = target.length(),
                    )
                }
                registry.addCustom(imported)
                _state.update {
                    it.copy(
                        customs = registry.customs(),
                        activeConfigKey = registry.activeConfigKey,
                        message = "Imported ${imported.displayName}.",
                        messageIsError = false,
                    )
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
                    LiteRtPreset.storageDir(modelsDir).mkdirs()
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
                )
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
      *  active). */
    fun removeLitertImport(fileName: String) {
        scope.launch {
            val removed = withContext(ioDispatcher) {
                EngineConfigStore.removeImportedLiteRt(appContext, modelsDir, fileName)
            }
            setMessage(
                if (removed) "Removed $fileName." else "Could not remove $fileName.",
                isError = !removed,
            )
            refreshInstalledModels()
        }
    }

    /** Safe unused-file cleanup (Card 5): deletes only `.part` temp
      *  files and unreferenced custom/imported files — never the
      *  built-in Gemma 4 E2B bundle, the active LiteRT selection, or
      *  any file the active/preset slots reference. */
    fun clearUnusedFiles() {
        val referenced = referencedModelFileNames()
        scope.launch {
            val removed = withContext(ioDispatcher) {
                UnusedModelFiles.applyCleanup(modelsDir, referenced)
            }
            setMessage(
                if (removed > 0) {
                    "Cleared $removed unused file${if (removed == 1) "" else "s"}."
                } else {
                    "No unused files to clear."
                },
            )
            refreshInstalledModels()
        }
    }

    /** File names the cleanup must never delete: every slot ref of the
      *  active config and of every preset, the active LiteRT bundle,
      *  and the built-in bundle (defense in depth — the planner also
      *  excludes it structurally). */
    private fun referencedModelFileNames(): Set<String> {
        val names = mutableSetOf<String>()
        for (task in ModelTask.entries) {
            registry.slotRef(task)
                ?.takeIf { it.startsWith("custom:") }
                ?.let { names += it.removePrefix("custom:") }
        }
        registry.presets().forEach { preset ->
            for (task in ModelTask.entries) {
                preset.refFor(task)
                    ?.takeIf { it.startsWith("custom:") }
                    ?.let { names += it.removePrefix("custom:") }
            }
        }
        val engineConfig = EngineConfigStore.load(appContext)
        val activePresetId = engineConfig.activeLiteRtPresetId
        if (activePresetId != LiteRtPreset.ID) names += activePresetId
        names += LiteRtPreset.FILE_NAME
        return names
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

