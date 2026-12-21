package dev.essencia.mobile.localapi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure rules for the local API settings and access surface (ADR-0105
 * phase 2b): bind-mode formatting, port validation, token masking, and
 * the MCP endpoint snippet — plus the default-OFF / read-only contract.
 * The Keystore encryption itself is the shared, already-tested
 * VaultCipher; the store only wires it to a dedicated alias.
 */
class LocalApiStoreTest {

    @Test
    fun bindModesFormatToTheRightHosts() {
        assertEquals("127.0.0.1", LocalApiRules.bindHost(LocalApiBindMode.LOOPBACK))
        assertEquals("0.0.0.0", LocalApiRules.bindHost(LocalApiBindMode.LAN))
        assertEquals("127.0.0.1:8765", LocalApiRules.bindAddress(LocalApiBindMode.LOOPBACK, 8765))
        assertEquals("0.0.0.0:9000", LocalApiRules.bindAddress(LocalApiBindMode.LAN, 9000))
    }

    @Test
    fun snippetHostUsesLoopbackAndPlaceholder() {
        assertEquals("127.0.0.1", LocalApiRules.snippetHost(LocalApiBindMode.LOOPBACK))
        assertEquals(
            LocalApiRules.LAN_HOST_PLACEHOLDER,
            LocalApiRules.snippetHost(LocalApiBindMode.LAN),
        )
    }

    @Test
    fun portValidationBoundsAndDefault() {
        assertEquals(8765, LocalApiRules.DEFAULT_PORT)
        assertTrue(LocalApiRules.isValidPort(LocalApiRules.DEFAULT_PORT))
        assertTrue(LocalApiRules.isValidPort(LocalApiRules.MIN_PORT))
        assertTrue(LocalApiRules.isValidPort(LocalApiRules.MAX_PORT))
        assertFalse(LocalApiRules.isValidPort(LocalApiRules.MIN_PORT - 1))
        assertFalse(LocalApiRules.isValidPort(LocalApiRules.MAX_PORT + 1))
        assertFalse(LocalApiRules.isValidPort(0))
        assertFalse(LocalApiRules.isValidPort(-1))
    }

    @Test
    fun tokenMaskingHidesEverythingButTheLastFour() {
        val token = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val masked = LocalApiRules.maskToken(token)
        assertFalse(masked.contains("0123456789abc"))
        assertTrue(masked.endsWith("cdef"))
        assertTrue(masked.contains("•"))
        // Short tokens never expose their (tiny) content either.
        assertEquals("••••", LocalApiRules.maskToken("ab"))
    }

    @Test
    fun mcpSnippetCarriesEndpointAndBearerPlaceholder() {
        val snippet = LocalApiRules.mcpSnippet("127.0.0.1", 8765)
        assertTrue(snippet.contains("http://127.0.0.1:8765/mcp"))
        assertTrue(snippet.contains("Authorization"))
        assertTrue(snippet.contains("Bearer <token>"))
        // The snippet never embeds a real secret.
        assertFalse(snippet.contains("0123456789abcdef"))
        val lan = LocalApiRules.mcpSnippet(
            LocalApiRules.snippetHost(LocalApiBindMode.LAN),
            8765,
        )
        assertTrue(lan.contains(LocalApiRules.LAN_HOST_PLACEHOLDER))
    }

    @Test
    fun defaultsAreOffLoopbackAndReadOnly() {
        val settings = LocalApiSettings()
        // Default OFF: nothing listens until the user starts it.
        assertFalse(settings.enabled)
        assertEquals(LocalApiRules.DEFAULT_ENABLED, false)
        assertEquals(LocalApiBindMode.LOOPBACK, settings.bindMode)
        assertEquals(LocalApiRules.DEFAULT_PORT, settings.port)
        // v1 contract: strictly read-only, no write toggle exists.
        assertTrue(LocalApiRules.READ_ONLY)
    }
}