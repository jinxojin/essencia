package dev.essencia.mobile.capture

import org.junit.Assert.assertEquals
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
}
