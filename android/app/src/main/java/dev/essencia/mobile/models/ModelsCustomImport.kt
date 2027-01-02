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


/**
 * Custom GGUF and LiteRT-LM import, companion-file pairing, validation,
 * and MediaStore delete flows extracted from [ModelsController].
 */
internal class ModelsCustomImportHandler(
    private val appContext: Context,
    private val scope: CoroutineScope,
    private val registry: ModelRegistry,
    private val modelsDir: File,
    private val customDir: File,
    private val _state: MutableStateFlow<ModelsUiState>,
    private val state: StateFlow<ModelsUiState>,
    private val ioDispatcher: CoroutineDispatcher,
    private val onActiveConfigChange: () -> Unit,
    private val onEmbeddingDeleted: () -> Unit,
    private val refreshInstalledModels: () -> Unit,
    private val onSetMessage: (String?, Boolean) -> Unit,
    private val maybeAutoBench: () -> Unit,
    private val currentTextModelKey: () -> String,
    private val resetBenchCalibrationIfNeeded: (String, String) -> Unit,
    private val uniquePresetName: (String) -> String,
    private val useCustomTextFile: (String) -> Unit,
    private val useSpeechModel: (String?) -> Unit,
    private val useEmbeddingModel: (String) -> Unit,
    private val useLitertBundle: (String) -> Unit,
) {
    private fun setMessage(text: String?, isError: Boolean = false) = onSetMessage(text, isError)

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

