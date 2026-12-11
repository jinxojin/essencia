package dev.essencia.mobile.home

import android.Manifest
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.core.content.ContextCompat
import dev.essencia.mobile.capture.sharedTextBody
import dev.essencia.mobile.capture.sharedTextTitle
import dev.essencia.mobile.components.EssenciaBanner
import dev.essencia.mobile.components.EssenciaBannerTone
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaEmptyState
import dev.essencia.mobile.components.EssenciaSectionLabel
import dev.essencia.mobile.components.EssenciaStatusChip
import dev.essencia.mobile.components.EssenciaTextField
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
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
    initialNotes: List<CaptureFfi>,
    startupError: String?,
    onTrashDelta: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var notes by remember(initialNotes) { mutableStateOf(initialNotes) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var draft by remember { mutableStateOf("") }
    // Voice recorder (M1): foreground-only while recording.
    val voiceRecorder = remember {
        dev.essencia.mobile.capture.VoiceRecorder(context.applicationContext)
    }
    var recording by remember { mutableStateOf(false) }
    var recordingFile by remember { mutableStateOf<java.io.File?>(null) }
    var recordingElapsedMs by remember { mutableStateOf(0L) }
    // Share-sheet capture (M1): once the workspace is open, turn any
    // pending ACTION_SEND text into a note, exactly like in-app
    // compose (capture never waits on anything else).
    LaunchedEffect(handle, sharedTextState.value) {
        val text = sharedTextState.value ?: return@LaunchedEffect
        val current = handle ?: return@LaunchedEffect
        try {
            withContext(Dispatchers.IO) {
                current.saveNote(
                    title = sharedTextTitle(text),
                    body = sharedTextBody(text),
                    createdAt = null,
                )
            }
            sharedTextState.value = null
            notes = withContext(Dispatchers.IO) { current.listCaptures(50u) }
            notice = "Shared text saved as a note."
        } catch (e: Exception) {
            sharedTextState.value = null
            error = e.message ?: "failed to save shared text"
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
                notice = "Voice note saved (${saved.audioDuration ?: ""}). " +
                    "Tap Process to transcribe it on-device."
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
            modifier = Modifier.fillMaxWidth(),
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
                            withContext(Dispatchers.IO) {
                                current.saveNote(title = text.take(60), body = text, createdAt = null)
                            }
                            notes = withContext(Dispatchers.IO) { current.listCaptures(50u) }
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
                    variant = EssenciaButtonVariant.Primary,
                    onClick = { stopRecording() },
                )
            } else {
                EssenciaButton(
                    label = "Record voice",
                    variant = EssenciaButtonVariant.Secondary,
                    enabled = handle != null,
                    onClick = {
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
            LazyColumn {
                items(notes) { note ->
                    EssenciaCard {
                        Text(note.title, color = colors.textPrimary, fontSize = EssenciaTypeSizes.body)
                        if (note.body.isNotBlank()) {
                            Text(note.body, color = colors.textSecondary, fontSize = EssenciaTypeSizes.small)
                        }
                        if (note.summary.isNotBlank() && note.summary != note.title) {
                            Text(note.summary, color = colors.textSecondary, fontSize = EssenciaTypeSizes.small)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                note.hlc,
                                color = colors.textMuted,
                                fontSize = EssenciaTypeSizes.caption,
                                fontFamily = FontFamily.Monospace,
                                style = TextStyle(fontFeatureSettings = "tnum"),
                            )
                            if (note.kind == "voice") {
                                EssenciaStatusChip(
                                    label = "VOICE ${note.audioDuration ?: ""}".trim(),
                                    modifier = Modifier.padding(start = EssenciaSpacing.sm),
                                )
                            }
                            if (note.aiStatus != "idle") {
                                EssenciaStatusChip(
                                    label = "AI ${note.aiStatus.uppercase()}",
                                    modifier = Modifier.padding(start = EssenciaSpacing.sm),
                                )
                            }
                            Spacer(modifier = Modifier.weight(1f))
                            EssenciaButton(
                                label = "Process",
                                variant = EssenciaButtonVariant.Ghost,
                                enabled = transport != null,
                                onClick = {
                                    val currentTransport = transport ?: return@EssenciaButton
                                    val currentHandle = handle ?: return@EssenciaButton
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
                                            val selection = withContext(Dispatchers.IO) {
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
                                        }
                                    }
                                },
                            )
                            EssenciaButton(
                                label = "Trash",
                                variant = EssenciaButtonVariant.Ghost,
                                enabled = handle != null,
                                onClick = {
                                    val current = handle ?: return@EssenciaButton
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
                        }
                    }
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                }
            }
            }
    }
}
