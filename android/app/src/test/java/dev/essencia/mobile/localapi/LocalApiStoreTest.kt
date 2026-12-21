package dev.essencia.mobile.localapi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure rules for the local API settings and access surface (ADR-0105
 * phase 2b): bind-mode formatting, port validation, token masking, and
 * the MCP endpoint URL — plus the default-OFF / read-only contract.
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
    fun mcpEndpointUrlUsesLoopbackAndLanPlaceholder() {
        assertEquals(
            "http://127.0.0.1:8765/mcp",
            LocalApiRules.mcpEndpointUrl("127.0.0.1", 8765),
        )
        val lan = LocalApiRules.mcpEndpointUrl(
            LocalApiRules.snippetHost(LocalApiBindMode.LAN),
            8765,
        )
        assertEquals(
            "http://${LocalApiRules.LAN_HOST_PLACEHOLDER}:8765/mcp",
            lan,
        )
    }

    @Test
    fun defaultsAreOffLoopbackAndReadOnly() {
        val settings = LocalApiSettings()
        // Default OFF: nothing listens until the user starts it.
        assertFalse(settings.enabled)
        assertEquals(LocalApiRules.DEFAULT_ENABLED, false)
        assertEquals(LocalApiBindMode.LOOPBACK, settings.bindMode)
        assertEquals(LocalApiRules.DEFAULT_PORT, settings.port)
        // ADR-0106 contract: all three mutable scopes default OFF, so
        // the persisted default is still the v1 read-only set.
        assertFalse(settings.writeEnabled)
        assertFalse(settings.updateEnabled)
        assertFalse(settings.deleteEnabled)
        assertTrue(
            LocalApiRules.isReadOnly(
                settings.writeEnabled,
                settings.updateEnabled,
                settings.deleteEnabled,
            ),
        )
    }

    @Test
    fun scopeNamesAndChipLabelsFollowTheCanonicalOrder() {
        assertEquals(
            listOf("READ"),
            LocalApiRules.scopeNames(false, false, false),
        )
        assertEquals(
            listOf("READ", "WRITE", "DELETE"),
            LocalApiRules.scopeNames(true, false, true),
        )
        assertEquals("READ-ONLY", LocalApiRules.scopeChipLabel(false, false, false))
        assertEquals("FULL ACCESS", LocalApiRules.scopeChipLabel(true, true, true))
        assertEquals("READ · WRITE", LocalApiRules.scopeChipLabel(true, false, false))
        assertEquals(
            "READ · UPDATE · DELETE",
            LocalApiRules.scopeChipLabel(false, true, true),
        )
    }

    @Test
    fun scopeSummaryNamesTheEnabledScopes() {
        assertTrue(
            LocalApiRules.scopeSummary(false, false, false).startsWith("Reads only."),
        )
        assertEquals(
            "Enabled: read, write.",
            LocalApiRules.scopeSummary(true, false, false),
        )
        assertEquals(
            "Enabled: read, write, update, delete.",
            LocalApiRules.scopeSummary(true, true, true),
        )
    }
}