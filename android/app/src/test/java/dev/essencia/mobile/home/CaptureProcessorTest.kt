package dev.essencia.mobile.home

import androidx.compose.runtime.mutableStateOf
import dev.essencia.mobile.capture.AutoProcessQueue
import dev.essencia.mobile.models.InferenceEngine
import dev.essencia.mobile.models.TapeKindPreference
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import uniffi.essencia_core.CaptureFfi
import uniffi.essencia_core.TimedSegmentFfi

/** JVM tests for [drainQueueNext]/[drainQueueNextAsync] crash-loop and
 *  queue-draining semantics, plus the non-overlapping drain guard. */
class CaptureProcessorTest {

    private class MemoryStorage : AutoProcessQueue.QueueStorage {
        private val raw = AtomicReference<String?>(null)

        override fun read(): String? = raw.get()

        override fun write(raw: String) {
            this.raw.set(raw)
        }
    }

    private fun fakeCapture(id: String): CaptureFfi =
        CaptureFfi(
            id = id,
            sourceId = "local",
            kind = "note",
            title = "Capture $id",
            summary = "",
            body = "Body $id",
            createdAt = null,
            audioPath = null,
            audioAsset = null,
            audioDuration = null,
            transcript = null,
            imageCaption = null,
            imageAsset = null,
            aiStatus = "pending",
            aiDiscardedImage = false,
            tags = emptyList(),
            aiHlc = "",
            aiOriginDevice = "",
            links = emptyList(),
            collectionIds = emptyList(),
            trashedAt = null,
            hlc = "",
            originDevice = "",
            deleted = false,
        )

    @Test
    fun drainDoesNotReprocessCaptureAfterMidFlightCrash() {
        val storage = MemoryStorage()
        AutoProcessQueue.enqueueVia(storage, "poison-cap")
        AutoProcessQueue.enqueueVia(storage, "healthy-cap")
        val notes = mapOf(
            "poison-cap" to fakeCapture("poison-cap"),
            "healthy-cap" to fakeCapture("healthy-cap"),
        )

        val attempted = mutableListOf<String>()
        var crashed = false
        try {
            drainQueueNext(
                storage = storage,
                canDrain = { true },
                findNote = { notes[it] },
                startProcess = { note, _ ->
                    attempted += note.id
                    // Simulate native SIGABRT / process death before onDone/finally runs.
                    throw AssertionError("simulated native crash")
                },
            )
        } catch (_: AssertionError) {
            crashed = true
        }

        assertTrue(crashed)
        assertEquals(listOf("poison-cap"), attempted)
        // Crucial: poison-cap was already popped before native execution,
        // so reopening the app will process healthy-cap instead of looping.
        assertEquals(listOf("healthy-cap"), AutoProcessQueue.pendingVia(storage))

        val reopenedAttempted = mutableListOf<String>()
        drainQueueNext(
            storage = storage,
            canDrain = { true },
            findNote = { notes[it] },
            startProcess = { note, onDone ->
                reopenedAttempted += note.id
                onDone()
            },
        )
        assertEquals(listOf("healthy-cap"), reopenedAttempted)
        assertTrue(AutoProcessQueue.pendingVia(storage).isEmpty())
    }

    @Test
    fun drainSkipsClaimWhenNotReadyOrDisabled() {
        val storage = MemoryStorage()
        AutoProcessQueue.enqueueVia(storage, "cap-1")
        val called = mutableListOf<String>()

        drainQueueNext(
            storage = storage,
            canDrain = { false },
            findNote = { fakeCapture(it) },
            startProcess = { note, _ -> called += note.id },
        )

        assertTrue(called.isEmpty())
        assertEquals(listOf("cap-1"), AutoProcessQueue.pendingVia(storage))
    }

    @Test
    fun drainSkipsMissingNotesAndProcessesNextValidNote() {
        val storage = MemoryStorage()
        AutoProcessQueue.enqueueVia(storage, "missing-1")
        AutoProcessQueue.enqueueVia(storage, "missing-2")
        AutoProcessQueue.enqueueVia(storage, "valid-3")
        val notes = mapOf("valid-3" to fakeCapture("valid-3"))

        val processed = mutableListOf<String>()
        drainQueueNext(
            storage = storage,
            canDrain = { true },
            findNote = { notes[it] },
            startProcess = { note, onDone ->
                processed += note.id
                onDone()
            },
        )

        assertEquals(listOf("valid-3"), processed)
        assertTrue(AutoProcessQueue.pendingVia(storage).isEmpty())
    }

    @Test
    fun drainProcessesMultipleCapturesInFifoOrder() {
        val storage = MemoryStorage()
        AutoProcessQueue.enqueueVia(storage, "cap-1")
        AutoProcessQueue.enqueueVia(storage, "cap-2")
        val notes = mapOf(
            "cap-1" to fakeCapture("cap-1"),
            "cap-2" to fakeCapture("cap-2"),
        )

        val processed = mutableListOf<String>()
        drainQueueNext(
            storage = storage,
            canDrain = { true },
            findNote = { notes[it] },
            startProcess = { note, onDone ->
                processed += note.id
                onDone()
            },
        )

        assertEquals(listOf("cap-1", "cap-2"), processed)
        assertTrue(AutoProcessQueue.pendingVia(storage).isEmpty())
    }

    // -- Stale-snapshot guard: in-memory list lags the claim ---------

    @Test
    fun drainResolvesStaleMissViaFallbackStoreLookup() {
        val storage = MemoryStorage()
        AutoProcessQueue.enqueueVia(storage, "stale-cap")
        // In-memory snapshot is empty (refreshNotes() has not landed yet),
        // but the authoritative store already knows the capture.
        val staleSnapshot = emptyMap<String, CaptureFfi>()
        val store = mapOf("stale-cap" to fakeCapture("stale-cap"))

        val processed = mutableListOf<String>()
        val fallbackLookedUp = mutableListOf<String>()
        drainQueueNext(
            storage = storage,
            canDrain = { true },
            findNote = { staleSnapshot[it] },
            fallbackFind = { id ->
                fallbackLookedUp += id
                store[id]
            },
            startProcess = { note, onDone ->
                processed += note.id
                onDone()
            },
        )

        // The regression: a stale miss used to drop the claimed capture
        // from the auto-process queue permanently.
        assertEquals(listOf("stale-cap"), fallbackLookedUp)
        assertEquals(listOf("stale-cap"), processed)
        assertTrue(AutoProcessQueue.pendingVia(storage).isEmpty())
    }

    @Test
    fun drainSkipsGenuinelyMissingCaptureAfterFallbackMissWithoutLooping() {
        val storage = MemoryStorage()
        AutoProcessQueue.enqueueVia(storage, "gone-cap")
        AutoProcessQueue.enqueueVia(storage, "valid-cap")
        val staleSnapshot = emptyMap<String, CaptureFfi>()
        val store = mapOf("valid-cap" to fakeCapture("valid-cap"))

        val processed = mutableListOf<String>()
        var fallbackCalls = 0
        drainQueueNext(
            storage = storage,
            canDrain = { true },
            findNote = { staleSnapshot[it] },
            fallbackFind = { id ->
                fallbackCalls += 1
                store[id]
            },
            startProcess = { note, onDone ->
                processed += note.id
                onDone()
            },
        )

        // Both ids were claimed exactly once: the fallback miss skips
        // "gone-cap" and the drain moves on — no re-claim loop.
        assertEquals(2, fallbackCalls)
        assertEquals(listOf("valid-cap"), processed)
        assertTrue(AutoProcessQueue.pendingVia(storage).isEmpty())
    }

    @Test
    fun cancelOrTimeoutClearsProcessingStateAndLetsQueueAdvance() {
        val storage = MemoryStorage()
        AutoProcessQueue.enqueueVia(storage, "slow-cap")
        AutoProcessQueue.enqueueVia(storage, "next-cap")

        var processingId: String? = null
        val cancelFlag = AtomicBoolean(false)
        val attempted = mutableListOf<String>()
        val completed = mutableListOf<String>()

        drainQueueNext(
            storage = storage,
            canDrain = { processingId == null },
            findNote = { fakeCapture(it) },
            startProcess = { note, onDone ->
                processingId = note.id
                attempted += note.id
                if (note.id == "slow-cap") {
                    // Simulate user cancel / wall-clock timeout mid-run.
                    cancelFlag.set(true)
                } else {
                    completed += note.id
                }
                if (finishActiveProcessing(processingId, note.id, cancelFlag)) {
                    processingId = null
                }
                onDone()
            },
        )

        assertEquals(listOf("slow-cap", "next-cap"), attempted)
        assertEquals(listOf("next-cap"), completed)
        assertEquals(null, processingId)
        assertFalse(cancelFlag.get())
        assertTrue(AutoProcessQueue.pendingVia(storage).isEmpty())
    }

    // -- Async drain path (production): IO-hopped claim + guard --------

    @Test
    fun asyncDrainClaimsHeadBeforeProcessAndChainsViaDoneCallback() = runBlocking {
        val storage = MemoryStorage()
        AutoProcessQueue.enqueueVia(storage, "cap-1")
        AutoProcessQueue.enqueueVia(storage, "cap-2")
        val notes = mapOf(
            "cap-1" to fakeCapture("cap-1"),
            "cap-2" to fakeCapture("cap-2"),
        )

        val processed = mutableListOf<String>()
        val queueSizeAtProcessStart = mutableListOf<Int>()
        drainQueueNextAsync(
            storage = storage,
            canDrain = { true },
            findNote = { notes[it] },
            startProcess = { note, onDone ->
                // Claim-before-process: the head is already out of the
                // queue when its process starts (1 remaining, then 0).
                queueSizeAtProcessStart += AutoProcessQueue.pendingVia(storage).size
                processed += note.id
                onDone()
            },
        )

        assertEquals(listOf("cap-1", "cap-2"), processed)
        assertEquals(listOf(1, 0), queueSizeAtProcessStart)
        assertTrue(AutoProcessQueue.pendingVia(storage).isEmpty())
    }

    @Test
    fun asyncDrainResolvesStaleMissViaSuspendFallback() = runBlocking {
        val storage = MemoryStorage()
        AutoProcessQueue.enqueueVia(storage, "stale-cap")
        // In-memory snapshot is empty (refreshNotes() has not landed yet),
        // but the authoritative store already knows the capture.
        val staleSnapshot = emptyMap<String, CaptureFfi>()
        val store = mapOf("stale-cap" to fakeCapture("stale-cap"))

        val processed = mutableListOf<String>()
        drainQueueNextAsync(
            storage = storage,
            canDrain = { true },
            findNote = { staleSnapshot[it] },
            fallbackFind = { id -> store[id] },
            startProcess = { note, onDone ->
                processed += note.id
                onDone()
            },
        )

        assertEquals(listOf("stale-cap"), processed)
        assertTrue(AutoProcessQueue.pendingVia(storage).isEmpty())
    }

    @Test
    fun nonOverlappingGuardSkipsDrainWhileIterationRuns() = runBlocking {
        val guard = AtomicBoolean(false)
        val events = mutableListOf<String>()
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()

        val first = launch {
            runExclusive(guard) {
                firstStarted.complete(Unit)
                releaseFirst.await()
                events += "first"
            }
        }
        firstStarted.await()
        // A drain request while the iteration holds the guard is skipped
        // outright — the running iteration re-drains on its own completion.
        runExclusive(guard) { events += "skipped" }
        assertTrue(events.isEmpty())
        releaseFirst.complete(Unit)
        first.join()
        // After release the guard is free again: the next request runs.
        runExclusive(guard) { events += "third" }
        assertEquals(listOf("first", "third"), events)
        assertFalse(guard.get())
    }

    // -- Trash sequence: the Library Trash pill regression -----------

    @Test
    fun trashRefreshesTrashedListSoTrashPillUpdatesImmediately() = runBlocking {
        val calls = mutableListOf<String>()
        trashCaptureAndRefresh(
            trash = { calls += "trash" },
            refreshNotes = { calls += "notes" },
            refreshTrashedNotes = { calls += "trashed" },
            noteWritten = { calls += "written" },
            onTrashed = { calls += "onTrashed" },
        )
        // The regression: the sequence skipped "trashed", leaving the
        // Trash pill at "Trash 0" until Library was re-entered.
        assertEquals(
            listOf("trash", "notes", "trashed", "written", "onTrashed"),
            calls,
        )
    }

    // -- Inspector Stop (2026-12-27): per-capture cancellation ----------

    /** Queued-only capture: Stop dequeues it and clears the active state
      *  without any engine run ever starting. */
    @Test
    fun cancelQueuedCaptureResetsToUnprocessedWithoutRunningEngine() {
        val storage = MemoryStorage()
        AutoProcessQueue.enqueueVia(storage, "queued-cap")
        AutoProcessQueue.enqueueVia(storage, "next-cap")
        val registry = CaptureJobRegistry()
        val cleared = mutableListOf<String>()
        var engineCancelCalls = 0

        val found = cancelCaptureProcessing(
            captureId = "queued-cap",
            registry = registry,
            dequeue = { AutoProcessQueue.removeVia(storage, "queued-cap") },
            requestEngineCancel = { engineCancelCalls += 1 },
            clearActiveState = { cleared += "queued-cap" },
        )

        // Nothing was running: no job to cancel, no engine work, and the
        // capture is simply out of the queue (unprocessed again).
        assertFalse(found)
        assertEquals(listOf("next-cap"), AutoProcessQueue.pendingVia(storage))
        assertEquals(1, engineCancelCalls)
        assertEquals(listOf("queued-cap"), cleared)
        assertEquals(null, registry.entry("queued-cap"))
    }

    /** In-flight capture: Stop flips the per-capture flag, cancels the
      *  job, and the late native result is discarded (never applied). */
    @Test
    fun cancelInFlightCaptureDiscardsLateOutput() = runBlocking {
        val registry = CaptureJobRegistry()
        val entry = registry.register("running-cap")
        val applied = mutableListOf<String>()
        val gate = CompletableDeferred<Unit>()
        var engineCancelCalls = 0

        // Models the blocking native call: it keeps running past the
        // coroutine cancel (JNI ignores it) and returns late.
        val job = launch {
            withContext(NonCancellable) {
                gate.await()
                if (!entry.cancelled.get()) applied += "running-cap"
            }
        }
        entry.job = job

        val found = cancelCaptureProcessing(
            captureId = "running-cap",
            registry = registry,
            dequeue = {},
            requestEngineCancel = { engineCancelCalls += 1 },
            clearActiveState = {},
        )

        assertTrue(found)
        assertTrue(entry.cancelled.get())
        assertTrue(job.isCancelled)
        gate.complete(Unit)
        job.join()
        assertEquals(1, engineCancelCalls)
        // The late output is dropped, not written anywhere.
        assertTrue(applied.isEmpty())
    }

    /** Stop then delete: the capture stays deleted — a late result never
      *  resurrects it, and the registry entry is gone for good. */
    @Test
    fun cancelThenDeleteDoesNotResurrectCapture() = runBlocking {
        val registry = CaptureJobRegistry()
        val entry = registry.register("doomed-cap")
        var trashed = false
        val committed = mutableListOf<String>()
        val gate = CompletableDeferred<Unit>()
        val job = launch {
            withContext(NonCancellable) {
                gate.await()
                // Late commit guard, same shape as the Rust write guard:
                // cancelled OR missing/trashed commits nothing.
                if (!entry.cancelled.get() && !trashed) committed += "doomed-cap"
            }
        }
        entry.job = job

        cancelCaptureProcessing(
            captureId = "doomed-cap",
            registry = registry,
            dequeue = {},
            requestEngineCancel = {},
            clearActiveState = {},
        )
        trashed = true
        gate.complete(Unit)
        job.join()
        // The cancelled run's `finally` cleanup removes its own entry.
        assertTrue(registry.remove("doomed-cap", entry))
        assertEquals(null, registry.entry("doomed-cap"))
        assertTrue(committed.isEmpty())
        assertTrue(trashed)
    }

    /** Stop then re-process: the cancelled run's late `finally` removes
      *  its OWN entry by identity and never evicts the replacement job,
      *  nor clears the new run's processing state. */
    @Test
    fun cancelThenReprocessDoesNotClobberNewJob() = runBlocking {
        val registry = CaptureJobRegistry()
        val oldEntry = registry.register("rerun-cap")
        val oldJob = launch { withContext(NonCancellable) { CompletableDeferred<Unit>().await() } }
        oldEntry.job = oldJob

        cancelCaptureProcessing(
            captureId = "rerun-cap",
            registry = registry,
            dequeue = {},
            requestEngineCancel = {},
            clearActiveState = {},
        )
        assertTrue(oldEntry.cancelled.get())

        // Re-process installs a NEW job for the same capture.
        val newEntry = registry.register("rerun-cap")
        val newJob = launch { }
        newEntry.job = newJob
        var processingNoteId: String? = "rerun-cap"

        // The old run's finally: it must not clear the new run's state.
        val ownsProcessingState = registry.entry("rerun-cap") === oldEntry
        val cleared = finishActiveProcessing(
            currentProcessingId = if (ownsProcessingState) processingNoteId else null,
            finishedId = "rerun-cap",
            cancelFlag = oldEntry.cancelled,
        )
        assertFalse(cleared)
        assertFalse(registry.remove("rerun-cap", oldEntry))
        // The replacement survives, uncalled and uncancelled.
        assertEquals(newEntry, registry.entry("rerun-cap"))
        assertEquals("rerun-cap", processingNoteId)
        assertFalse(newEntry.cancelled.get())
        newJob.cancel()
        oldJob.cancel()
    }

    @Test
    fun failedTrashSkipsEveryRefresh() = runBlocking {
        val calls = mutableListOf<String>()
        try {
            trashCaptureAndRefresh(
                trash = { error("trash failed") },
                refreshNotes = { calls += "notes" },
                refreshTrashedNotes = { calls += "trashed" },
                noteWritten = { calls += "written" },
                onTrashed = { calls += "onTrashed" },
            )
            fail("expected the trash failure to propagate")
        } catch (_: IllegalStateException) {
            // Mirrors trashNote's catch: error banner, no refreshes.
        }
        assertTrue(calls.isEmpty())
    }

    // -- Fallback notice resolution (2027-01-01 honesty fix) -------------
    //
    // A silent recording or a missing Whisper model must never be blamed
    // on the text engine; genuine engine fallbacks keep their exact
    // existing notices.

    private fun notices(
        transcribeError: String? = null,
        liteRtError: String? = null,
        reduceError: String? = null,
        gateBlocked: Boolean = false,
        useLiteRt: Boolean = false,
        useCustomEndpoint: Boolean = false,
        textModelPath: String = "/models/qwen.gguf",
        aiStatus: String = "fallback",
    ) = resolveFallbackNotices(
        gateBlocked = gateBlocked,
        useLiteRt = useLiteRt,
        useCustomEndpoint = useCustomEndpoint,
        textModelPath = textModelPath,
        aiStatus = aiStatus,
        transcribeError = transcribeError,
        liteRtError = liteRtError,
        reduceError = reduceError,
        tapeKind = null,
        stage2Attempts = null,
    )

    @Test
    fun noSpeechNoticeBeatsEveryEngineOnAllThreeEngines() {
        // llama.cpp (stable), LiteRT-LM (no driver error), Custom Endpoint.
        val engines = listOf(
            Triple(false, false, "llama.cpp"),
            Triple(true, false, "LiteRT-LM"),
            Triple(false, true, "CustomEndpoint"),
        )
        for ((liteRt, endpoint, name) in engines) {
            val resolved = notices(
                transcribeError = "no_speech",
                useLiteRt = liteRt,
                useCustomEndpoint = endpoint,
            )
            assertEquals(
                "$name must hear the honest silence notice",
                "No speech detected in this recording.",
                resolved.notice,
            )
            assertNull("$name must not be blamed", resolved.engineFallbackNotice)
        }
    }

    @Test
    fun noSpeechModelNoticePointsAtWhisperInstallEvenOnLiteRt() {
        val resolved = notices(transcribeError = "no_speech_model", useLiteRt = true)
        assertEquals(
            "No speech model selected — install Whisper in Settings > Local Models.",
            resolved.notice,
        )
        assertNull(resolved.engineFallbackNotice)
    }

    @Test
    fun wavIoAndWhisperUnavailableNoticesDoNotBlameTheLlm() {
        val io = notices(transcribeError = "wav_io", useLiteRt = true)
        assertEquals("Audio file could not be read — kept capture notes.", io.notice)
        assertNull(io.engineFallbackNotice)
        val unavailable = notices(transcribeError = "whisper_unavailable")
        assertEquals(
            "Speech transcription could not run — tap Process to retry.",
            unavailable.notice,
        )
        assertNull(unavailable.engineFallbackNotice)
        val timeout = notices(transcribeError = "timeout", useCustomEndpoint = true)
        assertEquals(
            "Speech transcription could not run — tap Process to retry.",
            timeout.notice,
        )
        assertNull(timeout.engineFallbackNotice)
    }

    @Test
    fun cancelledTranscriptionStaysSilent() {
        // Stop is the user's own choice: no notice, no engine blame.
        val resolved = notices(transcribeError = "cancelled", useLiteRt = true)
        assertNull(resolved.notice)
        assertNull(resolved.engineFallbackNotice)
    }

    @Test
    fun liteRtDriverErrorOutranksTranscriptionLabel() {
        // A real driver error is engine truth: the engine notice wins
        // even when the transcription also reported a class label.
        val resolved = notices(
            transcribeError = "no_speech",
            liteRtError = "decode failed",
            useLiteRt = true,
        )
        assertEquals(
            "LiteRT-LM fell back: decode failed. Switch back to llama.cpp (Stable), " +
                "or re-download the experimental model.",
            resolved.engineFallbackNotice,
        )
        assertNull(resolved.notice)
    }

    @Test
    fun genuineLiteRtFallbackKeepsItsExactNotices() {
        // Driver-error path.
        val driverError = notices(liteRtError = "JNI init failed", useLiteRt = true)
        assertEquals(
            "LiteRT-LM fell back: JNI init failed. Switch back to llama.cpp (Stable), " +
                "or re-download the experimental model.",
            driverError.engineFallbackNotice,
        )
        assertNull(driverError.notice)
        // Reduce-metadata path (no driver error, no transcription label):
        // the detail keeps the exact kind/attempts rendering.
        val reduce = notices(useLiteRt = true, reduceError = "parse: missing closing brace (len=42)")
        assertEquals(
            "LiteRT-LM fell back: reduce parse: missing closing brace (len=42) " +
                "(kind=none, attempts=0). Switch back to llama.cpp (Stable), " +
                "or re-download the experimental model.",
            reduce.engineFallbackNotice,
        )
        assertNull(reduce.notice)
        // Neither label nor metadata: the honest pipeline-status detail.
        val bare = notices(useLiteRt = true)
        assertEquals(
            "LiteRT-LM fell back: pipeline reported \"fallback\". " +
                "Switch back to llama.cpp (Stable), or re-download the experimental model.",
            bare.engineFallbackNotice,
        )
    }

    @Test
    fun genuineCustomEndpointFallbackKeepsItsExactNotice() {
        val resolved = notices(useCustomEndpoint = true)
        assertEquals(
            "Custom endpoint fell back. Check Settings > Local Models, " +
                "or switch back to llama.cpp (Stable).",
            resolved.engineFallbackNotice,
        )
        assertNull(resolved.notice)
    }

    @Test
    fun genuineStableFallbackKeepsItsExactNotices() {
        val ran = notices(transcribeError = null, textModelPath = "/models/qwen.gguf")
        assertEquals(
            "Local processing fell back — kept transcript and notes. Tap Process to retry.",
            ran.notice,
        )
        assertNull(ran.engineFallbackNotice)
        val noModel = notices(transcribeError = null, textModelPath = "")
        assertEquals("No local text model selected — kept raw capture.", noModel.notice)
        assertNull(noModel.engineFallbackNotice)
    }

    @Test
    fun gateBlockedNoticeOutranksEverything() {
        val resolved = notices(
            gateBlocked = true,
            transcribeError = "no_speech",
            useLiteRt = true,
            liteRtError = "boom",
        )
        assertEquals(
            "Fallback used: this device lacks the ARM features the engine needs.",
            resolved.notice,
        )
        assertNull(resolved.engineFallbackNotice)
    }

    @Test
    fun cleanRunRetiresTheEngineNoticeAndLeavesTheBannerUntouched() {
        val resolved = notices(aiStatus = "completed")
        // notice == null means "leave the scaffold banner untouched";
        // engineFallbackNotice == null clears any stale engine notice.
        assertNull(resolved.notice)
        assertNull(resolved.engineFallbackNotice)
    }

    // -- share-sheet coroutine ownership (Workstream 2B) ----------------

    @Test
    fun dispatchPendingSharedTextClearsStateAndSurvivesEffectCancellation() = runBlocking {
        val pendingState = mutableStateOf<String?>("hello shared note")
        val saveStarted = CompletableDeferred<Unit>()
        val allowFinish = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val ownerJob = launch {
            val ownerScope = this
            val effectJob = launch(start = CoroutineStart.UNDISPATCHED) {
                dispatchPendingSharedText(
                    scope = ownerScope,
                    pendingState = pendingState,
                ) { text ->
                    events += "save:$text"
                    saveStarted.complete(Unit)
                    allowFinish.await()
                    events += "refreshNotes"
                    events += "maybeAutoProcess"
                }
                // Keep the effect alive so cancelling it models Compose
                // tearing down LaunchedEffect on the state clear.
                CompletableDeferred<Unit>().await()
            }
            // State is cleared synchronously before the launched effect can cancel.
            assertNull(pendingState.value)
            effectJob.cancel()
            effectJob.join()
            saveStarted.await()
            allowFinish.complete(Unit)
        }
        ownerJob.join()
        assertEquals(
            listOf("save:hello shared note", "refreshNotes", "maybeAutoProcess"),
            events,
        )
    }

    @Test
    fun dispatchPendingSharedBatchClearsStateAndSurvivesEffectCancellation() = runBlocking {
        val pendingState = mutableStateOf(listOf("uri://one", "uri://two"))
        val batchStarted = CompletableDeferred<Unit>()
        val allowFinish = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val ownerJob = launch {
            val ownerScope = this
            val effectJob = launch(start = CoroutineStart.UNDISPATCHED) {
                dispatchPendingSharedBatch(
                    scope = ownerScope,
                    pendingState = pendingState,
                ) { items ->
                    events += "saveBatch:${items.joinToString(",")}"
                    batchStarted.complete(Unit)
                    allowFinish.await()
                    events += "refreshNotes"
                    events += "maybeAutoProcess"
                }
                CompletableDeferred<Unit>().await()
            }
            assertTrue(pendingState.value.isEmpty())
            effectJob.cancel()
            effectJob.join()
            batchStarted.await()
            allowFinish.complete(Unit)
        }
        ownerJob.join()
        assertEquals(
            listOf("saveBatch:uri://one,uri://two", "refreshNotes", "maybeAutoProcess"),
            events,
        )
    }

    @Test
    fun dispatchPendingSharedNoOpsWhenEmpty() = runBlocking {
        val textState = mutableStateOf<String?>(null)
        val batchState = mutableStateOf<List<String>>(emptyList())
        val audioState = mutableStateOf<String?>(null)
        var calls = 0
        dispatchPendingSharedText(this, textState) { calls++ }
        dispatchPendingSharedBatch(this, batchState) { calls++ }
        dispatchPendingSharedAudio(this, audioState) { calls++ }
        assertEquals(0, calls)
    }

    @Test
    fun dispatchPendingSharedAudioClearsStateAndSurvivesEffectCancellation() = runBlocking {
        val pendingState = mutableStateOf<String?>("content://media/audio/42")
        val importStarted = CompletableDeferred<Unit>()
        val allowFinish = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val ownerJob = launch {
            val ownerScope = this
            val effectJob = launch(start = CoroutineStart.UNDISPATCHED) {
                dispatchPendingSharedAudio(
                    scope = ownerScope,
                    pendingState = pendingState,
                ) { uri ->
                    events += "import:$uri"
                    importStarted.complete(Unit)
                    allowFinish.await()
                    events += "refreshNotes"
                    events += "maybeAutoProcess"
                }
                CompletableDeferred<Unit>().await()
            }
            assertNull(pendingState.value)
            effectJob.cancel()
            effectJob.join()
            importStarted.await()
            allowFinish.complete(Unit)
        }
        ownerJob.join()
        assertEquals(
            listOf("import:content://media/audio/42", "refreshNotes", "maybeAutoProcess"),
            events,
        )
    }

    // -- process overrides & pre-diarization helpers --------------------

    @Test
    fun processOverrideHelpersResolveEngineAndTapeKind() {
        assertTrue(ProcessOverride().isDefault)
        assertFalse(ProcessOverride(retranscribeAudio = true).isDefault)
        assertEquals(
            InferenceEngine.LLAMA_STABLE,
            resolveEffectiveEngine(InferenceEngine.LLAMA_STABLE, null),
        )
        assertEquals(
            InferenceEngine.CUSTOM_ENDPOINT,
            resolveEffectiveEngine(
                InferenceEngine.LLAMA_STABLE,
                ProcessOverride(engine = InferenceEngine.CUSTOM_ENDPOINT),
            ),
        )
        assertEquals(
            TapeKindPreference.Auto,
            resolveEffectiveTapeKind(TapeKindPreference.Auto, null),
        )
        assertEquals(
            TapeKindPreference.Interview,
            resolveEffectiveTapeKind(
                TapeKindPreference.Auto,
                ProcessOverride(tapeKindOverride = TapeKindPreference.Interview),
            ),
        )
    }

    @Test
    fun shouldRunTapeDiarizationRespectsRetranscribeFlagAndGuards() {
        assertFalse(
            shouldRunTapeDiarization(
                isTape = true,
                hasAudio = true,
                existingTranscript = "[00:00] Speaker 1: Existing text.",
                retranscribeAudio = false,
                diarizationEnabled = true,
                hasSpeakerModels = true,
                hasSpeechModel = true,
            ),
        )
        assertTrue(
            shouldRunTapeDiarization(
                isTape = true,
                hasAudio = true,
                existingTranscript = "[00:00] Speaker 1: Existing text.",
                retranscribeAudio = true,
                diarizationEnabled = true,
                hasSpeakerModels = true,
                hasSpeechModel = true,
            ),
        )
        assertTrue(
            shouldRunTapeDiarization(
                isTape = true,
                hasAudio = true,
                existingTranscript = "   ",
                retranscribeAudio = false,
                diarizationEnabled = true,
                hasSpeakerModels = true,
                hasSpeechModel = true,
            ),
        )
        assertFalse(
            shouldRunTapeDiarization(
                isTape = false,
                hasAudio = true,
                existingTranscript = null,
                retranscribeAudio = true,
                diarizationEnabled = true,
                hasSpeakerModels = true,
                hasSpeechModel = true,
            ),
        )
        assertFalse(
            shouldRunTapeDiarization(
                isTape = true,
                hasAudio = false,
                existingTranscript = null,
                retranscribeAudio = true,
                diarizationEnabled = true,
                hasSpeakerModels = true,
                hasSpeechModel = true,
            ),
        )
        assertFalse(
            shouldRunTapeDiarization(
                isTape = true,
                hasAudio = true,
                existingTranscript = null,
                retranscribeAudio = true,
                diarizationEnabled = false,
                hasSpeakerModels = true,
                hasSpeechModel = true,
            ),
        )
        assertFalse(
            shouldRunTapeDiarization(
                isTape = true,
                hasAudio = true,
                existingTranscript = null,
                retranscribeAudio = true,
                diarizationEnabled = true,
                hasSpeakerModels = false,
                hasSpeechModel = true,
            ),
        )
        assertFalse(
            shouldRunTapeDiarization(
                isTape = true,
                hasAudio = true,
                existingTranscript = null,
                retranscribeAudio = true,
                diarizationEnabled = true,
                hasSpeakerModels = true,
                hasSpeechModel = false,
            ),
        )
    }

    @Test
    fun nonSpeechJoinedTranscriptDetectsBracketOnlySegments() {
        fun seg(text: String) = TimedSegmentFfi(startMs = 0uL, endMs = 1_000uL, text = text)

        assertEquals(
            "[Music] [Coughing]",
            nonSpeechJoinedTranscript(listOf(seg(" [Music] "), seg("[Coughing]"))),
        )
        assertEquals(
            "[BLANK_AUDIO]",
            nonSpeechJoinedTranscript(listOf(seg("[BLANK_AUDIO]"))),
        )
        assertEquals(
            "[music playing]",
            nonSpeechJoinedTranscript(listOf(seg("[music playing]"))),
        )
        assertNull(nonSpeechJoinedTranscript(listOf(seg("[Music]"), seg("Let's start."))))
        assertNull(nonSpeechJoinedTranscript(listOf(seg("   "), seg(""))))
        assertNull(nonSpeechJoinedTranscript(emptyList()))
    }

    @Test
    fun shouldClearStaleTapeSegmentsMatchesDesktopParity() {
        // Re-transcribe without new speaker segments clears stale segments
        // for both completed and fallback outcomes.
        assertTrue(
            shouldClearStaleTapeSegments(
                cancelledLate = false,
                isTape = true,
                retranscribeAudio = true,
                tapeSegmentsModified = false,
                aiStatus = "completed",
                nonSpeechDetected = false,
            ),
        )
        assertTrue(
            shouldClearStaleTapeSegments(
                cancelledLate = false,
                isTape = true,
                retranscribeAudio = true,
                tapeSegmentsModified = false,
                aiStatus = "fallback",
                nonSpeechDetected = false,
            ),
        )
        // Fresh diarization wrote new segments: keep them.
        assertFalse(
            shouldClearStaleTapeSegments(
                cancelledLate = false,
                isTape = true,
                retranscribeAudio = true,
                tapeSegmentsModified = true,
                aiStatus = "completed",
                nonSpeechDetected = false,
            ),
        )
        // LLM / tape-kind-only reprocess preserves existing speaker segments.
        assertFalse(
            shouldClearStaleTapeSegments(
                cancelledLate = false,
                isTape = true,
                retranscribeAudio = false,
                tapeSegmentsModified = false,
                aiStatus = "completed",
                nonSpeechDetected = false,
            ),
        )
        // Tape non-speech fallback clears stale segments even without retranscribe flag.
        assertTrue(
            shouldClearStaleTapeSegments(
                cancelledLate = false,
                isTape = true,
                retranscribeAudio = false,
                tapeSegmentsModified = false,
                aiStatus = "fallback",
                nonSpeechDetected = true,
            ),
        )
        // Completed status with nonSpeechDetected = true does not trigger the fallback branch.
        assertFalse(
            shouldClearStaleTapeSegments(
                cancelledLate = false,
                isTape = true,
                retranscribeAudio = false,
                tapeSegmentsModified = false,
                aiStatus = "completed",
                nonSpeechDetected = true,
            ),
        )
        // Non-tape fallback with nonSpeechDetected = true does not trigger the tape branch.
        assertFalse(
            shouldClearStaleTapeSegments(
                cancelledLate = false,
                isTape = false,
                retranscribeAudio = false,
                tapeSegmentsModified = false,
                aiStatus = "fallback",
                nonSpeechDetected = true,
            ),
        )
        // Late cancel (Stop) must never clear existing segments.
        assertFalse(
            shouldClearStaleTapeSegments(
                cancelledLate = true,
                isTape = true,
                retranscribeAudio = true,
                tapeSegmentsModified = false,
                aiStatus = "completed",
                nonSpeechDetected = false,
            ),
        )
        assertFalse(
            shouldClearStaleTapeSegments(
                cancelledLate = true,
                isTape = true,
                retranscribeAudio = false,
                tapeSegmentsModified = false,
                aiStatus = "fallback",
                nonSpeechDetected = true,
            ),
        )
    }
}
