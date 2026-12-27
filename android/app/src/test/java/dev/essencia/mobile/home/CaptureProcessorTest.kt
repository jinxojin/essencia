package dev.essencia.mobile.home

import dev.essencia.mobile.capture.AutoProcessQueue
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import uniffi.essencia_core.CaptureFfi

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
}
