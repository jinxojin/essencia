package dev.essencia.mobile.home

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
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
import dev.essencia.mobile.EssenciaActivity
import dev.essencia.mobile.capture.AutoProcessQueue
import dev.essencia.mobile.capture.ClipboardSuggestion
import dev.essencia.mobile.capture.EngineAlwaysOn
import dev.essencia.mobile.capture.VoiceRecorder
import dev.essencia.mobile.capture.saveSharedTextCapture
import dev.essencia.mobile.models.CustomEndpointStore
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
import java.util.concurrent.ConcurrentHashMap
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
import uniffi.essencia_core.TapeSegmentFfi
import uniffi.essencia_mobile.EngineConfigFfi
import uniffi.essencia_mobile.ProcessCaptureRequestFfi
import uniffi.essencia_mobile.TransportHandle
import uniffi.essencia_mobile.cancelProcessingEngine
import uniffi.essencia_mobile.currentProcessingProgress
import uniffi.essencia_mobile.formatPlainTimedTranscriptWithMarkers
import uniffi.essencia_mobile.lastDebugRunTelemetry
import uniffi.essencia_mobile.setPrefixCacheDir
import uniffi.essencia_mobile.unloadEmbeddingEngine
import dev.essencia.mobile.capture.SherpaOnnxSpeakerDiarizer
import dev.essencia.mobile.capture.TapeSpeakerDiarizer
import java.util.concurrent.atomic.AtomicReference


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
    // Meeting recording entry (ADR-0111 Phase 1 Slice B): the
    // notification/hotkey "meeting" mode opens the scaffold's
    // TapeRecorderSheet; latest carried the same way.
    onMeetingRequest: () -> Unit = {},
    // Local API settings deep-link (2026-12-28 handout): the
    // "local_api" mode opens Settings > Local API; latest carried
    // the same way.
    onLocalApiRequest: () -> Unit = {},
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
    val currentOnMeetingRequest by rememberUpdatedState(onMeetingRequest)
    val currentOnLocalApiRequest by rememberUpdatedState(onLocalApiRequest)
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
            processor.error = "Microphone permission denied. Voice notes are unavailable."
        }
    }
    SideEffect {
        processor.micPermissionRequest = {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    // Share-sheet capture (M1): once the workspace is open, turn any
    // pending ACTION_SEND text into a capture — a standalone http(s)
    // URL saves as kind='web' with links[], other text saves as a
    // note (capture never waits).
    LaunchedEffect(handle, sharedTextState.value) {
        val current = handle ?: return@LaunchedEffect
        dispatchPendingSharedText(scope, sharedTextState) { text ->
            try {
                val saved = withContext(Dispatchers.IO) {
                    saveSharedTextCapture(current, text)
                }
                processor.refreshNotes()
                AutoSync.schedule(context)
                processor.maybeAutoProcess(saved.id)
                processor.notice = if (saved.kind == "web") {
                    "Shared link saved."
                } else {
                    "Shared text saved as a note."
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                processor.error = e.message ?: "failed to save shared text"
            }
        }
    }

    // Share-sheet images (ADR-0012): stream each URI to a temp file,
    // save through the workspace core, then auto-process like any
    // other capture. Runs once per delivered intent batch.
    LaunchedEffect(pendingImageUrisState.value, handle) {
        val current = handle ?: return@LaunchedEffect
        dispatchPendingSharedBatch(scope, pendingImageUrisState) { uris ->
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
        if (mode == EssenciaActivity.MODE_VOICE) {
            processor.requestVoiceCapture()
        } else if (mode == EssenciaActivity.MODE_SYNC) {
            currentOnSyncRequest()
        } else if (mode == EssenciaActivity.MODE_MEETING) {
            currentOnMeetingRequest()
        } else if (mode == EssenciaActivity.MODE_LOCAL_API) {
            currentOnLocalApiRequest()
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
    LaunchedEffect(
        processor.processingNoteId,
        processor.recording,
        processor.idleRearmEpoch,
    ) {
        delay(120_000)
        // "Keep AI engine always on" (ADR-0034) disables the idle
        // unload entirely while the process lives. A streaming Ask
        // turn (ADR-0109 §4) holds its engine too — the turn-end
        // re-arm ([CaptureProcessor.scheduleIdleUnload]) restarts
        // this timer.
        if (processor.processingNoteId == null && !processor.recording &&
            !processor.askActive && !EngineAlwaysOn.isEnabled(context)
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
        // Sync the observable queue membership (inspector Stop targets)
        // from the authoritative queue: captures enqueued outside the
        // processor (composer save, Essential Key) bump this version too.
        processor.refreshQueuedIds()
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
