package dev.essencia.mobile.localapi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
    fun tailscaleDetectionUsesTheCgnatRange() {
        assertTrue(LocalApiRules.isTailscaleIpv4("100.64.0.5"))
        assertTrue(LocalApiRules.isTailscaleIpv4("100.127.255.254"))
        assertFalse(LocalApiRules.isTailscaleIpv4("100.63.255.255"))
        assertFalse(LocalApiRules.isTailscaleIpv4("100.128.0.1"))
        assertFalse(LocalApiRules.isTailscaleIpv4("192.168.1.42"))
        assertFalse(LocalApiRules.isTailscaleIpv4("not-an-ip"))
    }

    @Test
    fun privateLanDetectionUsesRfc1918Ranges() {
        assertTrue(LocalApiRules.isPrivateLanIpv4("10.1.2.3"))
        assertTrue(LocalApiRules.isPrivateLanIpv4("172.16.0.1"))
        assertTrue(LocalApiRules.isPrivateLanIpv4("172.31.255.254"))
        assertTrue(LocalApiRules.isPrivateLanIpv4("192.168.1.42"))
        assertFalse(LocalApiRules.isPrivateLanIpv4("172.15.0.1"))
        assertFalse(LocalApiRules.isPrivateLanIpv4("172.32.0.1"))
        assertFalse(LocalApiRules.isPrivateLanIpv4("192.169.1.1"))
        assertFalse(LocalApiRules.isPrivateLanIpv4("198.51.100.8"))
    }

    @Test
    fun hostSelectionPrefersTailscaleThenLanThenPlaceholder() {
        assertEquals(
            "100.64.0.5",
            LocalApiRules.pickLanHost(
                listOf("192.168.1.42", "100.64.0.5", "0.0.0.0", "127.0.0.1"),
            ),
        )
        assertEquals(
            "192.168.1.42",
            LocalApiRules.pickLanHost(listOf("0.0.0.0", "192.168.1.42")),
        )
        assertEquals(
            LocalApiRules.LAN_HOST_PLACEHOLDER,
            LocalApiRules.pickLanHost(listOf("0.0.0.0", "127.0.0.1", "198.51.100.8")),
        )
        assertEquals(
            LocalApiRules.LAN_HOST_PLACEHOLDER,
            LocalApiRules.pickLanHost(emptyList()),
        )
    }

    @Test
    fun alternateHostShowsTheOtherNetworkFamily() {
        val both = listOf("100.64.0.5", "192.168.1.42")
        assertEquals("192.168.1.42", LocalApiRules.alternateLanHost(both, "100.64.0.5"))
        assertEquals("100.64.0.5", LocalApiRules.alternateLanHost(both, "192.168.1.42"))
        assertNull(LocalApiRules.alternateLanHost(listOf("192.168.1.42"), "192.168.1.42"))
    }

    @Test
    fun interfaceClassificationCoversCellularTunnelAndLan() {
        assertTrue(LocalApiRules.isCellularInterface("rmnet_data0"))
        assertTrue(LocalApiRules.isCellularInterface("rmnet_data1"))
        assertTrue(LocalApiRules.isCellularInterface("v4-rmnet0"))
        assertTrue(LocalApiRules.isCellularInterface("ccmni0"))
        assertTrue(LocalApiRules.isCellularInterface("pdp_rf0"))
        assertTrue(LocalApiRules.isCellularInterface("wwan0"))
        assertTrue(LocalApiRules.isCellularInterface("seth_lte0"))
        assertTrue(LocalApiRules.isCellularInterface("epdg0"))
        assertTrue(LocalApiRules.isCellularInterface("ims0"))
        assertTrue(LocalApiRules.isCellularInterface("RMNET_DATA1"))
        assertFalse(LocalApiRules.isCellularInterface("wlan0"))
        assertFalse(LocalApiRules.isCellularInterface("tun0"))
        assertFalse(LocalApiRules.isCellularInterface("eth0"))

        assertTrue(LocalApiRules.isTunnelInterface("tun0"))
        assertTrue(LocalApiRules.isTunnelInterface("tap0"))
        assertTrue(LocalApiRules.isTunnelInterface("wg0"))
        assertTrue(LocalApiRules.isTunnelInterface("tailscale0"))
        assertTrue(LocalApiRules.isTunnelInterface("TUN0"))
        assertFalse(LocalApiRules.isTunnelInterface("wlan0"))
        assertFalse(LocalApiRules.isTunnelInterface("rmnet_data0"))

        assertTrue(LocalApiRules.isLanInterface("wlan0"))
        assertTrue(LocalApiRules.isLanInterface("eth0"))
        assertTrue(LocalApiRules.isLanInterface("enp0s3"))
        assertTrue(LocalApiRules.isLanInterface("ap0"))
        assertTrue(LocalApiRules.isLanInterface("WLAN0"))
        assertFalse(LocalApiRules.isLanInterface("tun0"))
        assertFalse(LocalApiRules.isLanInterface("rmnet_data1"))
    }

    @Test
    fun cellularEntriesNeverWinHostSelection() {
        // Mixed: carrier interfaces — including carrier CGNAT on
        // rmnet_data1 — must lose to the Tailscale tunnel and Wi-Fi LAN.
        val mixed = listOf(
            LocalApiRules.DetectedIpv4("rmnet_data0", "10.44.0.2"),
            LocalApiRules.DetectedIpv4("rmnet_data1", "100.98.0.10"),
            LocalApiRules.DetectedIpv4("wlan0", "192.168.1.42"),
            LocalApiRules.DetectedIpv4("tun0", "100.64.0.5"),
        )
        assertEquals("100.64.0.5", LocalApiRules.pickLanHostFromEntries(mixed))
        assertEquals(
            "192.168.1.42",
            LocalApiRules.alternateLanHostFromEntries(mixed, "100.64.0.5"),
        )

        // Cellular-only: nothing usable remains, placeholder wins and
        // there is no alternate.
        val cellularOnly = listOf(
            LocalApiRules.DetectedIpv4("rmnet_data0", "10.44.0.2"),
            LocalApiRules.DetectedIpv4("rmnet_data1", "100.98.0.10"),
        )
        assertEquals(
            LocalApiRules.LAN_HOST_PLACEHOLDER,
            LocalApiRules.pickLanHostFromEntries(cellularOnly),
        )
        assertNull(
            LocalApiRules.alternateLanHostFromEntries(
                cellularOnly,
                LocalApiRules.LAN_HOST_PLACEHOLDER,
            ),
        )
    }

    @Test
    fun wifiWinsWithoutTailscaleAndTunnelWinsWithoutWifi() {
        val wifiPlusCellular = listOf(
            LocalApiRules.DetectedIpv4("wlan0", "192.168.1.42"),
            LocalApiRules.DetectedIpv4("rmnet_data1", "100.98.0.10"),
        )
        assertEquals("192.168.1.42", LocalApiRules.pickLanHostFromEntries(wifiPlusCellular))
        assertNull(
            LocalApiRules.alternateLanHostFromEntries(wifiPlusCellular, "192.168.1.42"),
        )

        val tunnelPlusCellular = listOf(
            LocalApiRules.DetectedIpv4("tun0", "100.64.0.5"),
            LocalApiRules.DetectedIpv4("rmnet_data0", "10.44.0.2"),
        )
        assertEquals("100.64.0.5", LocalApiRules.pickLanHostFromEntries(tunnelPlusCellular))
        // Carrier RFC-1918 on rmnet_data0 is never an alternate either.
        assertNull(
            LocalApiRules.alternateLanHostFromEntries(tunnelPlusCellular, "100.64.0.5"),
        )
    }

    @Test
    fun nonCellularFallbacksCoverUnlabeledInterfaces() {
        // Tailscale CGNAT on a plain interface still beats RFC-1918 on
        // any interface (priority 3 over 4).
        val cgnatOnPlain = listOf(
            LocalApiRules.DetectedIpv4("dummy0", "192.168.1.42"),
            LocalApiRules.DetectedIpv4("dummy1", "100.98.0.10"),
        )
        assertEquals("100.98.0.10", LocalApiRules.pickLanHostFromEntries(cgnatOnPlain))
        assertEquals(
            "192.168.1.42",
            LocalApiRules.alternateLanHostFromEntries(cgnatOnPlain, "100.98.0.10"),
        )

        // RFC-1918 alone on a plain interface is the last usable pick.
        assertEquals(
            "192.168.1.42",
            LocalApiRules.pickLanHostFromEntries(
                listOf(LocalApiRules.DetectedIpv4("dummy0", "192.168.1.42")),
            ),
        )
        assertEquals(
            LocalApiRules.LAN_HOST_PLACEHOLDER,
            LocalApiRules.pickLanHostFromEntries(emptyList()),
        )
    }

    @Test
    fun snippetHostFromEntriesMatchesTheStringContract() {
        assertEquals(
            "127.0.0.1",
            LocalApiRules.snippetHostFromEntries(LocalApiBindMode.LOOPBACK),
        )
        assertEquals(
            LocalApiRules.LAN_HOST_PLACEHOLDER,
            LocalApiRules.snippetHostFromEntries(LocalApiBindMode.LAN),
        )
        assertEquals(
            "100.64.0.5",
            LocalApiRules.snippetHostFromEntries(
                LocalApiBindMode.LAN,
                listOf(
                    LocalApiRules.DetectedIpv4("rmnet_data1", "100.98.0.10"),
                    LocalApiRules.DetectedIpv4("tun0", "100.64.0.5"),
                    LocalApiRules.DetectedIpv4("wlan0", "192.168.1.42"),
                ),
            ),
        )
        assertEquals(
            "192.168.1.42",
            LocalApiRules.snippetHostFromEntries(
                LocalApiBindMode.LAN,
                listOf(
                    LocalApiRules.DetectedIpv4("wlan0", "192.168.1.42"),
                    LocalApiRules.DetectedIpv4("rmnet_data0", "10.44.0.2"),
                ),
            ),
        )
    }

    @Test
    fun agentPromptIncludesEndpointScopeAndBridgingButNeverAToken() {
        val prompt = LocalApiRules.agentSetupPrompt(
            endpointUrl = "http://192.0.2.42:8765/mcp",
            port = 8765,
            scopesLabel = "READ-ONLY",
            isLan = true,
        )
        assertTrue(prompt.contains("http://192.0.2.42:8765/mcp"))
        assertTrue(prompt.contains("READ-ONLY"))
        assertTrue(prompt.contains("adb forward tcp:8765 tcp:8765"))
        assertTrue(prompt.contains("http://127.0.0.1:8765/mcp"))
        assertTrue(prompt.contains("HTTPS"))
        assertTrue(prompt.contains("token is not included"))
        assertFalse(prompt.contains("Bearer super-secret-token"))
        assertFalse(prompt.contains("super-secret-token"))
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
        // The server itself has no persisted on/off flag: nothing
        // listens until the user starts the foreground service.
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