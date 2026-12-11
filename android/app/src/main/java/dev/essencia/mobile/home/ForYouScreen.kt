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
import androidx.compose.foundation.layout.PaddingValues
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
import dev.essencia.mobile.library.DesktopCaptureCard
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
/**
 * For You tab (desktop IA): quick capture (note + voice) and recent
 * captures. Processing machinery lives in the scaffold-owned
 * [CaptureProcessor]; this screen owns draft/recorder/share state.
 */
@Composable
fun ForYouScreen(
    handle: CoreHandle?,
    sharedTextState: MutableState<String?>,
    captureModeState: MutableState<String?>,
    pendingImageUrisState: MutableState<List<Uri>>,
    notes: List<CaptureFfi>,
    processor: CaptureProcessor,
    onOpenNote: (CaptureFfi) -> Unit,
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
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
            val saved = withContext(Dispatchers.IO) {
                current.saveNote(
                    title = sharedTextTitle(text),
                    body = sharedTextBody(text),
                    createdAt = null,
                )
            }
            sharedTextState.value = null
            processor.refreshNotes()
            processor.maybeAutoProcess(saved.id)
            processor.notice = "Shared text saved as a note."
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
                processor.refreshNotes()
                processor.notice = "Shared image saved."
                processor.maybeAutoProcess(saved.id)
            } catch (e: Exception) {
                processor.error = e.message ?: "failed to save shared image"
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
                    processor.error = "Microphone could not start recording."
                } else {
                    recordingFile = file
                    recordingElapsedMs = 0L
                    recording = true
                }
            } catch (e: Exception) {
                processor.error = e.message ?: "recording failed to start"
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
                processor.refreshNotes()
                processor.notice = if (AutoProcessQueue.isEnabled(context)) {
                    "Voice note saved (${saved.audioDuration ?: ""}). Processing on-device…"
                } else {
                    "Voice note saved (${saved.audioDuration ?: ""}). " +
                        "Tap Process to transcribe it on-device."
                }
                processor.maybeAutoProcess(saved.id)
            } catch (e: Exception) {
                recording = false
                processor.error = e.message ?: "could not save voice note"
            }
        }
    }


    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            startRecording()
        } else {
            processor.error = "Microphone permission denied — voice notes are unavailable."
        }
    }
    val hasMicPermission = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.RECORD_AUDIO,
    ) == PackageManager.PERMISSION_GRANTED

    // Engine idle unload (ADR-0011): 120 s without typing,
    // processing, or recording drops the resident models.
    LaunchedEffect(draft, processor.processingNoteId, recording) {
        kotlinx.coroutines.delay(120_000)
        if (processor.processingNoteId == null && !recording) {
            processor.unloadEngine()
        }
    }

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
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        // Bottom clearance for the floating dock overlay (ADR-0015):
        // last items scroll clear above it instead of hiding behind it.
        contentPadding = PaddingValues(
            bottom = EssenciaSpacing.xxxl + EssenciaSpacing.xl,
        ),
    ) {
        item {
        Column {
        EssenciaSectionLabel("CAPTURE")
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaTextField(
            value = draft,
            onValueChange = { draft = it },
            label = "Note",
            placeholder = "Write a note…",
            modifier = Modifier
                .fillMaxWidth()
                .onFocusChanged { if (it.isFocused) processor.warmEngine() },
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
                            processor.refreshNotes()
                            processor.maybeAutoProcess(saved.id)
                        } catch (e: Exception) {
                            processor.error = e.message ?: "save failed"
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
                        processor.warmEngine()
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

        }
        }
        item {
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        EssenciaSectionLabel("RECENT CAPTURES")
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        }
        if (notes.isEmpty()) {
            item {
                EssenciaEmptyState(
                    title = "No captures yet",
                    body = "Capture a note above. It is saved on this phone first.",
                )
            }
        } else {
            items(notes.take(5), key = { it.id }) { note ->
                DesktopCaptureCard(
                    note = note,
                    processing = processor.processingNoteId == note.id,
                    imageFile = note.imageAsset?.let {
                        java.io.File(context.filesDir, "blobs/$it")
                    },
                    onClick = { onOpenNote(note) },
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            }
        }
    }
}
