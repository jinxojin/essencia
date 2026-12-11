package dev.essencia.mobile.home

import android.Manifest
import android.net.Uri
import android.provider.OpenableColumns
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.core.content.ContextCompat
import dev.essencia.mobile.MainActivity
import dev.essencia.mobile.capture.AutoProcessQueue
import dev.essencia.mobile.capture.sharedTextBody
import dev.essencia.mobile.capture.sharedTextTitle
import dev.essencia.mobile.components.EssenciaBanner
import dev.essencia.mobile.components.EssenciaBannerTone
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaEmptyState
import dev.essencia.mobile.components.EssenciaSectionLabel
import dev.essencia.mobile.components.EssenciaStatusChip
import dev.essencia.mobile.components.EssenciaTextField
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.essencia_core.CaptureFfi
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_mobile.TransportHandle

/** Recording timer label, e.g. "1:05" (minutes not wrapped). */
private fun formatElapsed(ms: Long): String {
    val totalSeconds = ms / 1000
    return "%d:%02d".format(totalSeconds / 60, totalSeconds % 60)
}


/** Display name for a shared image URI, or a generic title. */
private fun sharedImageTitle(context: android.content.Context, uri: Uri): String {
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
private data class ProcessSelection(
    val textModelPath: String,
    val textThreads: Int,
    val speechModelPath: String,
    val visionProjectorPath: String,
    val gateBlocked: Boolean,
)



/**
 * Capture tab (M1 + ADR-0008 slices 3–5): note compose, voice
 * recorder, and the notes list with per-note Process (on-device
 * text/speech/vision) and Trash actions. Owns its transient UI
 * state; the scaffold owns workspace handle/transport/notes seed.
 */
@Composable
fun HomeScreen(
    handle: CoreHandle?,
    transport: TransportHandle?,
    sharedTextState: MutableState<String?>,
    captureModeState: MutableState<String?>,
    pendingImageUrisState: MutableState<List<Uri>>,
    initialNotes: List<CaptureFfi>,
    startupError: String?,
    onTrashDelta: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var notes by remember(initialNotes) { mutableStateOf(initialNotes) }
    // True once a listCaptures refresh has landed; drainQueue must not
    // treat queued ids as stale while the workspace is still opening
    // (that bug silently emptied the queue on cold launch, 2026-12-11).
    var notesLoaded by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    // In-flight Process run (essencia-mobile-ui §1.7): disables every
    // Process button and labels the running note until the outcome lands,
    // so a multi-second engine run is never silent or double-submittable.
    var processingNoteId by remember { mutableStateOf<String?>(null) }
    var draft by remember { mutableStateOf("") }
    // Voice recorder (M1): foreground-only while recording.
    val voiceRecorder = remember {
        dev.essencia.mobile.capture.VoiceRecorder(context.applicationContext)
    }
    var recording by remember { mutableStateOf(false) }
    var recordingFile by remember { mutableStateOf<java.io.File?>(null) }
    var recordingElapsedMs by remember { mutableStateOf(0L) }
    suspend fun resolveSelection(): ProcessSelection =
        withContext(Dispatchers.IO) {
                        val registry = dev.essencia.mobile.models
                            .ModelRegistry(context)
                        val resolvedText = registry.resolvedModelPath(
                            dev.essencia.mobile.models.ModelTask.TEXT,
                        )
                        val resolvedSpeech = registry.resolvedModelPath(
                            dev.essencia.mobile.models.ModelTask.SPEECH,
                        )
                        val resolvedVision = registry.resolvedModelPath(
                            dev.essencia.mobile.models.ModelTask.VISION,
                        )
                        val supported = dev.essencia.mobile.models
                            .NativeCpuGate.deviceSupported()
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
                        )
        }

    // Shared manual/automatic processing (ADR-0010): loads the
    // engine, runs the pipeline, unloads — one capture at a time.
    fun processNote(note: CaptureFfi, onDone: () -> Unit = {}) {
        val currentTransport = transport ?: return
        val currentHandle = handle ?: return
        processingNoteId = note.id
        scope.launch {
            try {
                val blobDir = java.io.File(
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
                val outcome = withContext(Dispatchers.IO) {
                    currentTransport.processAndApplyCapture(
                        note.id,
                        blobDir,
                        selection.textModelPath,
                        selection.textThreads.toUInt(),
                        selection.speechModelPath,
                        selection.visionProjectorPath,
                    )
                }
                notes = withContext(Dispatchers.IO) {
                    currentHandle.listCaptures(50u)
                }
                notice = "Processed (${outcome.mode}, " +
                    "${outcome.aiStatus}, " +
                    "${outcome.tasksCreated} task(s) created)." +
                    if (selection.gateBlocked) {
                        " Fallback used: this device lacks the " +
                            "ARM features the engine needs."
                    } else {
                        ""
                    }
            } catch (e: Exception) {
                error = e.message ?: "processing failed"
            } finally {
                if (processingNoteId == note.id) {
                    processingNoteId = null
                }
                AutoProcessQueue.remove(context, note.id)
                onDone()
            }
        }
    }

    /** Drain the persistent auto-process queue while foreground. */
    fun drainQueue() {
        if (processingNoteId != null) return
        if (handle == null || !notesLoaded) return
        if (!AutoProcessQueue.isEnabled(context)) return
        val nextId = AutoProcessQueue.peek(context) ?: return
        val note = notes.firstOrNull { it.id == nextId }
        if (note == null) {
            AutoProcessQueue.remove(context, nextId)
            drainQueue()
            return
        }
        processNote(note) { drainQueue() }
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
        val currentTransport = transport ?: return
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
                        selection.textThreads.toUInt(),
                        selection.speechModelPath,
                        selection.visionProjectorPath,
                    )
                }
            }
        }
    }

    fun unloadEngine() {
        val currentTransport = transport ?: return
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { currentTransport.unloadProcessingEngine() }
        }
    }

    // Resume anything queued before the app was last closed; re-keyed on
    // transport so it also fires once the async workspace open lands.
    // Warming on the same signal: the workspace opening is engagement.
    LaunchedEffect(transport) {
        warmEngine()
    }

    // Refresh + drain when another component enqueues (screenshot
    // service, share intake) and whenever we return to the foreground.
    val queueVersion by AutoProcessQueue.version.collectAsState()
    LaunchedEffect(transport, queueVersion) {
        val current = handle
        if (current != null) {
            notes = withContext(Dispatchers.IO) { current.listCaptures(50u) }
            notesLoaded = true
        }
        drainQueue()
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, handle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                scope.launch {
                    val current = handle
                    if (current != null) {
                        notes = withContext(Dispatchers.IO) {
                            current.listCaptures(50u)
                        }
                        notesLoaded = true
                    }
                    drainQueue()
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Engine idle unload (ADR-0011): 120 s without typing, processing,
    // or recording drops the resident models to free memory.
    LaunchedEffect(draft, processingNoteId, recording) {
        kotlinx.coroutines.delay(120_000)
        if (processingNoteId == null && !recording) {
            unloadEngine()
        }
    }

    DisposableEffect(Unit) {
        onDispose { unloadEngine() }
    }

    // Share-sheet capture (M1): once the workspace is open, turn any
    // pending ACTION_SEND text into a note, exactly like in-app
    // compose (capture never waits on anything else).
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
            notes = withContext(Dispatchers.IO) { current.listCaptures(50u) }
            maybeAutoProcess(saved.id)
            notice = "Shared text saved as a note."
        } catch (e: Exception) {
            sharedTextState.value = null
            error = e.message ?: "failed to save shared text"
        }
    }
    // Share-sheet images (ADR-0012): stream each URI to a temp file,
    // save through the workspace core, then auto-process like any
    // other capture. Runs once per delivered intent batch.
    LaunchedEffect(pendingImageUrisState.value, handle) {
        val uris = pendingImageUrisState.value
        if (uris.isEmpty()) return@LaunchedEffect
        pendingImageUrisState.value = emptyList()
        val current = handle ?: return@LaunchedEffect
        uris.forEach { uri ->
            try {
                val saved = withContext(Dispatchers.IO) {
                    val file = java.io.File(
                        context.cacheDir,
                        "shared-${System.currentTimeMillis()}.img",
                    )
                    val input = context.contentResolver.openInputStream(uri)
                        ?: throw IllegalStateException("could not read shared image")
                    input.use { stream ->
                        file.outputStream().use { stream.copyTo(it) }
                    }
                    current.saveImageCapture(
                        file.absolutePath,
                        sharedImageTitle(context, uri),
                        java.io.File(context.filesDir, "blobs").absolutePath,
                    )
                }
                notes = withContext(Dispatchers.IO) { current.listCaptures(50u) }
                notice = "Shared image saved."
                maybeAutoProcess(saved.id)
            } catch (e: Exception) {
                error = e.message ?: "failed to save shared image"
            }
        }
    }

    // Voice recorder (M1): explicit start/stop only, foreground file
    // output; the saved memo is a Voice capture whose Process action
    // transcribes through the speech engine (ADR-0008 slice 4).
    fun startRecording() {
        if (handle == null) return
        scope.launch {
            try {
                val dir = java.io.File(context.filesDir, "audio")
                val file = java.io.File(dir, "voice-${System.currentTimeMillis()}.wav")
                val started = withContext(Dispatchers.IO) { voiceRecorder.start(file) }
                if (!started) {
                    error = "Microphone could not start recording."
                } else {
                    recordingFile = file
                    recordingElapsedMs = 0L
                    recording = true
                }
            } catch (e: Exception) {
                error = e.message ?: "recording failed to start"
            }
        }
    }

    fun stopRecording() {
        val current = handle ?: return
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
                    )
                }
                notes = withContext(Dispatchers.IO) { current.listCaptures(50u) }
                notice = if (AutoProcessQueue.isEnabled(context)) {
                    "Voice note saved (${saved.audioDuration ?: ""}). Processing on-device…"
                } else {
                    "Voice note saved (${saved.audioDuration ?: ""}). " +
                        "Tap Process to transcribe it on-device."
                }
                maybeAutoProcess(saved.id)
            } catch (e: Exception) {
                recording = false
                error = e.message ?: "could not save voice note"
            }
        }
    }


    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            startRecording()
        } else {
            error = "Microphone permission denied — voice notes are unavailable."
        }
    }
    val hasMicPermission = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.RECORD_AUDIO,
    ) == PackageManager.PERMISSION_GRANTED

    LaunchedEffect(recording) {
        while (recording) {
            recordingElapsedMs = voiceRecorder.elapsedMs()
            kotlinx.coroutines.delay(200)
        }
    }

    // Capture-entry modes (ADR-0012): hotkey/notification/assistant
    // voice requests land here once the workspace is open.
    LaunchedEffect(captureModeState.value, handle) {
        val mode = captureModeState.value ?: return@LaunchedEffect
        captureModeState.value = null
        if (mode == MainActivity.MODE_VOICE && handle != null) {
            if (hasMicPermission) {
                startRecording()
            } else {
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }
    Column(modifier = Modifier.fillMaxSize()) {
        if (startupError != null) {
            EssenciaBanner(message = startupError, tone = EssenciaBannerTone.Error)
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
        }
        EssenciaSectionLabel("CAPTURE")
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaTextField(
            value = draft,
            onValueChange = { draft = it },
            label = "Note",
            placeholder = "Write a note…",
            modifier = Modifier
                .fillMaxWidth()
                .onFocusChanged { if (it.isFocused) warmEngine() },
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        Row {
            // The screen's single Execute (Essential Yellow) action.
            EssenciaButton(
                label = "Capture",
                variant = EssenciaButtonVariant.Execute,
                enabled = handle != null && draft.isNotBlank(),
                onClick = {
                    val current = handle ?: return@EssenciaButton
                    val text = draft
                    draft = ""
                    scope.launch {
                        try {
                            val saved = withContext(Dispatchers.IO) {
                                current.saveNote(title = text.take(60), body = text, createdAt = null)
                            }
                            notes = withContext(Dispatchers.IO) { current.listCaptures(50u) }
                            maybeAutoProcess(saved.id)
                        } catch (e: Exception) {
                            error = e.message ?: "save failed"
                        }
                    }
                },
            )
        }

        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        EssenciaSectionLabel("VOICE")
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (recording) {
                // Signal Red dot: reserved for live recording (design §0.2).
                Box(
                    modifier = Modifier
                        .padding(horizontal = EssenciaSpacing.sm)
                        .size(EssenciaSpacing.sm)
                        .clip(androidx.compose.foundation.shape.CircleShape)
                        .background(colors.error),
                )
                Text(
                    text = formatElapsed(recordingElapsedMs),
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.body,
                    fontFamily = FontFamily.Monospace,
                    style = TextStyle(fontFeatureSettings = "tnum"),
                )
                EssenciaButton(
                    label = "Stop",
                    modifier = Modifier.padding(start = EssenciaSpacing.sm),
                    variant = EssenciaButtonVariant.Primary,
                    onClick = { stopRecording() },
                )
            } else {
                EssenciaButton(
                    label = "Record voice",
                    variant = EssenciaButtonVariant.Secondary,
                    enabled = handle != null,
                    onClick = {
                        warmEngine()
                        if (hasMicPermission) {
                            startRecording()
                        } else {
                            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    },
                )
                Text(
                    "Saved on this phone; nothing uploads.",
                    color = colors.textMuted,
                    fontSize = EssenciaTypeSizes.small,
                    modifier = Modifier.padding(start = EssenciaSpacing.md),
                )
            }
        }

        if (error != null) {
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            EssenciaBanner(
                message = error ?: "",
                tone = EssenciaBannerTone.Error,
            )
        }
        notice?.let { msg ->
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            EssenciaBanner(message = msg)
        }

        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        EssenciaSectionLabel("NOTES")
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        if (notes.isEmpty()) {
            EssenciaEmptyState(
                title = "No notes yet",
                body = "Capture a note above. It is saved on this phone first.",
            )
        } else {
            // Own the remaining height so the list (not a void) fills the
            // screen and scrolls consistently as notes accumulate.
            LazyColumn(modifier = Modifier.weight(1f)) {
                items(notes) { note ->
                    NoteCard(
                        note = note,
                        processing = processingNoteId == note.id,
                        processEnabled = transport != null && processingNoteId == null,
                        trashEnabled = handle != null &&
                            processingNoteId != note.id,
                        onProcess = { processNote(note) { drainQueue() } },
                        onTrash = {
                                val current = handle ?: return@NoteCard
                                scope.launch {
                                    try {
                                        withContext(Dispatchers.IO) {
                                            current.trashCapture(note.id)
                                        }
                                        notes = withContext(Dispatchers.IO) {
                                            current.listCaptures(50u)
                                        }
                                        onTrashDelta()
                                        notice = "Moved to Trash."
                                    } catch (e: Exception) {
                                        error = e.message ?: "could not trash note"
                                    }
                                }
                        },
                    )
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                }
            }
            }
    }
}
