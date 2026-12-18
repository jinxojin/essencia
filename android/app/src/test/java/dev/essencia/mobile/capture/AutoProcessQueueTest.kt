package dev.essencia.mobile.capture

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-0010 queue encoding/dedupe rules (pure helpers, no Android prefs). */
class AutoProcessQueueTest {

    @Test
    fun encodeDecodeRoundTrips() {
        val queue = listOf("id-1", "id-2", "id-3")
        assertEquals(queue, AutoProcessQueue.decode(AutoProcessQueue.encode(queue)))
    }

    @Test
    fun decodeToleratesEmptyAndBlankLines() {
        assertEquals(emptyList<String>(), AutoProcessQueue.decode(null))
        assertEquals(emptyList<String>(), AutoProcessQueue.decode(""))
        assertEquals(listOf("a", "b"), AutoProcessQueue.decode("a\n\nb\n"))
    }

    @Test
    fun enqueueKeepsFifoOrderAndDedupes() {
        val queue = mutableListOf<String>()
        AutoProcessQueue.enqueueTo(queue, "first")
        AutoProcessQueue.enqueueTo(queue, "second")
        AutoProcessQueue.enqueueTo(queue, "first")
        assertEquals(listOf("first", "second"), queue)
    }

    @Test
    fun enqueueRejectsBlankIds() {
        val queue = mutableListOf<String>()
        AutoProcessQueue.enqueueTo(queue, "")
        AutoProcessQueue.enqueueTo(queue, "   ")
        assertTrue(queue.isEmpty())
    }

    // -- Concurrency: the synchronized read-modify-write path -------

    private class MemoryStorage : AutoProcessQueue.QueueStorage {
        private val raw = AtomicReference<String?>(null)

        override fun read(): String? = raw.get()

        override fun write(raw: String) {
            this.raw.set(raw)
        }
    }

    @Test
    fun concurrentEnqueueAndRemoveNeverLoseUpdates() {
        val storage = MemoryStorage()
        val seeds = (0 until 150).map { "seed-$it" }
        storage.write(AutoProcessQueue.encode(seeds))
        val added = (0 until 150).map { "new-$it" }
        val versionBefore = AutoProcessQueue.version.value

        // Every id has a dedicated thread and one shared duplicate
        // enqueuer: without the lock a read-then-write pair could
        // drop an enqueue, resurrect a removed id, or double-insert
        // the duplicate. All threads hit a start barrier so the
        // race is maximized rather than serialized by launch order.
        val start = CountDownLatch(1)
        val threads = mutableListOf<Thread>()
        threads += Thread {
            start.await()
            added.forEach { AutoProcessQueue.enqueueVia(storage, it) }
        }
        threads += Thread {
            start.await()
            added.forEach { AutoProcessQueue.enqueueVia(storage, it) }
        }
        seeds.forEach { id ->
            threads += Thread {
                start.await()
                AutoProcessQueue.removeVia(storage, id)
            }
        }
        threads.forEach { it.start() }
        start.countDown()
        threads.forEach { it.join() }

        val final = AutoProcessQueue.pendingVia(storage)
        assertEquals(added.toSet(), final.toSet())
        assertTrue(seeds.none { it in final })
        // The duplicate enqueue is deduped, but every enqueue call
        // still signals exactly once (atomic StateFlow.update).
        assertEquals(versionBefore + 300, AutoProcessQueue.version.value)
    }

    @Test
    fun concurrentEnqueueDedupesTheSameIdExactlyOnce() {
        val storage = MemoryStorage()
        val versionBefore = AutoProcessQueue.version.value
        val start = CountDownLatch(1)
        val threads = List(16) {
            Thread {
                start.await()
                AutoProcessQueue.enqueueVia(storage, "shared")
            }
        }
        threads.forEach { it.start() }
        start.countDown()
        threads.forEach { it.join() }

        assertEquals(listOf("shared"), AutoProcessQueue.pendingVia(storage))
        assertEquals("shared", AutoProcessQueue.peekVia(storage))
        assertEquals(versionBefore + 16, AutoProcessQueue.version.value)

        AutoProcessQueue.removeVia(storage, "shared")
        assertTrue(AutoProcessQueue.pendingVia(storage).isEmpty())
        assertNull(AutoProcessQueue.peekVia(storage))
    }

    @Test
    fun claimNextPopsHeadAtomicallyBeforeExecution() {
        val storage = MemoryStorage()
        AutoProcessQueue.enqueueVia(storage, "first")
        AutoProcessQueue.enqueueVia(storage, "second")

        assertEquals("first", AutoProcessQueue.claimNextVia(storage))
        assertEquals(listOf("second"), AutoProcessQueue.pendingVia(storage))
        assertEquals("second", AutoProcessQueue.claimNextVia(storage))
        assertNull(AutoProcessQueue.claimNextVia(storage))
        assertTrue(AutoProcessQueue.pendingVia(storage).isEmpty())
    }

    // -- Composer send-path gate (ComposerContent.kt) ----------------

    @Test
    fun composerSendEnqueuesOnlyWhenAutoProcessEnabled() {
        val storage = MemoryStorage()
        val versionBefore = AutoProcessQueue.version.value
        var enabled = false

        // Auto-process off (user disabled it in Setup): the composer
        // send must not enqueue, exactly like maybeAutoProcess/EssentialKeyService.
        enqueueAutoProcessIfEnabled(
            isEnabled = { enabled },
            enqueue = { AutoProcessQueue.enqueueVia(storage, "cap-1") },
        )
        assertTrue(AutoProcessQueue.pendingVia(storage).isEmpty())
        assertEquals(versionBefore, AutoProcessQueue.version.value)

        enabled = true
        enqueueAutoProcessIfEnabled(
            isEnabled = { enabled },
            enqueue = { AutoProcessQueue.enqueueVia(storage, "cap-1") },
        )
        assertEquals(listOf("cap-1"), AutoProcessQueue.pendingVia(storage))
        assertEquals(versionBefore + 1, AutoProcessQueue.version.value)
    }
}
