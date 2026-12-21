package dev.essencia.mobile.home

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.essencia.mobile.MainActivity
import dev.essencia.mobile.capture.AutoProcessQueue
import dev.essencia.mobile.capture.ClipboardKind
import dev.essencia.mobile.capture.ClipboardReader
import dev.essencia.mobile.capture.ClipboardSuggestion
import dev.essencia.mobile.capture.EngineAlwaysOn
import dev.essencia.mobile.capture.VoiceRecorder
import dev.essencia.mobile.capture.clipboardSuggestionKey
import dev.essencia.mobile.capture.sharedTextBody
import dev.essencia.mobile.capture.sharedTextTitle
import dev.essencia.mobile.capture.withHandledKey
import dev.essencia.mobile.essentialkey.CaptureAccessibles
import dev.essencia.mobile.models.EngineConfig
import dev.essencia.mobile.models.EngineConfigStore
import dev.essencia.mobile.models.InferenceEngine
import dev.essencia.mobile.models.LiteRtImport
import dev.essencia.mobile.models.LiteRtPreset
import dev.essencia.mobile.models.ModelRegistry
import dev.essencia.mobile.models.ModelTask
import dev.essencia.mobile.models.NativeCpuGate
import dev.essencia.mobile.sync.AutoSync
import dev.essencia.mobile.trash.TRASH_LIST_LIMIT
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.essencia_core.CaptureFfi
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_mobile.EngineConfigFfi
import uniffi.essencia_mobile.ProcessCaptureRequestFfi
import uniffi.essencia_mobile.TransportHandle
import uniffi.essencia_mobile.setPrefixCacheDir

/** Recording timer label, e.g. "1:05" (minutes not wrapped). */
fun formatElapsed(ms: Long): String {
    val totalSeconds = ms / 1000
    return "%d:%02d".format(totalSeconds / 60, totalSeconds % 60)
}

/** Captures per Library page (ADR-0076); the first load is one page. */
const val CAPTURE_PAGE_SIZE = 50

/** Display name for a shared image URI, or a generic title. */
private fun sharedImageTitle(context: Context, uri: Uri): String {
    try {
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor ->
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index >= 0 && cursor.moveToFirst()) {
                cursor.getString(index)?.takeIf { it.isNotBlank() }?.let { return it }
            }
        }
    } catch (e: Exception) {
        // Fall through to the generic title below.
    }
    return "Shared image"
}

/** Engine inputs resolved for one Process tap (ADR-0008 slices 3–5). */
data class ProcessSelection(
    val textModelPath: String,
    val textThreads: Int,
    /** Prefill/batch threads (vision encoder + whisper); resolved with
     *  the decode-thread fallback in [resolveSelection]. */
    val textThreadsBatch: Int,
    val speechModelPath: String,
    val visionProjectorPath: String,
    val gateBlocked: Boolean,
    val engineConfig: EngineConfig = EngineConfig(),
    val reasoningAllowed: Boolean = true,
)

/**
 * Scaffold-owned capture processing (ADR-0010/0011): manual Process,
 * the automatic foreground queue, engine warm/unload lifecycle, and
 * the shared notice/error banner state. Lives above the tabs so
 * switching destinations never cancels an in-flight process.
 * Handle/transport/notes are read through lambdas over scaffold
 * state, so one instance serves the whole workspace session.
 */
class CaptureProcessor(
    private val scope: CoroutineScope,
    private val context: Context,
    private val getHandle: () -> CoreHandle?,
    private val getTransport: () -> TransportHandle?,
    private val getNotes: () -> List<CaptureFfi>,
    private val setNotes: (List<CaptureFfi>) -> Unit,
    private val onTrashed: () -> Unit = {},
) {
    var processingNoteId by mutableStateOf<String?>(null)
    var notice by mutableStateOf<String?>(null)
    var error by mutableStateOf<String?>(null)
    var notesLoaded by mutableStateOf(false)

    // Experimental LiteRT-LM engine (2026-12-19): the scaffold-owned
    // driver instance (lazy, single-threaded) plus the one-tap
    // fallback notice — set when the experimental engine cannot run
    // (model missing / init failure), cleared by the user switching
    // back to llama.cpp (Stable).
    // [liteRtLock] serializes every access: the driver is created/used
    // on Dispatchers.IO inside processing while close paths run on the
    // main thread (idle unload, one-tap fallback, dispose).
    private val liteRtLock = Any()
    private var liteRtDriver: LiteRtEngineDriver? = null

    /** Absolute path of the bundle [liteRtDriver] was created for —
      *  a change (built-in <-> imported `.litertlm`) recreates it. */
    private var liteRtDriverModelPath: String? = null
    var engineFallbackNotice by mutableStateOf<String?>(null)

    // Clipboard suggestion (ADR-0089): the current probe result
    // awaiting Capture/Dismiss. Dismissed or captured content is
    // remembered by hashed key — persisted across restarts
    // (recent 100, digests only) so the same clipboard content is
    // never re-suggested; a different clip replaces the suggestion.
    var clipboardSuggestion by mutableStateOf<ClipboardSuggestion?>(null)
    private var clipboardHandledKeys: MutableList<String>? = null
    private var clipboardProbeSeq = 0

    /** Handled keys, loaded from prefs on first use this process. */
    /** A local user write landed: debounce a silent LAN auto-sync. */
    private fun noteWritten() {
        AutoSync.schedule(context)
    }

    private fun handledClipboardKeys(): MutableList<String> {
        val existing = clipboardHandledKeys
        if (existing != null) return existing
        val loaded = CaptureAccessibles.clipboardHandledKeys(context).toMutableList()
        clipboardHandledKeys = loaded
        return loaded
    }

    private fun rememberHandledClipboard(key: String) {
        val updated = withHandledKey(
            handledClipboardKeys(),
            key,
        )
        clipboardHandledKeys = updated.toMutableList()
        CaptureAccessibles.setClipboardHandledKeys(context, updated)
    }

    // Library paging (ADR-0076): the scaffold list grows page by
    // page; `hasMoreNotes` starts optimistic and only an empty/short
    // page clears it. Kind totals always describe the whole
    // workspace (store counts), never the loaded pages.
    var hasMoreNotes by mutableStateOf(true)
    var loadingMoreNotes by mutableStateOf(false)
    var captureKindCounts by mutableStateOf<Map<String, Int>>(emptyMap())

    // Trashed captures for the Library Trash pill (2026-12-14):
    // the active notes list never contains them; loaded on
    // demand (Trash screen stays the restore/delete surface).
    var trashedNotes by mutableStateOf<List<CaptureFfi>>(emptyList())

    // Voice capture (ADR-0012 hotkeys + assistant): recorder state is
    // scaffold-owned since the For You rework (ADR-0017) removed the
    // in-app capture UI — hotkey voice requests land here directly and
    // the scaffold renders recording chrome (dot + timer + Stop).
    var recording by mutableStateOf(false)
    var recordingElapsedMs by mutableStateOf(0L)
    private var recordingFile: File? = null
    private val voiceRecorder = VoiceRecorder(context)

    /** Set by the composing owner to launch the mic permission request. */
    var micPermissionRequest: () -> Unit = {}

    fun recorderElapsedMs(): Long = voiceRecorder.elapsedMs()

    /**
     * Probe the clipboard for a capture suggestion (ADR-0089).
     * Runs on foreground resume (the only moment Android allows
     * the read): a text or image clip becomes a banner suggestion
     * unless it was already dismissed/captured this session.
     * An empty/unreadable clipboard leaves any showing suggestion
     * alone; stale probe results are dropped by sequence.
     */
    fun probeClipboard() {
        if (!CaptureAccessibles.clipboardSuggestEnabled(context)) {
            clipboardSuggestion = null
            return
        }
        val seq = ++clipboardProbeSeq
        scope.launch {
            val found = withContext(Dispatchers.IO) {
                ClipboardReader.probe(context)
            } ?: return@launch
            if (seq != clipboardProbeSeq) return@launch
            val key = clipboardSuggestionKey(found)
            if (key in handledClipboardKeys()) {
                clipboardSuggestion = null
                return@launch
            }
            val current = clipboardSuggestion
            if (current != null && clipboardSuggestionKey(current) == key) {
                return@launch
            }
            clipboardSuggestion = found
        }
    }

    /** Dismiss the suggestion; this content is remembered
     *  (persistently) and not offered again. */
    fun dismissClipboardSuggestion() {
        val current = clipboardSuggestion ?: return
        rememberHandledClipboard(clipboardSuggestionKey(current))
        clipboardSuggestion = null
    }

    /** Clear a showing suggestion without marking it handled
     *  (suggestions turned off in Settings, ADR-0089). */
    fun clearClipboardSuggestion() {
        clipboardSuggestion = null
    }

    /**
     * Capture the showing suggestion: text saves as a note through
     * the same intake as share-sheet text (title derived from the
     * first line; body is the *full* clipboard text re-read at tap
     * time, falling back to the probe-capped preview), an image
     * streams into the blob store like a shared image. Saving
     * marks the content handled; a failed save restores the
     * suggestion so nothing is silently lost.
     */
    fun captureClipboardSuggestion() {
        val suggestion = clipboardSuggestion ?: return
        val current = getHandle() ?: return
        clipboardSuggestion = null
        val key = clipboardSuggestionKey(suggestion)
        scope.launch {
            try {
                val saved = withContext(Dispatchers.IO) {
                    when (suggestion.kind) {
                        ClipboardKind.TEXT -> {
                            val full = ClipboardReader.readFullText(context)
                                ?: suggestion.text.orEmpty()
                            current.saveNote(
                                title = sharedTextTitle(full, fallback = "Clipboard note"),
                                body = sharedTextBody(full),
                                createdAt = null,
                            )
                        }
                        ClipboardKind.IMAGE -> {
                            val uri = Uri.parse(suggestion.imageUriString)
                            val file = File(
                                context.cacheDir,
                                "clipboard-${System.currentTimeMillis()}.img",
                            )
                            try {
                                val input = context.contentResolver.openInputStream(uri)
                                    ?: throw IllegalStateException("could not read clipboard image")
                                input.use { stream ->
                                    file.outputStream().use { stream.copyTo(it) }
                                }
                                current.saveImageCapture(
                                    file.absolutePath,
                                    sharedImageTitle(context, uri),
                                    File(context.filesDir, "blobs").absolutePath,
                                )
                            } finally {
                                runCatching { file.delete() }
                            }
                        }
                    }
                }
                rememberHandledClipboard(key)
                refreshNotes()
                noteWritten()
                // Silent success (ADR-0067 pattern, requested
                // 2026-12-13): no notice banner — the suggestion
                // disappearing is the confirmation. Errors above
                // still surface.
                maybeAutoProcess(saved.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                clipboardSuggestion = suggestion
                error = e.message ?: "failed to save clipboard capture"
            }
        }
    }

    /** Entry point for hotkey/assistant voice requests (ADR-0012). */
    fun requestVoiceCapture() {
        if (getHandle() == null) return
        warmEngine()
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            startRecording()
        } else {
            micPermissionRequest()
        }
    }

    fun startRecording() {
        if (getHandle() == null) return
        scope.launch {
            try {
                val dir = File(context.filesDir, "audio")
                val file = File(dir, "voice-${System.currentTimeMillis()}.wav")
                val started = withContext(Dispatchers.IO) { voiceRecorder.start(file) }
                if (!started) {
                    error = "Microphone could not start recording."
                } else {
                    recordingFile = file
                    recordingElapsedMs = 0L
                    recording = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "recording failed to start"
            }
        }
    }

    fun stopRecording() {
        val current = getHandle() ?: return
        val file = recordingFile ?: return
        scope.launch {
            try {
                val durationMs = withContext(Dispatchers.IO) { voiceRecorder.stop() }
                recording = false
                recordingFile = null
                recordingElapsedMs = 0L
                val saved = withContext(Dispatchers.IO) {
                    current.saveVoiceNote(
                        title = "Voice note",
                        audioPath = file.absolutePath,
                        durationMs = durationMs.toULong(),
                        blobDir = File(
                            context.filesDir,
                            "blobs",
                        ).absolutePath,
                    )
                }
                refreshNotes()
                noteWritten()
                notice = if (AutoProcessQueue.isEnabled(context)) {
                    "Voice note saved (${saved.audioDuration ?: ""}). Processing on-device…"
                } else {
                    "Voice note saved (${saved.audioDuration ?: ""}). " +
                        "Tap Process to transcribe it on-device."
                }
                maybeAutoProcess(saved.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                recording = false
                error = e.message ?: "could not save voice note"
            }
        }
    }

    suspend fun refreshNotes() {
        val current = getHandle() ?: return
        // Reload at least one page, and at least what is already
        // loaded, so a refresh after deep paging (or a mutation)
        // never collapses the Library back to the first page.
        val wanted = maxOf(CAPTURE_PAGE_SIZE, getNotes().size)
        val (list, counts) = withContext(Dispatchers.IO) {
            current.listCaptures(wanted.toUInt()) to current.captureKindCounts()
        }
        setNotes(list)
        captureKindCounts = counts.associate { it.kind to it.count.toInt() }
        hasMoreNotes = list.size >= wanted
        notesLoaded = true
    }

    /** Loads the trashed captures behind the Library Trash pill. */
    suspend fun refreshTrashedNotes() {
        val current = getHandle() ?: return
        try {
            trashedNotes = withContext(Dispatchers.IO) {
                current.listTrashedCaptures(TRASH_LIST_LIMIT)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            trashedNotes = emptyList()
        }
    }

    /** Append the next Library page after the last loaded capture. */
    fun loadMoreNotes() {
        val current = getHandle() ?: return
        if (loadingMoreNotes || !hasMoreNotes) return
        val cursor = getNotes().lastOrNull()?.id ?: return
        loadingMoreNotes = true
        scope.launch {
            try {
                val page = withContext(Dispatchers.IO) {
                    current.listCapturesPage(CAPTURE_PAGE_SIZE.toUInt(), cursor)
                }
                if (page.isNotEmpty()) {
                    val known = getNotes().mapTo(HashSet()) { it.id }
                    setNotes(getNotes() + page.filter { it.id !in known })
                }
                hasMoreNotes = page.size >= CAPTURE_PAGE_SIZE
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                hasMoreNotes = false
                error = e.message ?: "could not load more captures"
            } finally {
                loadingMoreNotes = false
            }
        }
    }

    fun trashNote(note: CaptureFfi) {
        val current = getHandle() ?: return
        scope.launch {
            try {
                trashCaptureAndRefresh(
                    trash = { withContext(Dispatchers.IO) { current.trashCapture(note.id) } },
                    refreshNotes = { refreshNotes() },
                    refreshTrashedNotes = { refreshTrashedNotes() },
                    noteWritten = { noteWritten() },
                    onTrashed = { onTrashed() },
                )
                // Silent (requested 2026-12-13): the card leaving
                // the list is the confirmation; no notice banner.
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "could not trash note"
            }
        }
    }

    /** Restores a trashed capture (Trash inspector/Library Trash). */
    fun restoreNote(note: CaptureFfi) {
        val current = getHandle() ?: return
        scope.launch {
            try {
                withContext(Dispatchers.IO) { current.restoreCapture(note.id) }
                refreshNotes()
                refreshTrashedNotes()
                noteWritten()
                onTrashed()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "could not restore note"
            }
        }
    }

    /**
     * One-tap restore of an auto-discarded screenshot (2026-12-18):
     * re-attach the preserved blob (processing never deletes it),
     * clear the discard flag through the AI-group writer, and drop
     * the local store entry. Silent on success — the restored image
     * appearing is the confirmation.
     */
    fun restoreDiscardedImage(note: CaptureFfi) {
        val current = getHandle() ?: return
        val blobHash = DiscardedImageStore.savedHash(context, note.id) ?: return
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val blobDir = File(context.filesDir, "blobs")
                    val blobFile = File(blobDir, blobHash)
                    current.replaceCaptureImage(
                        note.id,
                        blobFile.absolutePath,
                        blobDir.absolutePath,
                    )
                    current.enrichCaptureAi(
                        id = note.id,
                        summary = null,
                        transcript = null,
                        imageCaption = null,
                        aiStatus = note.aiStatus,
                        aiDiscardedImage = false,
                    )
                }
                DiscardedImageStore.clear(context, note.id)
                refreshNotes()
                noteWritten()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "could not restore image"
            }
        }
    }

    /** Permanently deletes a trashed capture (confirmed in the
     *  trash-tailored inspector before this is called). */
    fun deleteCaptureForever(note: CaptureFfi) {
        val current = getHandle() ?: return
        scope.launch {
            try {
                withContext(Dispatchers.IO) { current.deleteCapture(note.id) }
                refreshNotes()
                refreshTrashedNotes()
                noteWritten()
                onTrashed()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "could not delete note forever"
            }
        }
    }

    /** Replace a capture's collection memberships (ADR-0079). */
    fun setCaptureCollections(note: CaptureFfi, collectionIds: List<String>) {
        val current = getHandle() ?: return
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    current.setCaptureCollections(note.id, collectionIds)
                }
                refreshNotes()
                noteWritten()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "could not update collections"
            }
        }
    }

    suspend fun resolveSelection(): ProcessSelection =
        withContext(Dispatchers.IO) {
                        val registry = ModelRegistry(context)
                        val resolvedText = registry.resolvedModelPath(ModelTask.TEXT)
                        val resolvedSpeech = registry.resolvedModelPath(ModelTask.SPEECH)
                        val resolvedVision = registry.resolvedModelPath(ModelTask.VISION)
                        val engineConfig = EngineConfigStore.load(context)
                        val supported = NativeCpuGate.deviceSupported()
                        val gateBlocked = !supported &&
                            (
                                resolvedText != null ||
                                    resolvedSpeech != null ||
                                    resolvedVision != null
                                )
                        ProcessSelection(
                            textModelPath = if (
                                resolvedText != null && supported
                            ) {
                                resolvedText
                            } else {
                                ""
                            },
                            textThreads = if (
                                resolvedText != null && supported
                            ) {
                                registry.benchThreads
                            } else {
                                0
                            },
                            // Split decode/prefill threads: 0 falls back to
                            // benchThreads so pre-split installs are unchanged.
                            textThreadsBatch = if (
                                resolvedText != null && supported
                            ) {
                                ModelRegistry.effectiveThreadsBatch(
                                    registry.benchThreads,
                                    registry.benchThreadsBatch,
                                )
                            } else {
                                0
                            },
                            speechModelPath = if (
                                resolvedSpeech != null && supported
                            ) {
                                resolvedSpeech
                            } else {
                                ""
                            },
                            visionProjectorPath = if (
                                resolvedVision != null && supported
                            ) {
                                resolvedVision
                            } else {
                                ""
                            },
                            gateBlocked = gateBlocked,
                            engineConfig = engineConfig,
                            reasoningAllowed = registry.isReasoningAllowed(),
                        )
        }

    private var activeJob: Job? = null
    private val cancelRequested = AtomicBoolean(false)

    /** Requests cancellation of the currently running capture processing job. */
    fun cancelProcessing() {
        cancelRequested.set(true)
        activeJob?.cancel()
    }

    // Shared manual/automatic processing (ADR-0010): loads the
    // engine, runs the pipeline, unloads — one capture at a time.
    fun processNote(note: CaptureFfi, onDone: () -> Unit = {}) {
        val currentTransport = getTransport() ?: return
        val currentHandle = getHandle() ?: return
        processingNoteId = note.id
        cancelRequested.set(false)
        // Dequeue before entering native inference so a native abort/OOM
        // never leaves the offending capture stuck at the queue head.
        AutoProcessQueue.remove(context, note.id)
        activeJob = scope.launch {
            var liteRtAttempted = false
            try {
                val blobDir = File(
                    context.filesDir,
                    "blobs",
                ).absolutePath
                // Native engines (ADR-0008
                // slices 3-4): pass the registry's
                // installed text/speech models only
                // when this CPU passes the feature
                // gate; otherwise empty paths ->
                // honest deterministic fallback.
                val selection = resolveSelection()
                val effectiveReasoning =
                    selection.engineConfig.enableReasoning && selection.reasoningAllowed
                // Experimental engine routing (2026-12-19): the
                // persisted InferenceEngine decides between the linked
                // llama.cpp backend (default, untouched) and the
                // LiteRT-LM driver bridge. The ACTIVE bundle is the
                // selected imported .litertlm when present, else the
                // built-in Gemma 4 E2B (custom import, 2026-12-20). A
                // missing bundle is a user-fixable state, not a
                // processing failure: offer the one-tap fallback
                // instead of an error.
                val useLiteRt =
                    selection.engineConfig.engine == InferenceEngine.LITERT_EXPERIMENTAL
                val liteRtActiveFile = if (useLiteRt) {
                    LiteRtImport.activeModelFile(
                        File(context.filesDir, "models"),
                        selection.engineConfig.activeLiteRtPresetId,
                    )
                } else {
                    null
                }
                if (useLiteRt && liteRtActiveFile == null) {
                    engineFallbackNotice =
                        if (selection.engineConfig.activeLiteRtPresetId == LiteRtPreset.ID) {
                            "Gemma 4 E2B (Experimental) is not downloaded. " +
                                "Download it in Settings > Local Models, or switch " +
                                "back to llama.cpp (Stable)."
                        } else {
                            "The selected LiteRT-LM model is missing. " +
                                "Pick another preset in Settings > Local Models, or " +
                                "switch back to llama.cpp (Stable)."
                        }
                    return@launch
                }
                val outcome = withContext(Dispatchers.IO) {
                    if (cancelRequested.get()) {
                        throw CancellationException("capture processing cancelled")
                    }
                    // Invisible disk tier for the SYSTEM_PROMPT prefix
                    // cache: app-owned cache dir handed to the native
                    // engine once per run; save/restore happen under the
                    // hood (fail-open, no UI, no capture-logic change).
                    setPrefixCacheDir(File(context.cacheDir, "prefix_cache").apply { mkdirs() }.absolutePath)
                    val request = ProcessCaptureRequestFfi(
                        captureId = note.id,
                        blobDir = blobDir,
                        textModelPath = selection.textModelPath,
                        textThreads = selection.textThreads.toUInt(),
                        textThreadsBatch = selection.textThreadsBatch.toUInt(),
                        speechModelPath = selection.speechModelPath,
                        visionProjectorPath =
                            selection.visionProjectorPath,
                        engineConfig =
                            EngineConfigFfi(
                                nCtx =
                                    selection.engineConfig.contextTokens.toUInt(),
                                maxTokens =
                                    selection.engineConfig.maxTokens.toUInt(),
                                temperature =
                                    selection.engineConfig.temperature,
                                extraInstructions =
                                    selection.engineConfig.extraInstructions,
                                enableReasoning = effectiveReasoning,
                                autoDiscardScreenshots =
                                    selection.engineConfig.autoDiscardScreenshots,
                            ),
                    )
                    if (useLiteRt) {
                        liteRtAttempted = true
                        // RAM honesty: drop the resident llama.cpp
                        // engines before LiteRT-LM loads its bundle.
                        runCatching { currentTransport.unloadProcessingEngine() }
                        val driver = liteRtDriverOrCreate(liteRtActiveFile)
                            ?: throw IllegalStateException(
                                "selected LiteRT-LM model is not available",
                            )
                        currentTransport.processAndApplyCaptureWithDriver(request, driver)
                    } else {
                        // Stable path unchanged — but free the
                        // experimental engine's memory first if it was
                        // previously active.
                        closeLiteRtDriver()
                        currentTransport.processAndApplyCapture(request)
                    }
                }
                // Non-destructive auto-discard (2026-12-18): remember
                // the preserved blob hash while the image is hidden;
                // a run that hides nothing forgets any stale entry.
                val discardedHash = outcome.discardedImageHash
                if (discardedHash != null) {
                    DiscardedImageStore.save(context, note.id, discardedHash)
                } else {
                    DiscardedImageStore.clear(context, note.id)
                }
                // Rust has already committed to SQLite by the time the
                // synchronous JNI call above returns, so refresh even when
                // cancelProcessing() landed mid-flight — skipping it would
                // leave the UI stale against the store. The cancellation
                // guard stays only BEFORE entering processAndApplyCapture()
                // (see above). A mid-flight cancel also cancels this job,
                // and a suspending call from a cancelled job throws before
                // doing anything, so run the refresh on the scaffold scope
                // when this job is no longer active.
                if (isActive) {
                    refreshNotes()
                    noteWritten()
                } else {
                    scope.launch {
                        refreshNotes()
                        noteWritten()
                    }
                }
                // Silent on success (ADR-0067): the orbiting border
                // stops, the AI title/summary land on the card, and
                // the pending count moves — the old "Processed
                // (mode, status, n task(s) created)." banner only
                // restated those, permanently. Only the degraded
                // path still speaks: a CPU-gate fallback the user
                // would otherwise never be told about.
                if (selection.gateBlocked) {
                    notice = "Fallback used: this device lacks the " +
                        "ARM features the engine needs."
                }
                // Experimental engine honesty (2026-12-19): a driver
                // error never throws into Kotlin — Rust maps it to
                // aiStatus "fallback" — so a silent clear would hide
                // liteRtDriver.lastError completely. Surface it with
                // the one-tap fallback instead; only a genuinely clean
                // run retires the notice.
                val liteRtError = if (useLiteRt) {
                    synchronized(liteRtLock) { liteRtDriver?.lastError }
                } else {
                    null
                }
                if (useLiteRt && (outcome.aiStatus == "fallback" || liteRtError != null)) {
                    engineFallbackNotice =
                        "LiteRT-LM fell back: " +
                            (liteRtError ?: "pipeline reported \"${outcome.aiStatus}\"") +
                            ". Switch back to llama.cpp (Stable), or " +
                            "re-download the experimental model."
                } else {
                    engineFallbackNotice = null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (liteRtAttempted) {
                    // Experimental engine failure (init/JNI/generation):
                    // clear user-facing notice + one-tap fallback back
                    // to llama.cpp (Stable) instead of a bare error.
                    engineFallbackNotice =
                        "LiteRT-LM engine failed: " +
                            (e.message ?: "unknown error") +
                            ". Switch back to llama.cpp (Stable), or " +
                            "re-download the experimental model."
                } else {
                    error = e.message ?: "processing failed"
                }
            } finally {
                val cleared = finishActiveProcessing(
                    currentProcessingId = processingNoteId,
                    finishedId = note.id,
                    cancelFlag = cancelRequested,
                )
                if (cleared) {
                    processingNoteId = null
                    activeJob = null
                }
                onDone()
            }
        }
    }

    /** Serializes queue-drain iterations off the main thread: queue
      *  claims and the fallback store lookup are blocking reads that
      *  must never run on the caller's (main) thread, and the single
      *  worker keeps iterations from overlapping. */
    private val drainExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "essencia-queue-drain").apply { isDaemon = true }
    }

    /** Drain the persistent auto-process queue while foreground. */
    fun drainQueue() {
        drainExecutor.execute { drainQueueIteration() }
    }

    private fun drainQueueIteration() {
        drainQueueNext(
            storage = AutoProcessQueue.storageFor(context),
            canDrain = {
                processingNoteId == null &&
                    getHandle() != null &&
                    getTransport() != null &&
                    notesLoaded &&
                    AutoProcessQueue.isEnabled(context)
            },
            findNote = { id -> getNotes().firstOrNull { it.id == id } },
            // Stale-snapshot fallback (back-to-back capture race): a capture
            // claimed while an earlier inference was mid-flight can be absent
            // from the in-memory list until the next refreshNotes() lands.
            // One authoritative by-id fetch on the drain worker decides
            // missing-vs-stale before the capture is dropped from the queue;
            // errors degrade to a skip exactly like a genuine miss.
            fallbackFind = { id ->
                val current = getHandle() ?: return@drainQueueNext null
                runCatching { current.getCapture(id) }.getOrNull()
            },
            // Chain the next iteration through the same worker: this
            // callback fires from processNote's completion on the
            // scaffold (main) scope, and the next iteration's store
            // reads are blocking.
            startProcess = { note, _ -> processNote(note) { drainQueue() } },
        )
    }

    fun maybeAutoProcess(captureId: String) {
        if (!AutoProcessQueue.isEnabled(context)) return
        AutoProcessQueue.enqueue(context, captureId)
        drainQueue()
    }

    // Pre-warm (ADR-0011): resident engines load on engagement so the
    // next process starts at prefill; unloaded after 120 s idle or when
    // this tab leaves composition. Best-effort — failures surface at
    // process time as before.
    fun warmEngine() {
        // Experimental engine: no llama pre-warm — LiteRT-LM inits
        // lazily on first generate (and the two engines must never
        // hold model RAM at once).
        if (EngineConfigStore.load(context).engine ==
            InferenceEngine.LITERT_EXPERIMENTAL
        ) {
            return
        }
        val currentTransport = getTransport() ?: return
        scope.launch {
            val selection = resolveSelection()
            if (selection.textModelPath.isEmpty() &&
                selection.speechModelPath.isEmpty()
            ) {
                return@launch
            }
            withContext(Dispatchers.IO) {
                runCatching {
                    currentTransport.warmProcessingEngine(
                        selection.textModelPath,
                        selection.speechModelPath,
                    )
                }
            }
        }
    }

    fun unloadEngine() {
        // Idle/dispose teardown also releases the experimental engine
        // (same RAM rule as the whisper hand-off); it re-inits lazily
        // on the next experimental capture.
        closeLiteRtDriver()
        val currentTransport = getTransport() ?: return
        unloadExecutor.execute {
            runCatching { currentTransport.unloadProcessingEngine() }
        }
    }

    // -- Experimental LiteRT-LM driver lifecycle ------------------------

    /** Lazy scaffold-owned driver for [activeFile] — the ACTIVE bundle
      *  (built-in Gemma 4 E2B or the selected imported `.litertlm`,
      *  custom import 2026-12-20), resolved by the caller. When the
      *  active model path changes, the old driver is closed before a
      *  new one is created for the new file. Null input (nothing
      *  installed) returns null — an honest missing-model state.
      *  Serialized under [liteRtLock]: callers run on Dispatchers.IO
      *  inside processing, and close paths run on the main thread. */
    private fun liteRtDriverOrCreate(activeFile: File?): LiteRtEngineDriver? {
        val activePath = activeFile?.absolutePath ?: return null
        return synchronized(liteRtLock) {
            liteRtDriver?.let { existing ->
                if (!existing.isClosed) {
                    if (liteRtDriverModelPath == activePath) return@synchronized existing
                    // Active bundle switched (built-in <-> imported):
                    // release the old engine before loading the new one.
                    existing.close()
                }
            }
            LiteRtEngineDriver(
                modelFile = File(activePath),
                // Device finding: Engine.initialize() writes compiled cache
                // files — hand it a directory that provably exists, under
                // context.cacheDir (OS-cleanable, never backup scope).
                cacheDir = File(context.cacheDir, "litert_cache").apply { mkdirs() },
            ).also {
                liteRtDriver = it
                liteRtDriverModelPath = activePath
            }
        }
    }

    /** Terminal release of the experimental engine (engine switch,
      *  idle unload): idempotent, frees its model memory. The swap is
      *  taken under [liteRtLock] and the native close runs on the
      *  unload worker — never on the caller's (main) thread. */
    private fun closeLiteRtDriver() {
        val driver = synchronized(liteRtLock) {
            val pending = liteRtDriver
            liteRtDriver = null
            liteRtDriverModelPath = null
            pending
        } ?: return
        unloadExecutor.execute { driver.close() }
    }

    /** Scaffold-owned "Test engine" probe (Settings > Local Models): runs
      *  [LiteRtEngineDriver.probe] on IO against the ACTIVE bundle; a
      *  missing bundle degrades to an honest Failure instead of
      *  initializing nothing. */
    fun probeLiteRtEngine(onResult: (LiteRtProbeResult) -> Unit) {
        val config = EngineConfigStore.load(context)
        val activeFile = LiteRtImport.activeModelFile(
            File(context.filesDir, "models"),
            config.activeLiteRtPresetId,
        )
        if (activeFile == null) {
            onResult(
                LiteRtProbeResult.Failure(
                    if (config.activeLiteRtPresetId == LiteRtPreset.ID) {
                        "Gemma 4 E2B (Experimental) is not downloaded."
                    } else {
                        "The selected LiteRT-LM model is missing."
                    },
                ),
            )
            return
        }
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    liteRtDriverOrCreate(activeFile)?.probe()
                        ?: LiteRtProbeResult.Failure("probe failed")
                }.getOrElse {
                    LiteRtProbeResult.Failure(it.message ?: "probe failed")
                }
            }
            onResult(result)
        }
    }

    /** One-tap fallback (notice action): persist llama.cpp (Stable),
      *  release the experimental engine, and confirm with a notice. */
    fun fallbackToStableEngine() {
        EngineConfigStore.fallbackToStableEngine(context)
        closeLiteRtDriver()
        engineFallbackNotice = null
        notice = "Switched back to llama.cpp (Stable)."
    }

    private companion object {
        /** Serializes engine unloads off the main thread on a daemon
         *  worker that cannot leak past the process. */
        val unloadExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "essencia-engine-unload").apply { isDaemon = true }
        }
    }

}

@Composable
fun rememberCaptureProcessor(
    handle: CoreHandle?,
    transport: TransportHandle?,
    getNotes: () -> List<CaptureFfi>,
    setNotes: (List<CaptureFfi>) -> Unit,
    onTrashed: () -> Unit = {},
    sharedTextState: MutableState<String?>,
    captureModeState: MutableState<String?>,
    pendingImageUrisState: MutableState<List<Uri>>,
    // App-shortcut "Sync now" (ADR-0097 addendum): scaffold-owned
    // (permission + SyncService start live there); latest carried
    // via rememberUpdatedState like handle/transport above.
    onSyncRequest: () -> Unit = {},
): CaptureProcessor {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    // rememberUpdatedState, not bare parameter capture: lambdas created
    // inside remember{} would otherwise freeze the first-composition
    // (null) handle/transport forever — manual Process and hotkey voice
    // silently no-oped on device (found during ADR-0017 verification).
    val currentHandle by rememberUpdatedState(handle)
    val currentTransport by rememberUpdatedState(transport)
    val currentOnSyncRequest by rememberUpdatedState(onSyncRequest)
    val processor = remember {
        CaptureProcessor(
            scope = scope,
            context = context,
            getHandle = { currentHandle },
            getTransport = { currentTransport },
            getNotes = getNotes,
            setNotes = setNotes,
            onTrashed = onTrashed,
        )
    }

    LaunchedEffect(transport) {
        processor.warmEngine()
    }

    // Mic permission for hotkey voice capture (ADR-0012): prime at the
    // moment of need; denial surfaces honestly and capture stays usable
    // through every other path.
    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            processor.startRecording()
        } else {
            processor.error = "Microphone permission denied — voice notes are unavailable."
        }
    }
    SideEffect {
        processor.micPermissionRequest = {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    // Share-sheet capture (M1): once the workspace is open, turn any
    // pending ACTION_SEND text into a note (capture never waits).
    LaunchedEffect(handle, sharedTextState.value) {
        val text = sharedTextState.value ?: return@LaunchedEffect
        val current = handle ?: return@LaunchedEffect
        try {
            val saved = withContext(Dispatchers.IO) {
                current.saveNote(
                    title = sharedTextTitle(text),
                    body = sharedTextBody(text),
                    createdAt = null,
                )
            }
            sharedTextState.value = null
            processor.refreshNotes()
            AutoSync.schedule(context)
            processor.maybeAutoProcess(saved.id)
            processor.notice = "Shared text saved as a note."
        } catch (e: CancellationException) {
            // Effect relaunched (state write above cancels this job);
            // cancellation is not an intake failure.
            throw e
        } catch (e: Exception) {
            sharedTextState.value = null
            processor.error = e.message ?: "failed to save shared text"
        }
    }

    // Share-sheet images (ADR-0012): stream each URI to a temp file,
    // save through the workspace core, then auto-process like any
    // other capture. Runs once per delivered intent batch.
    LaunchedEffect(pendingImageUrisState.value, handle) {
        val uris = pendingImageUrisState.value
        if (uris.isEmpty()) return@LaunchedEffect
        val current = handle ?: return@LaunchedEffect
        pendingImageUrisState.value = emptyList()
        uris.forEach { uri ->
            try {
                val saved = withContext(Dispatchers.IO) {
                    val file = File(
                        context.cacheDir,
                        "shared-${System.currentTimeMillis()}.img",
                    )
                    try {
                        val input = context.contentResolver.openInputStream(uri)
                            ?: throw IllegalStateException("could not read shared image")
                        input.use { stream ->
                            file.outputStream().use { stream.copyTo(it) }
                        }
                        current.saveImageCapture(
                            file.absolutePath,
                            sharedImageTitle(context, uri),
                            File(context.filesDir, "blobs").absolutePath,
                        )
                    } finally {
                        runCatching { file.delete() }
                    }
                }
                processor.refreshNotes()
                AutoSync.schedule(context)
                processor.notice = "Shared image saved."
                processor.maybeAutoProcess(saved.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                processor.error = e.message ?: "failed to save shared image"
            }
        }
    }

    // Capture-entry modes (ADR-0012): hotkey/notification/assistant
    // voice requests land here once the workspace is open, on any
    // tab. Screenshot+input combos no longer pass through here —
    // the service opens the standalone composer activity directly
    // (ADR-0039). The mode is consumed only once the handle exists.
    LaunchedEffect(captureModeState.value, handle) {
        val mode = captureModeState.value ?: return@LaunchedEffect
        handle ?: return@LaunchedEffect
        captureModeState.value = null
        if (mode == MainActivity.MODE_VOICE) {
            processor.requestVoiceCapture()
        } else if (mode == MainActivity.MODE_SYNC) {
            currentOnSyncRequest()
        }
        // MODE_NOTE ("Open Essencia") and anything else: opening the
        // app is the whole action.
    }

    // Recording timer + engine idle unload (ADR-0011): 120 s without
    // processing or recording drops the resident models.
    LaunchedEffect(processor.recording) {
        while (processor.recording) {
            processor.recordingElapsedMs = processor.recorderElapsedMs()
            delay(200)
        }
    }
    LaunchedEffect(processor.processingNoteId, processor.recording) {
        delay(120_000)
        // "Keep AI engine always on" (ADR-0034) disables the idle
        // unload entirely while the process lives.
        if (processor.processingNoteId == null && !processor.recording &&
            !EngineAlwaysOn.isEnabled(context)
        ) {
            processor.unloadEngine()
        }
    }

    // Refresh + drain when another component enqueues (screenshot
    // service, share intake) and whenever we return to the foreground.
    val queueVersion by AutoProcessQueue.version.collectAsState()
    LaunchedEffect(transport, queueVersion) {
        val current = handle
        if (current != null) {
            processor.refreshNotes()
        }
        processor.drainQueue()
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, handle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                // Foreground resume is the only moment Android
                // allows clipboard reads (ADR-0089), and the
                // observer replays ON_RESUME to late subscribers,
                // so cold starts probe too.
                processor.probeClipboard()
                scope.launch {
                    processor.refreshNotes()
                    processor.drainQueue()
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    DisposableEffect(Unit) {
        onDispose { processor.unloadEngine() }
    }
    return processor
}

/**
 * Pure drain coordinator shared between [CaptureProcessor.drainQueue] and JVM
 * unit tests: verifies readiness before atomically claiming the queue head so
 * a native abort/OOM mid-inference never leaves the capture stuck at head.
 * [findNote] only sees the in-memory list, which can lag a claim when a
 * capture is enqueued while an earlier inference is still running; [fallbackFind]
 * (an authoritative store lookup) resolves such stale misses, and only its own
 * miss means the capture is genuinely missing/deleted and is skipped.
 */
internal fun finishActiveProcessing(
    currentProcessingId: String?,
    finishedId: String,
    cancelFlag: AtomicBoolean,
): Boolean {
    if (currentProcessingId != finishedId) return false
    cancelFlag.set(false)
    return true
}

internal fun drainQueueNext(
    storage: AutoProcessQueue.QueueStorage,
    canDrain: () -> Boolean,
    findNote: (String) -> CaptureFfi?,
    fallbackFind: ((String) -> CaptureFfi?)? = null,
    startProcess: (CaptureFfi, () -> Unit) -> Unit,
) {
    while (canDrain()) {
        val nextId = AutoProcessQueue.claimNextVia(storage) ?: return
        val note = findNote(nextId) ?: fallbackFind?.invoke(nextId) ?: continue
        startProcess(note) { drainQueueNext(storage, canDrain, findNote, fallbackFind, startProcess) }
        return
    }
}

/**
 * Post-trash sequence shared between [CaptureProcessor.trashNote] and JVM
 * unit tests: a successful trash must refresh the active list AND the
 * trashed list the Library Trash pill reads (regression 2026-12-18: the
 * trashed refresh was skipped, leaving "Trash 0" / "Trash is empty" until
 * Library was re-entered). A throwing [trash] skips every refresh.
 */
internal suspend fun trashCaptureAndRefresh(
    trash: suspend () -> Unit,
    refreshNotes: suspend () -> Unit,
    refreshTrashedNotes: suspend () -> Unit,
    noteWritten: () -> Unit,
    onTrashed: () -> Unit,
) {
    trash()
    refreshNotes()
    refreshTrashedNotes()
    noteWritten()
    onTrashed()
}
