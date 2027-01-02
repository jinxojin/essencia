package dev.essencia.mobile.models

import android.content.Context
import android.content.IntentSender
import android.net.Uri
import android.provider.MediaStore
import androidx.compose.runtime.Stable
import dev.essencia.mobile.openableDisplayName
import dev.essencia.mobile.openableSizeBytes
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
                    ModelImport.validateImportCapacity(declaredSize, availableBytes)
                        ?.let { throw ModelDownloadException(it) }
                    val dest = registry.uniqueSpeakerImportFile(displayName)
                    target = dest
                    val input = appContext.contentResolver.openInputStream(uri)
                        ?: throw IllegalStateException("could not open selected file")
                    input.use { stream ->
                        dest.outputStream().use { out ->
                            ModelImport.writeHeaderAndCopy(
                                byteArrayOf(),
                                stream,
                                out,
                                maxBytes = ModelImport.importCapBytes(availableBytes),
                            )
                        }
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

    private val customImportHandler = ModelsCustomImportHandler(
        appContext = appContext,
        scope = scope,
        registry = registry,
        modelsDir = modelsDir,
        customDir = customDir,
        _state = _state,
        state = state,
        ioDispatcher = ioDispatcher,
        onActiveConfigChange = onActiveConfigChange,
        onEmbeddingDeleted = onEmbeddingDeleted,
        refreshInstalledModels = ::refreshInstalledModels,
        onSetMessage = ::setMessage,
        maybeAutoBench = ::maybeAutoBench,
        currentTextModelKey = ::currentTextModelKey,
        resetBenchCalibrationIfNeeded = ::resetBenchCalibrationIfNeeded,
        uniquePresetName = ::uniquePresetName,
        useCustomTextFile = ::useCustomTextFile,
        useSpeechModel = ::useSpeechModel,
        useEmbeddingModel = ::useEmbeddingModel,
        useLitertBundle = ::useLitertBundle,
    )

    fun importCustom(uri: Uri, target: ModelImportTarget = ModelImportTarget.ANY) =
        customImportHandler.importCustom(uri, target)

    fun importCompanionGguf(uri: Uri, prompt: PendingGgufPairPrompt) =
        customImportHandler.importCompanionGguf(uri, prompt)

    fun importLitert(uri: Uri) =
        customImportHandler.importLitert(uri)

    fun removeCustomFromApp(custom: CustomModel, doneMessage: String) =
        customImportHandler.removeCustomFromApp(custom, doneMessage)

    fun onDeleteConsentResult(granted: Boolean) =
        customImportHandler.onDeleteConsentResult(granted)

    fun requestDeleteFromPhone(
        custom: CustomModel,
        onConsentRequest: (IntentSender) -> Unit,
    ) = customImportHandler.requestDeleteFromPhone(custom, onConsentRequest)

    fun removeLitertImport(fileName: String) =
        customImportHandler.removeLitertImport(fileName)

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

