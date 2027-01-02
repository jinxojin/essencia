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


/** Recording timer label, e.g. "1:05" (minutes not wrapped). */
fun formatElapsed(ms: Long): String {
    val totalSeconds = ms / 1000
    return "%d:%02d".format(totalSeconds / 60, totalSeconds % 60)
}

/** Captures per Library page (ADR-0076); the first load is one page. */
const val CAPTURE_PAGE_SIZE = 50

/** Live processing stage row (ADR-0111 Phase 1): the stage label and
 *  window counter the inspector renders while a long run is in flight.
 *  Counts and stage labels only — never transcripts or user content. */
data class ProcessingStage(
    val captureId: String,
    /** `transcribe` / `classify` / `map` / `reduce` (Tape Mode slice 1
     *  added `classify`; the inspector maps each to its label). */
    val stage: String,
    val completed: Long,
    val total: Long,
)

/** Progress-poll cadence while a run is active (ADR-0111 Phase 1). */
const val PROCESS_POLL_INTERVAL_MS = 300L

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
 * Pure synchronous drain coordinator exercised by JVM unit tests: verifies
 * readiness before atomically claiming the queue head so a native abort/OOM
 * mid-inference never leaves the capture stuck at head. [findNote] only sees
 * the in-memory list, which can lag a claim when a capture is enqueued while
 * an earlier inference is still running; [fallbackFind] (an authoritative
 * store lookup) resolves such stale misses, and only its own miss means the
 * capture is genuinely missing/deleted and is skipped. The production drain
 * path is [drainQueueNextAsync], which hops the blocking store reads to
 * [Dispatchers.IO] so Compose state stays on the caller's (main) thread.
 */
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
 * Async drain loop used by [CaptureProcessor.drainQueue]: same semantics as
 * [drainQueueNext] (claim before process, one process per iteration, the
 * [startProcess] done callback chains the next iteration), but the blocking
 * queue claim hops to [Dispatchers.IO] and [fallbackFind] is a suspend hook
 * (the production fallback hops its blocking store read the same way), so
 * the readiness gate and the in-memory note lookup — Compose state — stay on
 * the caller's (main) thread.
 */
internal suspend fun drainQueueNextAsync(
    storage: AutoProcessQueue.QueueStorage,
    canDrain: () -> Boolean,
    findNote: (String) -> CaptureFfi?,
    fallbackFind: (suspend (String) -> CaptureFfi?)? = null,
    startProcess: suspend (CaptureFfi, suspend () -> Unit) -> Unit,
) {
    while (canDrain()) {
        val nextId = withContext(Dispatchers.IO) { AutoProcessQueue.claimNextVia(storage) } ?: return
        val note = findNote(nextId) ?: fallbackFind?.invoke(nextId) ?: continue
        startProcess(note) { drainQueueNextAsync(storage, canDrain, findNote, fallbackFind, startProcess) }
        return
    }
}

/**
 * Non-overlapping drain guard shared between [CaptureProcessor.drainQueue]
 * and JVM unit tests: a request arriving while [guard] is held is skipped
 * (the running iteration re-drains on its own completion), so two queue
 * claim loops never overlap and no capture is stranded.
 */
internal suspend fun runExclusive(guard: AtomicBoolean, block: suspend () -> Unit) {
    if (!guard.compareAndSet(false, true)) return
    try {
        block()
    } finally {
        guard.set(false)
    }
}

/**
 * One running capture job: its coroutine plus its OWN cancel flag, so a
 * Stop for capture A can never flip the flag of a later run of A. [job]
 * is assigned right after [CaptureJobRegistry.register] returns (both on
 * the main thread, no suspension between them), so a Stop always sees a
 * job or an already-finished run.
 */
internal class ActiveCaptureJob(val cancelled: AtomicBoolean) {
    @Volatile
    var job: Job? = null
}

/**
 * Per-capture cancellation registry (inspector Stop): capture id -> running
 * job. Thread-safe because the processor's job can finish on any dispatcher
 * while the UI thread cancels; [remove] is identity-checked so a late
 * `finally` from a cancelled run never evicts the replacement job a
 * re-process installed for the same capture.
 */
internal class CaptureJobRegistry {
    private val jobs = ConcurrentHashMap<String, ActiveCaptureJob>()

    /** Registers a fresh (uncancelled, job-less) entry for [captureId]. */
    fun register(captureId: String): ActiveCaptureJob =
        ActiveCaptureJob(AtomicBoolean(false)).also { jobs[captureId] = it }

    /** The current entry, or null when nothing is registered. */
    fun entry(captureId: String): ActiveCaptureJob? = jobs[captureId]

    /** Removes the entry only when it is still this exact instance. */
    fun remove(captureId: String, entry: ActiveCaptureJob): Boolean =
        jobs.remove(captureId, entry)

    /** Ids with a registered job. */
    fun activeIds(): Set<String> = jobs.keys.toSet()
}

/**
 * Inspector Stop for one capture (2026-12-27): dequeue it from the
 * auto-process queue, flip its per-capture cancel flag, cancel its job, ask
 * the resident engines to stop cooperatively, and clear the active UI state
 * immediately — the sheet never waits for native teardown.
 *
 * Ordering matters: the job is cancelled BEFORE the engine cancel so a run
 * that has not entered its IO block yet never starts (the suspending call
 * throws first), which keeps "cancel landed between the run's snapshot and
 * its first decode step" impossible. Returns true when a running job was
 * found; a queued-only capture is still dequeued and cleared.
 */
internal fun cancelCaptureProcessing(
    captureId: String,
    registry: CaptureJobRegistry,
    dequeue: () -> Unit,
    requestEngineCancel: () -> Unit,
    clearActiveState: () -> Unit,
): Boolean {
    val entry = registry.entry(captureId)
    entry?.cancelled?.set(true)
    entry?.job?.cancel()
    dequeue()
    requestEngineCancel()
    clearActiveState()
    return entry != null
}

/**
 * Post-processing bookkeeping shared by [CaptureProcessor.processNote] and
 * JVM unit tests: only the in-flight capture that matches [finishedId]
 * clears the processing/active-job state, and the cancel flag resets for
 * the next run.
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

/** Degraded-run notice pair for one [CaptureProcessor.processNote] run:
 *  the general banner [notice] and the engine-specific
 *  [engineFallbackNotice] (the one-tap fallback back to llama.cpp
 *  (Stable)). `null` leaves the corresponding scaffold state untouched
 *  (notice) or clears it (engineFallbackNotice). */
internal data class FallbackNotices(
    val notice: String? = null,
    val engineFallbackNotice: String? = null,
)

/**
 * Pure resolver for the degraded-run notices (2027-01-01 honesty fix):
 * a silent recording or a missing Whisper model must never be blamed on
 * the text engine. Callers gate this behind `!cancelledLate` (a cancelled
 * run speaks for nothing). Resolution order:
 *
 * 1. A CPU-feature gate block outranks everything — the device itself
 *    lacks the ARM features the engines need.
 * 2. A transcription-failure class label (telemetry, fixed vocabulary:
 *    "no_speech", "no_speech_model", "wav_io", "whisper_unavailable",
 *    "timeout", "cancelled") wins over the engine-specific notices
 *    whenever the LiteRT driver itself did not error: silence, a missing
 *    Whisper model, an unreadable WAV, and an unavailable/timed-out
 *    Whisper each get their own honest copy; "cancelled" stays silent
 *    (Stop is the user's own choice); an unrecognised label falls
 *    through to the engine notices (existing behaviour).
 * 3. Otherwise the exact existing engine notices: LiteRT-LM fallback
 *    (driver error first, else reduce metadata), Custom Endpoint
 *    fallback, and the stable llama.cpp fallback (no text model at all
 *    vs a model that ran and fell back).
 */
internal fun resolveFallbackNotices(
    gateBlocked: Boolean,
    useLiteRt: Boolean,
    useCustomEndpoint: Boolean,
    textModelPath: String,
    aiStatus: String,
    transcribeError: String?,
    liteRtError: String?,
    reduceError: String?,
    tapeKind: String?,
    stage2Attempts: Int?,
): FallbackNotices {
    if (gateBlocked) {
        return FallbackNotices(
            notice = "Fallback used: this device lacks the " +
                "ARM features the engine needs.",
        )
    }
    val isFallback = aiStatus == "fallback"
    if (isFallback && liteRtError == null) {
        when (transcribeError) {
            "no_speech" -> return FallbackNotices(
                notice = "No speech detected in this recording.",
            )
            "no_speech_model" -> return FallbackNotices(
                notice = "No speech model selected — install Whisper " +
                    "in Settings > Local Models.",
            )
            "wav_io" -> return FallbackNotices(
                notice = "Audio file could not be read — kept capture notes.",
            )
            "whisper_unavailable", "timeout" -> return FallbackNotices(
                notice = "Speech transcription could not run — tap Process to retry.",
            )
            // A cancelled transcription stays silent: Stop is the user's
            // own choice. Any other label falls through below.
            "cancelled" -> return FallbackNotices()
            else -> Unit
        }
    }
    if (useLiteRt && (isFallback || liteRtError != null)) {
        val detail = liteRtError
            ?: reduceError?.let { reduceErr ->
                "reduce $reduceErr (kind=${tapeKind ?: "none"}, attempts=${stage2Attempts ?: 0})"
            }
            ?: "pipeline reported \"$aiStatus\""
        return FallbackNotices(
            engineFallbackNotice =
                "LiteRT-LM fell back: $detail. Switch back to llama.cpp (Stable), or " +
                    "re-download the experimental model.",
        )
    }
    if (useCustomEndpoint && isFallback) {
        return FallbackNotices(
            engineFallbackNotice =
                "Custom endpoint fell back. Check Settings > Local Models, " +
                    "or switch back to llama.cpp (Stable).",
        )
    }
    if (!useLiteRt && !useCustomEndpoint && isFallback) {
        // Stable llama.cpp fallback (a decode timeout or an unusable
        // reply lands here): say so honestly, because the capture
        // otherwise looks processed while it keeps its raw text. No
        // model at all is a different problem from a model that ran
        // and fell back.
        return FallbackNotices(
            notice = if (textModelPath.isEmpty()) {
                "No local text model selected — kept raw capture."
            } else {
                "Local processing fell back — kept transcript and notes. " +
                    "Tap Process to retry."
            },
        )
    }
    // Clean run: retire any stale engine notice; the general notice is
    // left untouched (success is silent per ADR-0067).
    return FallbackNotices()
}

internal fun restoreTapeSegmentsIfModified(
    core: CoreHandle?,
    captureId: String,
    snapshot: List<TapeSegmentFfi>?,
) {
    if (core == null || snapshot == null) return
    runCatching { core.replaceTapeSegments(captureId, snapshot) }
}

/**
 * Consume pending share-sheet text synchronously before launching on the
 * scaffold [scope] so Compose cancelling the LaunchedEffect on state clear
 * never cancels save, refresh, sync scheduling, or auto-process.
 */
internal fun dispatchPendingSharedText(
    scope: CoroutineScope,
    pendingState: MutableState<String?>,
    onSave: suspend (String) -> Unit,
) {
    val text = pendingState.value ?: return
    pendingState.value = null
    scope.launch {
        onSave(text)
    }
}

/**
 * Consume a pending share-sheet batch synchronously before launching on the
 * scaffold [scope] so Compose cancelling the LaunchedEffect on state clear
 * never cancels batch intake.
 */
internal fun <T> dispatchPendingSharedBatch(
    scope: CoroutineScope,
    pendingState: MutableState<List<T>>,
    onSaveBatch: suspend (List<T>) -> Unit,
) {
    val items = pendingState.value
    if (items.isEmpty()) return
    pendingState.value = emptyList()
    scope.launch {
        onSaveBatch(items)
    }
}
