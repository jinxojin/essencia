package dev.essencia.mobile.models

import android.content.ContentUris
import android.content.Context
import android.content.IntentSender
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import uniffi.essencia_mobile.TransportHandle

/** One task slot as rendered in a preset card or its configure sheet. */
data class ModelSlotRow(
    val task: ModelTask,
    val ref: String?,
    val name: String,
    val missing: Boolean,
    val hint: String?,
) {
    /** Display label, marking a missing file without extra lookups. */
    val label: String get() = if (missing) "$name (missing)" else name
}

/** One selectable entry in the preset slot picker sheet. */
data class ModelSlotCandidate(
    val ref: String?,
    val label: String,
    val enabled: Boolean,
)

/** Display name for a preset slot ref, or "Not set". */
internal fun slotDisplayName(ref: String?, customs: List<CustomModel>): String {
    if (ref == null) return "Not set"
    return if (ref.startsWith("custom:")) {
        val fileName = ref.removePrefix("custom:")
        customs.firstOrNull { it.fileName == fileName }?.displayName ?: ref
    } else {
        ModelCatalog.modelById(ref)?.displayName ?: ref
    }
}

/**
 * Builds the task list shared by the expanded preset card and the
 * configuring-preset modal sheet. Pure snapshot data — no disk IO.
 */
internal fun buildModelSlotRows(
    preset: ModelPreset,
    customs: List<CustomModel>,
    missingRefs: Set<String>,
): List<ModelSlotRow> = ModelTask.entries.map { task ->
    val ref = preset.refFor(task)
    ModelSlotRow(
        task = task,
        ref = ref,
        name = slotDisplayName(ref, customs),
        missing = ref != null && ref in missingRefs,
        hint = if (task == ModelTask.VISION && ref != null) {
            "Must match the text model"
        } else {
            null
        },
    )
}

/** Picker candidates built from the installed-file snapshot and pairing guard. */
internal fun buildSlotCandidates(
    preset: ModelPreset,
    task: ModelTask,
    customs: List<CustomModel>,
    installedIds: Set<String>,
): List<ModelSlotCandidate> {
    val otherPackId = ModelRegistry.catalogPackIdForRef(
        when (task) {
            ModelTask.TEXT -> preset.visionRef
            ModelTask.VISION -> preset.textRef
            ModelTask.SPEECH -> null
        },
    )
    return buildList {
        add(ModelSlotCandidate(ref = null, label = "Not set", enabled = true))
        customs.filter { ModelImport.kindSupportsTask(it.kind, task) }.forEach { custom ->
            add(
                ModelSlotCandidate(
                    ref = ModelRegistry.customRef(custom.fileName),
                    label = custom.displayName,
                    enabled = true,
                ),
            )
        }
        ModelCatalog.PACKS.forEach { pack ->
            pack.models
                .filter { it.task == task && it.id in installedIds }
                .forEach { model ->
                    val enabled = otherPackId == null || pack.id == otherPackId
                    add(
                        ModelSlotCandidate(
                            ref = model.id,
                            label = model.displayName,
                            enabled = enabled,
                        ),
                    )
                }
        }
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

/**
 * Immutable snapshot of every value the Models UI renders.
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
    val expandedPresets: Set<String> = emptySet(),
    val showPresetNameSheet: Boolean = false,
    val renamingPresetId: String? = null,
    val presetNameDraft: String = "",
    val presetNameError: String? = null,
    val pickerPresetId: String? = null,
    val pickerTask: ModelTask? = null,
    val configuringPresetId: String? = null,
    val pendingDeletePreset: ModelPreset? = null,
    val pendingDeleteCustom: CustomModel? = null,
    val pendingConsentCustom: CustomModel? = null,
    val pendingDeletePackModel: CatalogModel? = null,
    val downloadingId: String? = null,
    val downloadProgress: Float = 0f,
    val benchRunning: Boolean = false,
    val benchSummary: String? = null,
    val packsExpanded: Boolean = false,
    val showImportedFiles: Boolean = false,
    val message: String? = null,
    val messageIsError: Boolean = false,
)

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
    presets: List<ModelPreset> = this.presets,
): ModelsUiState = copy(
    selectedPackId = selectedPackId,
    activeConfigKey = activeConfigKey,
    benchSummary = benchSummary,
    customs = customs,
    presets = presets,
)

/** Guard shared by the UI state and [ModelsController.maybeAutoBench]. */
internal fun ModelsUiState.canAutoBench(hasTransport: Boolean): Boolean =
    !benchRunning && benchSummary == null && hasTransport

/**
 * State holder for the Models screen (embedded Settings > Local AI).
 * Owns download queues, engine checks, custom import/MediaStore deletion,
 * preset CRUD, and all disk existence probes. Disk checks always run on
 * [ioDispatcher] and land in the immutable [ModelsUiState] snapshot.
 */
class ModelsController(
    context: Context,
    private val scope: CoroutineScope,
    private val transport: TransportHandle?,
    private val onActiveConfigChange: () -> Unit,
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
            _state.update {
                it.copy(
                    installedIds = snapshot.installedIds,
                    missingRefs = snapshot.missingRefs,
                    missingActiveTasks = snapshot.missingActiveTasks,
                    activeTextModelReady = snapshot.activeTextModelReady,
                )
            }
        }
    }

    // -- Snapshot-derived helpers (no disk IO) ---------------------------

    fun isPackActive(packId: String): Boolean =
        state.value.activeConfigKey == "pack:$packId"

    fun isPresetActive(presetId: String): Boolean =
        state.value.activeConfigKey == "preset:$presetId"

    fun presetSlotMissing(ref: String?): Boolean =
        ref != null && ref in state.value.missingRefs

    /** Resolved display name for an active-config task slot, or null if unset. */
    fun activeModelName(task: ModelTask): String? {
        val current = state.value
        val config = current.activeConfigKey
        val ref = if (config.startsWith("preset:")) {
            current.presets
                .firstOrNull { it.id == config.removePrefix("preset:") }
                ?.refFor(task)
        } else {
            val pack = ModelCatalog.packById(config.removePrefix("pack:"))
                ?: ModelCatalog.PACKS.first()
            pack.forTask(task)?.id
        } ?: return null
        return slotDisplayName(ref, current.customs)
    }

    fun isPresetIncomplete(preset: ModelPreset): Boolean {
        val missing = state.value.missingRefs
        return ModelTask.entries.any { task ->
            val ref = preset.refFor(task)
            ref == null || ref in missing
        }
    }

    fun slotRows(preset: ModelPreset): List<ModelSlotRow> =
        buildModelSlotRows(preset, state.value.customs, state.value.missingRefs)

    fun pickerCandidates(
        preset: ModelPreset,
        task: ModelTask,
    ): List<ModelSlotCandidate> = buildSlotCandidates(
        preset = preset,
        task = task,
        customs = state.value.customs,
        installedIds = state.value.installedIds,
    )

    fun presetSizeBytes(preset: ModelPreset): Long {
        val customs = state.value.customs
        return ModelTask.entries.sumOf { task ->
            when (val ref = preset.refFor(task)) {
                null -> 0L
                else -> if (ref.startsWith("custom:")) {
                    customs.firstOrNull {
                        ModelRegistry.customRef(it.fileName) == ref
                    }?.sizeBytes ?: 0L
                } else {
                    ModelCatalog.modelById(ref)?.sizeBytes ?: 0L
                }
            }
        }
    }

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

    fun togglePacksExpanded() {
        val expanded = !_state.value.packsExpanded
        _state.update { it.copy(packsExpanded = expanded) }
        if (expanded) refreshInstalledModels()
    }

    fun toggleShowImportedFiles() {
        _state.update { it.copy(showImportedFiles = !it.showImportedFiles) }
    }

    fun toggleExpandedPreset(presetId: String) {
        _state.update { current ->
            val expanded = current.expandedPresets
            current.copy(
                expandedPresets = if (presetId in expanded) {
                    expanded - presetId
                } else {
                    expanded + presetId
                },
            )
        }
    }

    fun openNewPresetSheet() {
        _state.update {
            it.copy(
                renamingPresetId = null,
                presetNameDraft = "",
                presetNameError = null,
                showPresetNameSheet = true,
            )
        }
    }

    fun openRenamePresetSheet(preset: ModelPreset) {
        _state.update {
            it.copy(
                renamingPresetId = preset.id,
                presetNameDraft = preset.name,
                presetNameError = null,
                showPresetNameSheet = true,
            )
        }
    }

    fun dismissPresetNameSheet() {
        _state.update { it.copy(showPresetNameSheet = false) }
    }

    fun updatePresetNameDraft(value: String) {
        _state.update { it.copy(presetNameDraft = value, presetNameError = null) }
    }

    fun openConfiguringPreset(presetId: String?) {
        _state.update { it.copy(configuringPresetId = presetId) }
    }

    fun dismissConfiguringPreset() {
        _state.update { it.copy(configuringPresetId = null) }
    }

    fun openPicker(presetId: String, task: ModelTask) {
        _state.update { it.copy(pickerPresetId = presetId, pickerTask = task) }
    }

    fun dismissPicker() {
        _state.update { it.copy(pickerPresetId = null, pickerTask = null) }
    }

    fun requestDeletePreset(preset: ModelPreset?) {
        _state.update { it.copy(pendingDeletePreset = preset) }
    }

    fun requestDeletePackModel(model: CatalogModel?) {
        _state.update { it.copy(pendingDeletePackModel = model) }
    }

    fun requestDeleteCustom(custom: CustomModel?) {
        _state.update { it.copy(pendingDeleteCustom = custom) }
    }

    fun cancelDownloads() {
        cancelFlag.set(true)
    }

    // -- Preset CRUD ------------------------------------------------------

    fun savePresetName() {
        val current = _state.value
        try {
            val cleanName = ModelRegistry.sanitizePresetName(current.presetNameDraft)
            val renameId = current.renamingPresetId
            var createdPresetId: String? = null
            if (renameId == null) {
                val newPreset = ModelPreset(
                    id = UUID.randomUUID().toString(),
                    name = cleanName,
                    textRef = null,
                    speechRef = null,
                    visionRef = null,
                )
                registry.addPreset(newPreset)
                createdPresetId = newPreset.id
            } else {
                val existing = registry.presetById(renameId) ?: return
                registry.updatePreset(existing.copy(name = cleanName))
            }
            _state.update {
                it.copy(
                    presets = registry.presets(),
                    activeConfigKey = registry.activeConfigKey,
                    showPresetNameSheet = false,
                    presetNameError = null,
                    configuringPresetId = createdPresetId ?: it.configuringPresetId,
                )
            }
            refreshInstalledModels()
        } catch (e: IllegalArgumentException) {
            _state.update {
                it.copy(presetNameError = e.message ?: "Could not save this preset.")
            }
        }
    }

    fun activatePreset(presetId: String) {
        registry.activatePreset(presetId)
        _state.update {
            it.withConfigRefresh(
                activeConfigKey = registry.activeConfigKey,
                benchSummary = registry.benchSummary,
            )
        }
        onActiveConfigChange()
        refreshInstalledModels()
        maybeAutoBench()
    }

    fun chooseSlot(presetId: String, task: ModelTask, ref: String?) {
        val preset = registry.presetById(presetId) ?: return
        val wasActiveText = task == ModelTask.TEXT && registry.isPresetActive(presetId)
        val changedText = wasActiveText && ref != preset.textRef
        try {
            registry.updatePreset(preset.withRef(task, ref))
        } catch (e: IllegalArgumentException) {
            setMessage(e.message ?: "Could not update this preset.", isError = true)
            return
        }
        if (changedText) {
            registry.benchSummary = null
            registry.benchBackend = null
            registry.benchThreads = 0
            registry.benchThreadsBatch = 0
        }
        _state.update {
            it.copy(
                presets = registry.presets(),
                activeConfigKey = registry.activeConfigKey,
                benchSummary = registry.benchSummary,
                pickerPresetId = null,
                pickerTask = null,
            )
        }
        refreshInstalledModels()
        if (changedText) {
            onActiveConfigChange()
            maybeAutoBench()
        }
    }

    fun confirmDeletePreset(preset: ModelPreset) {
        registry.removePreset(preset.id)
        _state.update {
            it.withConfigRefresh(
                activeConfigKey = registry.activeConfigKey,
                benchSummary = registry.benchSummary,
                presets = registry.presets(),
            ).copy(pendingDeletePreset = null)
        }
        onActiveConfigChange()
        refreshInstalledModels()
    }

    // -- Packs + downloads ------------------------------------------------

    fun usePack(pack: ModelPack) {
        registry.selectedPackId = pack.id
        _state.update {
            it.withConfigRefresh(
                activeConfigKey = registry.activeConfigKey,
                benchSummary = registry.benchSummary,
                selectedPackId = pack.id,
            )
        }
        onActiveConfigChange()
        scope.launch {
            val missing = withContext(ioDispatcher) {
                pack.models.filter { !ModelsDiskProbe.isInstalled(it, modelsDir) }
            }
            if (missing.isNotEmpty()) {
                _state.update { it.copy(packsExpanded = true) }
                startDownloads(missing, "${pack.displayName} pack is ready.")
            } else {
                maybeAutoBench()
            }
            refreshInstalledModels()
        }
    }

    /**
     * Downloads [queue] sequentially in one foreground coroutine
     * (ADR-0032): one model at a time so progress/cancel stay honest,
     * the free-space guard runs before each file, and a failure or
     * cancel stops the rest of the queue.
     */
    fun startDownloads(queue: List<CatalogModel>, completionMessage: String?) {
        if (_state.value.downloadingId != null || queue.isEmpty()) return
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

    fun confirmDeletePackModel(model: CatalogModel) {
        scope.launch {
            withContext(ioDispatcher) {
                File(modelsDir, model.fileName).delete()
            }
            refreshInstalledModels()
            _state.update { it.copy(pendingDeletePackModel = null) }
        }
    }

    // -- Custom models ----------------------------------------------------

    fun importCustom(uri: Uri) {
        scope.launch {
            var createdTarget: File? = null
            try {
                val imported = withContext(ioDispatcher) {
                    customDir.mkdirs()
                    val displayName = queryDisplayName(appContext, uri) ?: "model"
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
                        presets = registry.presets(),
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
                    presets = registry.presets(),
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

    // -- Engine check -----------------------------------------------------

    /** Runs the engine check against the active config's text model. */
    fun runEngineCheck() {
        val currentTransport = transport ?: return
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
        if (!_state.value.canAutoBench(hasTransport = transport != null)) return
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

private fun queryDisplayName(context: Context, uri: Uri): String? {
    val cursor = context.contentResolver.query(
        uri,
        arrayOf(OpenableColumns.DISPLAY_NAME),
        null,
        null,
        null,
    )
    cursor?.use {
        if (it.moveToFirst()) {
            val idx = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0) return it.getString(idx)
        }
    }
    return null
}
