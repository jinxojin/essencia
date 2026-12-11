package dev.essencia.mobile.home

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.essencia.mobile.capture.AutoProcessQueue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.essencia_core.CaptureFfi
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_mobile.TransportHandle

/** Engine inputs resolved for one Process tap (ADR-0008 slices 3–5). */
data class ProcessSelection(
    val textModelPath: String,
    val textThreads: Int,
    val speechModelPath: String,
    val visionProjectorPath: String,
    val gateBlocked: Boolean,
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

    suspend fun refreshNotes() {
        val current = getHandle() ?: return
        setNotes(withContext(Dispatchers.IO) { current.listCaptures(50u) })
        notesLoaded = true
    }

    fun trashNote(note: CaptureFfi) {
        val current = getHandle() ?: return
        scope.launch {
            try {
                withContext(Dispatchers.IO) { current.trashCapture(note.id) }
                setNotes(withContext(Dispatchers.IO) { current.listCaptures(50u) })
                onTrashed()
                notice = "Moved to Trash."
            } catch (e: Exception) {
                error = e.message ?: "could not trash note"
            }
        }
    }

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
        val currentTransport = getTransport() ?: return
        val currentHandle = getHandle() ?: return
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
                setNotes(withContext(Dispatchers.IO) {
                    currentHandle.listCaptures(50u)
                })
                notesLoaded = true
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
        if (getHandle() == null || !notesLoaded) return
        if (!AutoProcessQueue.isEnabled(context)) return
        val nextId = AutoProcessQueue.peek(context) ?: return
        val note = getNotes().firstOrNull { it.id == nextId }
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
                        selection.textThreads.toUInt(),
                        selection.speechModelPath,
                        selection.visionProjectorPath,
                    )
                }
            }
        }
    }

    fun unloadEngine() {
        val currentTransport = getTransport() ?: return
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { currentTransport.unloadProcessingEngine() }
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
): CaptureProcessor {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val processor = remember {
        CaptureProcessor(
            scope = scope,
            context = context,
            getHandle = { handle },
            getTransport = { transport },
            getNotes = getNotes,
            setNotes = setNotes,
            onTrashed = onTrashed,
        )
    }

    LaunchedEffect(transport) {
        processor.warmEngine()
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
