package dev.essencia.mobile.home

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import dev.essencia.mobile.capture.AutoProcessQueue
import dev.essencia.mobile.capture.ClipboardSuggestion
import dev.essencia.mobile.capture.VoiceRecorder
import dev.essencia.mobile.capture.importAudioUriToCanonicalWav
import dev.essencia.mobile.models.CustomEndpointStore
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.essencia_core.CaptureFfi
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_mobile.EngineConfigFfi
import uniffi.essencia_mobile.ProcessCaptureRequestFfi
import uniffi.essencia_mobile.TransportHandle
import uniffi.essencia_mobile.cancelProcessingEngine
import uniffi.essencia_mobile.currentProcessingProgress
import uniffi.essencia_mobile.lastDebugRunTelemetry
import uniffi.essencia_mobile.setPrefixCacheDir
import uniffi.essencia_mobile.unloadEmbeddingEngine
import dev.essencia.mobile.capture.SherpaOnnxSpeakerDiarizer
import dev.essencia.mobile.capture.TapeSpeakerDiarizer
import java.util.concurrent.atomic.AtomicReference

/**
 * Scaffold-owned capture processing (ADR-0010/0011): manual Process,
 * the automatic foreground queue, engine warm/unload lifecycle, and
 * the shared notice/error banner state. Lives above the tabs so
 * switching destinations never cancels an in-flight process.
 * Handle/transport/notes are read through lambdas over scaffold
 * state, so one instance serves the whole workspace session.
 */
@Stable
class CaptureProcessor(
    private val scope: CoroutineScope,
    private val context: Context,
    private val getHandle: () -> CoreHandle?,
    private val getTransport: () -> TransportHandle?,
    private val getNotes: () -> List<CaptureFfi>,
    private val setNotes: (List<CaptureFfi>) -> Unit,
    private val onTrashed: () -> Unit = {},
    private val speakerDiarizer: TapeSpeakerDiarizer = SherpaOnnxSpeakerDiarizer(),
) {
    var processingNoteId by mutableStateOf<String?>(null)
    var notice by mutableStateOf<String?>(null)
    var error by mutableStateOf<String?>(null)
    var notesLoaded by mutableStateOf(false)

    // Live processing stage (ADR-0111 Phase 1): polled from the native
    // progress slot every [PROCESS_POLL_INTERVAL_MS] WHILE
    // processingNoteId != null, cleared the moment it clears. The poll
    // stops with the run — no idle polling loop (battery rule).
    private val _processingStage = MutableStateFlow<ProcessingStage?>(null)
    val processingStage: StateFlow<ProcessingStage?> = _processingStage.asStateFlow()

    private val progressPollJob = AtomicReference<Job?>(null)
    // Kotlin-owned stage override (e.g. "diarize" while sherpa-onnx runs)
    // so the 250 ms native progress poller never clears it to null.
    private val kotlinStageOverride = AtomicReference<ProcessingStage?>(null)

    private fun startProgressPolling() {
        // A re-process replaces the previous loop: its identity check on
        // exit keeps a stale loop from clearing the new run's stage.
        progressPollJob.getAndSet(null)?.cancel()
        val self = AtomicReference<Job?>()
        val job = scope.launch {
            while (processingNoteId != null) {
                val id = processingNoteId
                val override = kotlinStageOverride.get()?.takeIf { it.captureId == id }
                val progress = if (override == null) {
                    runCatching { currentProcessingProgress() }.getOrNull()
                } else {
                    null
                }
                _processingStage.value =
                    override ?: if (progress != null && progress.captureId == id) {
                        ProcessingStage(
                            captureId = progress.captureId,
                            stage = progress.stage,
                            completed = progress.completed.toLong(),
                            total = progress.total.toLong(),
                        )
                    } else {
                        null
                    }
                delay(PROCESS_POLL_INTERVAL_MS)
            }
            // Identity check: a cancelled/stale loop never clears the
            // stage a newer run owns (self is set before the body can
            // observe it — the scaffold scope is main-thread).
            if (progressPollJob.get() === self.get()) {
                _processingStage.value = null
            }
        }
        self.set(job)
        progressPollJob.set(job)
    }

    // Experimental LiteRT-LM engine (2026-12-19): the driver instance
    // lives in the process-scoped [LiteRtDriverHolder] (shared with the
    // debug harness, so the two shells never hold two engines at once);
    // the one-tap fallback notice is set when the experimental engine
    // cannot run (model missing / init failure) and cleared by the user
    // switching back to llama.cpp (Stable).
    var engineFallbackNotice by mutableStateOf<String?>(null)

    @Volatile
    private var activeEndpointDriver: CustomEndpointDriver? = null

    // Clipboard suggestion (ADR-0089): owned by
    // [ClipboardCaptureController] (Pass 3 extraction); the
    // scaffold-facing API below delegates to it unchanged.
    private val clipboardController = ClipboardCaptureController(
        scope = scope,
        context = context,
        getHandle = getHandle,
        onSaved = { savedId ->
            refreshNotes()
            noteWritten()
            maybeAutoProcess(savedId)
        },
        onFailed = { message -> error = message },
    )

    val clipboardSuggestion: ClipboardSuggestion?
        get() = clipboardController.suggestion

    fun probeClipboard() = clipboardController.probeClipboard()

    fun dismissClipboardSuggestion() = clipboardController.dismissClipboardSuggestion()

    fun clearClipboardSuggestion() = clipboardController.clearClipboardSuggestion()

    fun captureClipboardSuggestion() = clipboardController.captureClipboardSuggestion()

    /** A local user write landed: debounce a silent LAN auto-sync. */
    private fun noteWritten() {
        AutoSync.schedule(context)
    }

    // Library paging (ADR-0076): the scaffold list grows page by
    // page; `hasMoreNotes` starts optimistic and only an empty/short
    // page clears it. Kind totals always describe the whole
    // workspace (store counts), never the loaded pages.
    var hasMoreNotes by mutableStateOf(true)
    var loadingMoreNotes by mutableStateOf(false)
    var captureKindCounts by mutableStateOf<Map<String, Int>>(emptyMap())
    // Workspace-wide count of captures carrying the invariant tape tag
    // (ADR-0111 §3, Tape Mode slice 3: canonical `tape` + legacy
    // `meeting`): the Library Tape pill badge and the tape filter's
    // pagination stop — a store count that never depends on loaded
    // pages. Null until the first count load lands, so the check never
    // settles on the first page alone.
    var meetingNoteCount by mutableStateOf<Int?>(null)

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
        val (list, counts, meetings) = withContext(Dispatchers.IO) {
            Triple(
                current.listCaptures(wanted.toUInt()),
                current.captureKindCounts(),
                current.meetingCaptureCount(),
            )
        }
        setNotes(list)
        captureKindCounts = counts.associate { it.kind to it.count.toInt() }
        meetingNoteCount = meetings.toInt()
        hasMoreNotes = list.size >= wanted
        notesLoaded = true
    }

    /**
     * Imports an external audio [uri] as a tape capture: normalizes it to a
     * canonical 16 kHz mono PCM16 WAV under `filesDir/recordings`, saves it
     * via `saveMeetingNote`, refreshes the Library, schedules sync, and
     * queues auto-processing. Deletes the copied WAV if the DB save fails.
     */
    fun importAudioUri(uri: Uri) {
        scope.launch {
            importAudioUriInternal(uri)
        }
    }

    suspend fun importAudioUriInternal(uri: Uri) {
        val current = getHandle() ?: run {
            error = "Workspace is not ready. Wait, then try again."
            return
        }
        val recordingsDir = File(context.filesDir, "recordings")
        val blobsDir = File(context.filesDir, "blobs")
        var copiedFile: File? = null
        try {
            val imported = withContext(Dispatchers.IO) {
                importAudioUriToCanonicalWav(context, uri, recordingsDir)
            }
            copiedFile = imported.file
            val saved = withContext(Dispatchers.IO) {
                current.saveMeetingNote(
                    title = imported.title,
                    body = "",
                    audioPath = imported.file.absolutePath,
                    durationMs = imported.durationMs.toULong(),
                    blobDir = blobsDir.absolutePath,
                )
            }
            copiedFile = null // DB now owns the recording path.
            refreshNotes()
            AutoSync.schedule(context)
            maybeAutoProcess(saved.id)
            notice = "Audio imported as a tape."
        } catch (e: CancellationException) {
            copiedFile?.let { runCatching { it.delete() } }
            throw e
        } catch (e: Exception) {
            copiedFile?.let { runCatching { it.delete() } }
            error = e.message ?: "Could not read this audio file."
        }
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

    /** Replace a capture's collection memberships (ADR-0079).
     *  [onDone] runs after the write lands — collection row counts
     *  derive from membership, so callers refresh them here (same
     *  callback pattern as the session task mutations). */
    fun setCaptureCollections(
        note: CaptureFfi,
        collectionIds: List<String>,
        onDone: (suspend () -> Unit)? = null,
    ) {
        val current = getHandle() ?: return
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    current.setCaptureCollections(note.id, collectionIds)
                }
                refreshNotes()
                onDone?.invoke()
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

    // -- Per-capture Stop (2026-12-27) ----------------------------------
    // One entry per running capture job: the coroutine plus its OWN cancel
    // flag, so cancelling capture A can never touch a later run of the same
    // capture. [processingIds]/[queuedIds] are the observable Stop targets
    // (main-thread writes only — every mutation happens in a scaffold-scope
    // or UI callback).
    private val jobRegistry = CaptureJobRegistry()
    private val activeIdsState = MutableStateFlow<Set<String>>(emptySet())
    private val queuedIdsState = MutableStateFlow<Set<String>>(emptySet())

    /** Ids with a running processing job (Stop targets). */
    val processingIds: StateFlow<Set<String>> = activeIdsState.asStateFlow()

    /** Ids waiting in the auto-process queue (Stop targets before any
      *  engine run starts). */
    val queuedIds: StateFlow<Set<String>> = queuedIdsState.asStateFlow()

    /** Republishes the persistent queue membership on [queuedIds] from the
      *  authoritative store (blocking read hops to IO). Enqueues that
      *  bypass the processor (composer save, Essential Key service) bump
      *  [AutoProcessQueue.version], and the scaffold's queue effect calls
      *  this so those captures are Stop targets too. A capture whose run
      *  started is already dequeued, so it never reappears here. */
    fun refreshQueuedIds() {
        scope.launch {
            val pending = withContext(Dispatchers.IO) {
                runCatching { AutoProcessQueue.pendingVia(AutoProcessQueue.storageFor(context)) }
                    .getOrDefault(emptyList())
            }
            queuedIdsState.update { pending.toSet() }
        }
    }

    /** Requests cancellation of the currently running capture (kept for
      *  callers without an id); a no-op while nothing is processing. */
    fun cancelProcessing() {
        processingNoteId?.let(::cancelProcessing)
    }

    /** Stops processing for ONE capture (Capture Inspector Stop): dequeues
      *  it, flips its per-capture cancel flag, cancels its job, asks both
      *  engines to stop cooperatively, and clears the active UI state
      *  immediately — the sheet flips to Process/Share/Edit/Trash without
      *  waiting for native teardown. A queued capture never runs; an
      *  in-flight one has its late output discarded (the Rust write guard
      *  skips the commit). */
    fun cancelProcessing(captureId: String) {
        cancelCaptureProcessing(
            captureId = captureId,
            registry = jobRegistry,
            dequeue = { AutoProcessQueue.remove(context, captureId) },
            requestEngineCancel = {
                // llama.cpp decode loop halts at its next step and the
                // transport write guard skips the commit (both engines);
                // the experimental driver checks its own shell-side flag.
                LiteRtDriverHolder.requestCaptureCancel()
                activeEndpointDriver?.requestCaptureCancel()
                runCatching { cancelProcessingEngine() }
            },
            clearActiveState = {
                if (processingNoteId == captureId) processingNoteId = null
                activeIdsState.update { it - captureId }
                queuedIdsState.update { it - captureId }
            },
        )
    }

    /** Probes local/configured processing engines off the main thread for
     *  the inspector's one-time engine override sheet. */
    suspend fun probeEngineAvailability(): ProcessEngineAvailability =
        withContext(Dispatchers.IO) {
            val registry = ModelRegistry(context)
            val engineConfig = EngineConfigStore.load(context)
            val supported = NativeCpuGate.deviceSupported()
            val resolvedText = registry.resolvedModelPath(ModelTask.TEXT)
            val llamaReady = supported && resolvedText != null
            val llamaSummary = when {
                !supported -> "CPU unsupported"
                resolvedText == null -> "Not installed"
                else -> "Ready"
            }
            val liteRtFile = LiteRtImport.activeModelFile(
                File(context.filesDir, "models"),
                engineConfig.activeLiteRtPresetId,
            )
            val liteRtReady = liteRtFile != null
            val liteRtSummary = if (liteRtReady) "Ready" else "Not installed"
            val endpointConfig = CustomEndpointStore.load(context)
            val customEndpointReady = endpointConfig.isConfigured
            val customEndpointSummary = if (customEndpointReady) "Ready" else "Not configured"
            ProcessEngineAvailability(
                activeEngine = engineConfig.engine,
                llamaReady = llamaReady,
                llamaSummary = llamaSummary,
                liteRtReady = liteRtReady,
                liteRtSummary = liteRtSummary,
                customEndpointReady = customEndpointReady,
                customEndpointSummary = customEndpointSummary,
                defaultTapeKind = engineConfig.tapeKindDefault,
            )
        }

    // Shared manual/automatic processing (ADR-0010): loads the
    // engine, runs the pipeline, unloads — one capture at a time.
    // Optional [override] applies to this run only and is never persisted.
    fun processNote(
        note: CaptureFfi,
        override: ProcessOverride? = null,
        onDone: () -> Unit = {},
    ) {
        val currentTransport = getTransport() ?: return
        val currentHandle = getHandle() ?: return
        processingNoteId = note.id
        startProgressPolling()
        queuedIdsState.update { it - note.id }
        // Dequeue before entering native inference so a native abort/OOM
        // never leaves the offending capture stuck at the queue head.
        AutoProcessQueue.remove(context, note.id)
        // Register BEFORE launching: the entry (and its fresh cancel flag)
        // is what the job's `finally` and any Stop resolve against.
        val entry = jobRegistry.register(note.id)
        activeIdsState.update { it + note.id }
        entry.job = scope.launch {
            var liteRtAttempted = false
            var endpointAttempted = false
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
                val effectiveEngine = resolveEffectiveEngine(selection.engineConfig.engine, override)
                val effectiveTapeKind = resolveEffectiveTapeKind(selection.engineConfig.tapeKindDefault, override)
                val retranscribeAudio = override?.retranscribeAudio == true
                val effectiveReasoning =
                    selection.engineConfig.enableReasoning && selection.reasoningAllowed
                // Experimental engine routing (2026-12-19): the
                // effective InferenceEngine (saved default or one-time
                // inspector override) decides between the linked
                // llama.cpp backend (default, untouched) and the
                // LiteRT-LM driver bridge. The ACTIVE bundle is the
                // selected imported .litertlm when present, else the
                // built-in Gemma 4 E2B (custom import, 2026-12-20). A
                // missing bundle is a user-fixable state, not a
                // processing failure: offer the one-tap fallback
                // instead of an error.
                val useLiteRt =
                    effectiveEngine == InferenceEngine.LITERT_EXPERIMENTAL
                val useCustomEndpoint =
                    effectiveEngine == InferenceEngine.CUSTOM_ENDPOINT
                val endpointConfig = if (useCustomEndpoint) {
                    CustomEndpointStore.load(context)
                } else {
                    null
                }
                if (useCustomEndpoint && endpointConfig?.isConfigured != true) {
                    engineFallbackNotice =
                        "Custom endpoint is not configured. Configure it in " +
                            "Settings > Local Models, or switch back to llama.cpp (Stable)."
                    return@launch
                }
                val endpointApiKey = if (useCustomEndpoint) {
                    CustomEndpointStore.loadApiKey(context)
                } else {
                    ""
                }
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
                    if (entry.cancelled.get()) {
                        throw CancellationException("capture processing cancelled")
                    }
                    // Invisible disk tier for the SYSTEM_PROMPT prefix
                    // cache: app-owned cache dir handed to the native
                    // engine once per run; save/restore happen under the
                    // hood (fail-open, no UI, no capture-logic change).
                    setPrefixCacheDir(File(context.cacheDir, "prefix_cache").apply { mkdirs() }.absolutePath)
                    // RAM honesty (ADR-0011/0109 §4): the embedder and the
                    // text/vision engine must never hold model RAM at once —
                    // drop the resident embedding engine before native
                    // inference loads its model (no-op in pure builds).
                    unloadEmbeddingEngine()
                    // Optional Tape speaker diarization (ADR-0112 Slice 2):
                    // fail-open to standard timestamped Whisper whenever
                    // models are absent, toggle is off, or sherpa-onnx returns
                    // an error / 0 turns.
                    val tapePrep = prepareTapeTranscript(
                        context = context,
                        note = note,
                        blobDir = blobDir,
                        selection = selection,
                        retranscribeAudio = retranscribeAudio,
                        currentTransport = currentTransport,
                        getHandle = getHandle,
                        speakerDiarizer = speakerDiarizer,
                        cancelled = entry.cancelled,
                        unloadEngineBlocking = ::unloadEngineBlocking,
                        setDiarizeStage = { stage ->
                            kotlinStageOverride.set(stage)
                            if (stage != null) _processingStage.value = stage
                        },
                    )
                    val isTape = tapePrep.isTape
                    val precomputedTranscript = tapePrep.precomputedTranscript
                    val priorTapeSegments = tapePrep.priorTapeSegments
                    val tapeSegmentsModified = tapePrep.tapeSegmentsModified
                    val nonSpeechDetected = tapePrep.nonSpeechDetected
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
                                tapeKindDefault =
                                    effectiveTapeKind.storageKey,
                            ),
                        precomputedTranscript = precomputedTranscript,
                        ignoreExistingTranscript = retranscribeAudio,
                    )
                    if (entry.cancelled.get()) {
                        if (tapeSegmentsModified) {
                            restoreTapeSegmentsIfModified(getHandle(), note.id, priorTapeSegments)
                        }
                        throw CancellationException("capture processing cancelled")
                    }
                    val processOutcome = try {
                        if (useLiteRt) {
                            liteRtAttempted = true
                            // RAM honesty: drop the resident llama.cpp
                            // engines before LiteRT-LM loads its bundle.
                            runCatching { currentTransport.unloadProcessingEngine() }
                            val driver = liteRtDriverOrCreate(
                                liteRtActiveFile,
                                preferGpu = selection.engineConfig.liteRtCaptureUseGpu,
                            )
                                ?: throw IllegalStateException(
                                    "selected LiteRT-LM model is not available",
                                )
                            // A Stop aimed at an earlier run must never abort
                            // this one: the flag is per capture run.
                            driver.clearCaptureCancel()
                            currentTransport.processAndApplyCaptureWithDriver(request, driver)
                        } else if (useCustomEndpoint && endpointConfig != null) {
                            endpointAttempted = true
                            runCatching { currentTransport.unloadProcessingEngine() }
                            closeLiteRtDriver()
                            val driver = CustomEndpointDriver(endpointConfig, endpointApiKey)
                            activeEndpointDriver = driver
                            try {
                                currentTransport.processAndApplyCaptureWithDriver(request, driver)
                            } finally {
                                if (activeEndpointDriver === driver) {
                                    activeEndpointDriver = null
                                }
                            }
                        } else {
                            // Stable path unchanged — but free the
                            // experimental engine's memory first if it was
                            // previously active.
                            closeLiteRtDriver()
                            currentTransport.processAndApplyCapture(request)
                        }
                    } catch (t: Throwable) {
                        if (tapeSegmentsModified) {
                            restoreTapeSegmentsIfModified(getHandle(), note.id, priorTapeSegments)
                        }
                        throw t
                    }
                    if (entry.cancelled.get() && tapeSegmentsModified && priorTapeSegments != null) {
                        val storedCapture = runCatching { getHandle()?.getCapture(note.id) }.getOrNull()
                        if (storedCapture != null && storedCapture.transcript != precomputedTranscript) {
                            restoreTapeSegmentsIfModified(getHandle(), note.id, priorTapeSegments)
                        }
                    }
                    if (shouldClearStaleTapeSegments(
                            cancelledLate = entry.cancelled.get(),
                            isTape = isTape,
                            retranscribeAudio = retranscribeAudio,
                            tapeSegmentsModified = tapeSegmentsModified,
                            aiStatus = processOutcome.aiStatus,
                            nonSpeechDetected = nonSpeechDetected,
                        )
                    ) {
                        runCatching {
                            (getHandle() ?: currentHandle).replaceTapeSegments(note.id, emptyList())
                        }
                    }
                    processOutcome
                }
                // Late-output guard (inspector Stop): a cancel that landed
                // while the blocking native call was in flight discards
                // everything this run produced — the Rust write guard has
                // already skipped the commit, so nothing may be applied
                // here either (no discard bookkeeping, no notice).
                val cancelledLate = entry.cancelled.get()
                // Non-destructive auto-discard (2026-12-18): remember
                // the preserved blob hash while the image is hidden;
                // a run that hides nothing forgets any stale entry.
                if (!cancelledLate) {
                    val discardedHash = outcome.discardedImageHash
                    if (discardedHash != null) {
                        DiscardedImageStore.save(context, note.id, discardedHash)
                    } else {
                        DiscardedImageStore.clear(context, note.id)
                    }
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
                // would otherwise never be told about. A cancelled run
                // speaks for nothing (Stop is the user's own choice).
                //
                // Experimental engine honesty (2026-12-19): a driver
                // error never throws into Kotlin — Rust maps it to
                // aiStatus "fallback" — so a silent clear would hide
                // liteRtDriver.lastError completely. Surface it with
                // the one-tap fallback instead; only a genuinely clean
                // run retires the notice.
                //
                // The whole degraded-run notice decision lives in the
                // pure [resolveFallbackNotices] (2027-01-01 honesty
                // fix): a silent recording or a missing Whisper model
                // is never blamed on the text engine.
                val liteRtError = if (useLiteRt) LiteRtDriverHolder.lastError() else null
                if (!cancelledLate) {
                    // Transcription-failure metadata read once per
                    // degraded run: fixed class labels only (never file
                    // paths, raw transcripts, or user content).
                    val telemetry =
                        if (outcome.aiStatus == "fallback" || liteRtError != null) {
                            runCatching { lastDebugRunTelemetry() }.getOrNull()
                        } else {
                            null
                        }
                    val resolved = resolveFallbackNotices(
                        gateBlocked = selection.gateBlocked,
                        useLiteRt = useLiteRt,
                        useCustomEndpoint = useCustomEndpoint,
                        textModelPath = selection.textModelPath,
                        aiStatus = outcome.aiStatus,
                        transcribeError = telemetry?.transcribeError,
                        liteRtError = liteRtError,
                        reduceError = telemetry?.reduceError,
                        tapeKind = telemetry?.tapeKind,
                        stage2Attempts = telemetry?.stage2Attempts?.toInt(),
                    )
                    resolved.notice?.let { notice = it }
                    engineFallbackNotice = resolved.engineFallbackNotice
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A cooperative Stop surfaces here as the engine's abort
                // ("capture processing cancelled"): the sheet already
                // flipped, so never turn the user's own Stop into an
                // error or a fallback notice.
                if (entry.cancelled.get()) return@launch
                if (liteRtAttempted) {
                    // Experimental engine failure (init/JNI/generation):
                    // clear user-facing notice + one-tap fallback back
                    // to llama.cpp (Stable) instead of a bare error.
                    engineFallbackNotice =
                        "LiteRT-LM engine failed: " +
                            (e.message ?: "unknown error") +
                            ". Switch back to llama.cpp (Stable), or " +
                            "re-download the experimental model."
                } else if (endpointAttempted) {
                    engineFallbackNotice =
                        "Custom endpoint failed: " +
                            (e.message ?: "unknown error") +
                            ". Check Settings > Local Models, or switch back to " +
                            "llama.cpp (Stable)."
                } else {
                    error = e.message ?: "processing failed"
                }
            } finally {
                // Identity-checked clear: a Stop followed by an immediate
                // re-process installs a NEW job for the same capture, and
                // this late `finally` must not wipe its processing state.
                val ownsProcessingState = jobRegistry.entry(note.id) === entry
                val cleared = finishActiveProcessing(
                    currentProcessingId = if (ownsProcessingState) processingNoteId else null,
                    finishedId = note.id,
                    cancelFlag = entry.cancelled,
                )
                if (cleared) {
                    processingNoteId = null
                    activeIdsState.update { it - note.id }
                }
                jobRegistry.remove(note.id, entry)
                onDone()
            }
        }
    }

    /** Non-overlapping guard for queue drains (2026-12-21): a drain
      *  request that arrives while an iteration is running is skipped —
      *  the running iteration's processNote completion re-drains, so no
      *  queued capture is stranded and two claim loops never overlap. */
    private val drainGuard = AtomicBoolean(false)

    /** Drain the persistent auto-process queue while foreground.
      *  Runs on the scaffold (main) scope: the readiness gate, the
      *  in-memory note lookup, and [processNote] all touch Compose state
      *  that must only be read/mutated on the main thread. The blocking
      *  store reads (queue claim + stale-snapshot fallback lookup) hop to
      *  [Dispatchers.IO] inside the iteration. */
    fun drainQueue() {
        scope.launch {
            runExclusive(drainGuard) { drainQueueIterationOnMain() }
            // Republish the observable queue membership after the claim
            // pass: an id the drain skipped (genuinely missing capture)
            // must not stay a Stop target forever.
            refreshQueuedIds()
        }
    }

    private suspend fun drainQueueIterationOnMain() {
        drainQueueNextAsync(
            storage = AutoProcessQueue.storageFor(context),
            canDrain = {
                processingNoteId == null &&
                    // A generating Ask turn holds the engine
                    // (ADR-0109 §4): the queue waits and re-drains
                    // when the turn ends ([endAskTurn]).
                    !askActive &&
                    getHandle() != null &&
                    getTransport() != null &&
                    notesLoaded &&
                    AutoProcessQueue.isEnabled(context)
            },
            findNote = { id -> getNotes().firstOrNull { it.id == id } },
            // Stale-snapshot fallback (back-to-back capture race): a capture
            // claimed while an earlier inference was mid-flight can be absent
            // from the in-memory list until the next refreshNotes() lands.
            // One authoritative by-id fetch (IO hop) decides missing-vs-stale
            // before the capture is dropped from the queue; errors degrade to
            // a skip exactly like a genuine miss.
            fallbackFind = { id ->
                val current = getHandle()
                if (current == null) {
                    null
                } else {
                    withContext(Dispatchers.IO) { runCatching { current.getCapture(id) }.getOrNull() }
                }
            },
            // Chain the next iteration through the scaffold scope: this
            // callback fires from processNote's completion on main, and
            // drainQueue re-acquires the guard there.
            startProcess = { note, _ -> processNote(note) { drainQueue() } },
        )
    }

    fun maybeAutoProcess(captureId: String) {
        if (!AutoProcessQueue.isEnabled(context)) return
        AutoProcessQueue.enqueue(context, captureId)
        // Observable queue membership (Stop target before any run starts);
        // the drain removes it again when the capture is claimed.
        queuedIdsState.update { it + captureId }
        drainQueue()
    }

    private var warmJob: Job? = null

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
        warmJob?.cancel()
        warmJob = scope.launch {
            val selection = resolveSelection()
            if (selection.textModelPath.isEmpty() &&
                selection.speechModelPath.isEmpty()
            ) {
                return@launch
            }
            if (!isActive) return@launch
            val job = coroutineContext[Job]
            withContext(Dispatchers.IO) {
                val future = unloadExecutor.submit {
                    if (job?.isActive != false) {
                        runCatching {
                            currentTransport.warmProcessingEngine(
                                selection.textModelPath,
                                selection.speechModelPath,
                            )
                        }
                    }
                }
                try {
                    future.get()
                } catch (_: CancellationException) {
                    future.cancel(false)
                    throw CancellationException()
                } catch (_: Exception) {
                }
            }
        }
    }

    fun unloadEngine() {
        // Idle/dispose teardown also releases the experimental engine
        // (same RAM rule as the whisper hand-off); it re-inits lazily
        // on the next experimental capture.
        warmJob?.cancel()
        warmJob = null
        closeLiteRtDriver()
        val currentTransport = getTransport() ?: return
        unloadExecutor.execute {
            runCatching { currentTransport.unloadProcessingEngine() }
        }
    }

    /** Blocking RAM handoff for off-main callers (e.g. embedding backfill on
      *  Dispatchers.IO): cancels any pending cold-start warm, enqueues
      *  LiteRT-LM release and llama.cpp unload on the single-threaded FIFO
      *  [unloadExecutor], and waits until both finish so the competing engine
      *  is actually freed before the embedder loads. */
    fun unloadEngineBlocking() {
        warmJob?.cancel()
        warmJob = null
        closeLiteRtDriver()
        val currentTransport = getTransport()
        val barrier = unloadExecutor.submit {
            if (currentTransport != null) {
                runCatching { currentTransport.unloadProcessingEngine() }
            }
        }
        runCatching { barrier.get() }
    }

    // -- Ask Vault turn gate (ADR-0109 §4, review bug 4) ------------------

    /** A generating Ask turn holds the generation engine: the auto-process
      *  queue waits behind it ([drainQueue] gate) and the 120 s idle
      *  unload never drops a streaming engine. Plain volatile (NOT Compose
      *  state): the Ask backend sets it from its IO worker while the drain
      *  gate and the idle effect read it on main. */
    @Volatile
    var askActive: Boolean = false
        private set

    /** Bumped by [scheduleIdleUnload] to restart the 120 s idle timer;
      *  read as the idle effect's key. Compose state — mutated on the
      *  scaffold (main) scope only. */
    var idleRearmEpoch by mutableStateOf(0)
        private set

    /** A grounded Ask turn is about to load the generation engine
      *  (ADR-0109 §4): gate the queue and the idle unload behind it. */
    internal fun beginAskTurn() {
        askActive = true
    }

    /** The Ask turn ended: release the gate, re-arm the 120 s idle unload
      *  from now, and hand the auto-process queue its drain back
      *  (captures enqueued behind a generating turn process now). */
    internal fun endAskTurn() {
        askActive = false
        scheduleIdleUnload()
        drainQueue()
    }

    /** Restart the 120 s idle unload from now (ADR-0011): the bump is
      *  Compose state read by the idle effect, so it is marshalled to the
      *  scaffold (main) scope even when called from a worker. */
    fun scheduleIdleUnload() {
        scope.launch { idleRearmEpoch += 1 }
    }

    // -- Experimental LiteRT-LM driver lifecycle ------------------------

    /** Lazy driver for [activeFile] via the process-scoped
      *  [LiteRtDriverHolder]: reused across runs while the active bundle
      *  path is unchanged; a switched bundle closes the old engine first.
      *  Null input (nothing installed) returns null — an honest
      *  missing-model state. */
    private fun liteRtDriverOrCreate(
        activeFile: File?,
        preferGpu: Boolean = true,
    ): LiteRtEngineDriver? {
        val file = activeFile ?: return null
        return LiteRtDriverHolder.acquire(context, file, preferGpu = preferGpu)
    }

    /** Terminal release of the experimental engine (engine switch,
      *  idle unload): the holder detaches it and the native close runs
      *  on the unload worker — never on the caller's (main) thread. */
    private fun closeLiteRtDriver() {
        LiteRtDriverHolder.release(unloadExecutor)
    }

    /** RAM handoff hook for the Ask Vault backend (ADR-0011/0109 §4):
      *  release the experimental engine before a competing llama.cpp
      *  load. Idempotent; same unload-worker path as [closeLiteRtDriver]
      *  (never the caller's thread). */
    internal fun releaseLiteRtDriver() {
        closeLiteRtDriver()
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
                    unloadEmbeddingEngine()
                    liteRtDriverOrCreate(activeFile, preferGpu = true)?.probe()
                        ?: LiteRtProbeResult.Failure("probe failed")
                }.getOrElse {
                    LiteRtProbeResult.Failure(it.message ?: "probe failed")
                }
            }
            onResult(result)
        }
    }

    /** Ask Vault grounded streaming turn (ADR-0109 §4/§5): self-contained
      *  RAM handoff — drops the resident embedder and the llama.cpp
      *  engines (idempotent, same ordering as [probeLiteRtEngine]), then
      *  acquires the process-scoped [LiteRtDriverHolder] driver (reused
      *  while the active bundle is unchanged, never double-loaded) and
      *  streams one turn on the driver's executor. Call off the main
      *  thread (the native stream blocks the calling worker). A missing
      *  bundle throws an honest [IllegalStateException] — no answer is
      *  fabricated. */
    fun streamAskTurn(
        systemPrompt: String,
        userText: String,
        maxTokens: Int,
        temperature: Float,
        topK: Int,
        cancelFlag: () -> Boolean,
        onToken: (String) -> Boolean,
    ): String {
        val config = EngineConfigStore.load(context)
        val activeFile = LiteRtImport.activeModelFile(
            File(context.filesDir, "models"),
            config.activeLiteRtPresetId,
        ) ?: throw IllegalStateException("The selected LiteRT-LM model is missing.")
        // RAM honesty (ADR-0011/0109 §4), same ordering as
        // [probeLiteRtEngine]: drop the resident embedder, then the
        // llama.cpp engines, before LiteRT-LM holds model memory (the
        // unloads are idempotent no-ops when nothing is resident).
        unloadEmbeddingEngine()
        getTransport()?.let { runCatching { it.unloadProcessingEngine() } }
        val driver = LiteRtDriverHolder.acquire(context, activeFile, preferGpu = true)
        return driver.generateStream(
            systemPrompt = systemPrompt,
            userText = userText,
            maxTokens = maxTokens,
            temperature = temperature,
            topK = topK,
            cancelFlag = cancelFlag,
            onToken = onToken,
        )
    }

    /** Scaffold-owned "Run check" probe for the custom OpenAI-compatible endpoint. */
    fun probeCustomEndpoint(onResult: (LiteRtProbeResult) -> Unit) {
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                val config = CustomEndpointStore.load(context)
                val apiKey = CustomEndpointStore.loadApiKey(context)
                CustomEndpointDriver(config, apiKey).probe()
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

