package dev.essencia.mobile.localapi

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Client-activity state for the local API (ADR-0108 phase 2):
 * [LocalApiStateHolder.recordClientActivity] records the sanitized
 * client signal only while the server status says running, replaces it
 * per subsequent client, and every stop/clear status reset drops it.
 * The holder is a process-wide object, so each test starts and ends
 * from a cleared status.
 */
class LocalApiStateHolderTest {

    @Before
    fun resetStatus() {
        LocalApiStateHolder.clear()
    }

    @After
    fun clearStatus() {
        LocalApiStateHolder.clear()
    }

    @Test
    fun recordClientActivity_ignoredWhileServerStopped() {
        // Default status: not running -> never recorded.
        LocalApiStateHolder.recordClientActivity("opencode", "mcp")
        assertNull(LocalApiStateHolder.status.value.lastConnectedClient)

        // A start-failure status is also not running.
        LocalApiStateHolder.set(LocalApiUiStatus(error = "bind failed"))
        LocalApiStateHolder.recordClientActivity("late", "rest")
        assertNull(LocalApiStateHolder.status.value.lastConnectedClient)
    }

    @Test
    fun recordClientActivity_recordsOnlyWhileRunning_andUpdatesPerClient() {
        LocalApiStateHolder.set(
            LocalApiUiStatus(running = true, bindAddr = "127.0.0.1:8765"),
        )
        LocalApiStateHolder.recordClientActivity("opencode", "mcp")
        val first = LocalApiStateHolder.status.value.lastConnectedClient
        assertNotNull(first)
        assertEquals("opencode", first!!.clientName)
        assertEquals("mcp", first.surface)
        assertTrue(first.connectedAtMs > 0)

        // A subsequent client replaces the previous one.
        LocalApiStateHolder.recordClientActivity("desktop-cli", "rest")
        val second = LocalApiStateHolder.status.value.lastConnectedClient
        assertNotNull(second)
        assertEquals("desktop-cli", second!!.clientName)
        assertEquals("rest", second.surface)

        // The running flag + bind address survive the recording.
        assertTrue(LocalApiStateHolder.status.value.running)
        assertEquals("127.0.0.1:8765", LocalApiStateHolder.status.value.bindAddr)
    }

    @Test
    fun stopStatusResetAndClearDropLastConnectedClient() {
        LocalApiStateHolder.set(LocalApiUiStatus(running = true))
        LocalApiStateHolder.recordClientActivity("opencode", "mcp")
        assertNotNull(LocalApiStateHolder.status.value.lastConnectedClient)

        // Stop publishes a fresh status (the startServer/stopServer
        // path): the client signal resets with it.
        LocalApiStateHolder.set(
            LocalApiUiStatus(error = "Stopped after Android's background limit."),
        )
        assertNull(LocalApiStateHolder.status.value.lastConnectedClient)

        // clear() resets everything, including a recorded client.
        LocalApiStateHolder.set(LocalApiUiStatus(running = true))
        LocalApiStateHolder.recordClientActivity("opencode", "mcp")
        assertNotNull(LocalApiStateHolder.status.value.lastConnectedClient)
        LocalApiStateHolder.clear()
        val status = LocalApiStateHolder.status.value
        assertFalse(status.running)
        assertEquals("", status.bindAddr)
        assertNull(status.lastConnectedClient)
    }
}
