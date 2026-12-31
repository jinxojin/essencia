package dev.essencia.mobile.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CustomEndpointConfigTest {

    @Test
    fun normalizesTrailingSlashesAndChatCompletionsPath() {
        val withSlash = CustomEndpointConfig(
            baseUrl = "  https://api.openai.com/v1///  ",
            modelId = "gpt-4o-mini",
        )
        assertEquals("https://api.openai.com/v1", withSlash.normalizedBaseUrl())
        assertEquals(
            "https://api.openai.com/v1/chat/completions",
            withSlash.chatCompletionsUrl(),
        )

        val withFullPath = CustomEndpointConfig(
            baseUrl = "https://openrouter.ai/api/v1/chat/completions/",
            modelId = "openai/gpt-4o-mini",
        )
        assertEquals("https://openrouter.ai/api/v1", withFullPath.normalizedBaseUrl())
        assertEquals(
            "https://openrouter.ai/api/v1/chat/completions",
            withFullPath.chatCompletionsUrl(),
        )
    }

    @Test
    fun allowsHttpsAndPrivateNetworkHttp() {
        val https = CustomEndpointConfig("https://example.com/v1", "model-a")
        assertNull(https.validate())
        assertTrue(https.isConfigured)
        assertFalse(https.isLocalhost())
        assertFalse(https.isPrivateNetworkHost())

        val localhost = CustomEndpointConfig("http://localhost:11434/v1", "qwen3:8b")
        assertNull(localhost.validate())
        assertTrue(localhost.isConfigured)
        assertTrue(localhost.isLocalhost())
        assertTrue(localhost.isPrivateNetworkHost())

        val loopback = CustomEndpointConfig("http://127.0.0.1:8080/v1", "local-model")
        assertNull(loopback.validate())
        assertTrue(loopback.isConfigured)
        assertTrue(loopback.isLocalhost())

        // Private LAN/Tailscale hosts may use plain http (2026-12-27 slice).
        val lanHttp = CustomEndpointConfig("http://192.168.1.5:11434/v1", "qwen3:8b")
        assertNull(lanHttp.validateUrl())
        assertTrue(lanHttp.isConfigured)
        assertTrue(lanHttp.isPrivateNetworkHost())
        assertFalse(lanHttp.isLocalhost())

        val tailscaleHttp = CustomEndpointConfig("http://100.101.102.103:11434/v1", "qwen3:8b")
        assertNull(tailscaleHttp.validateUrl())
        assertTrue(tailscaleHttp.isPrivateNetworkHost())

        val mdnsHttp = CustomEndpointConfig("http://nas.local:11434/v1", "qwen3:8b")
        assertNull(mdnsHttp.validateUrl())
        assertTrue(mdnsHttp.isPrivateNetworkHost())

        // Public http stays rejected, with a cause + next action error.
        val remoteHttp = CustomEndpointConfig("http://example.com/v1", "model-a")
        assertNotNull(remoteHttp.validateUrl())
        assertFalse(remoteHttp.isConfigured)
        assertTrue(
            "error must name https:// and the private-host allowance",
            remoteHttp.validateUrl()!!.contains("https://"),
        )
    }

    @Test
    fun privateHostRangesMatchRfc1918AndCgnat() {
        fun isPrivate(host: String): Boolean =
            CustomEndpointConfig("http://$host/v1", "m").isPrivateNetworkHost()
        assertTrue(isPrivate("10.1.2.3"))            // 10/8
        assertFalse(isPrivate("11.0.0.1"))
        assertTrue(isPrivate("172.16.0.1"))          // 172.16/12
        assertTrue(isPrivate("172.31.255.255"))
        assertFalse(isPrivate("172.15.0.1"))
        assertFalse(isPrivate("172.32.0.1"))
        assertTrue(isPrivate("192.168.44.1"))        // 192.168/16
        assertFalse(isPrivate("192.169.1.1"))
        assertTrue(isPrivate("100.64.0.1"))          // 100.64/10 CGNAT/Tailscale
        assertTrue(isPrivate("100.127.255.255"))
        assertFalse(isPrivate("100.63.0.1"))
        assertFalse(isPrivate("100.128.0.1"))
        assertTrue(isPrivate("127.0.0.1"))           // loopback
        assertTrue(isPrivate("nas.local"))           // mDNS .local
        assertFalse(isPrivate("example.com"))
        assertFalse(isPrivate("notlocal"))           // ".local" must be a suffix
        assertFalse(isPrivate("10.1.2"))             // not four octets
        assertFalse(isPrivate("256.1.1.1"))          // octet out of range
    }

    @Test
    fun validateUrlMatrixByHostClass() {
        fun urlError(url: String): String? =
            CustomEndpointConfig(url, "m").validateUrl()

        // Loopback may use plain http.
        assertNull(urlError("http://localhost:11434/v1"))
        assertNull(urlError("http://127.0.0.1:11434/v1"))
        assertNull(urlError("http://127.5.0.1:11434/v1"))
        assertNull(urlError("http://[::1]:11434/v1"))

        // RFC1918 LAN ranges may use plain http.
        assertNull(urlError("http://10.1.2.3:11434/v1"))        // 10/8
        assertNull(urlError("http://172.16.0.1:11434/v1"))      // 172.16/12
        assertNull(urlError("http://172.31.255.255:11434/v1"))
        assertNull(urlError("http://192.168.1.5:11434/v1"))     // 192.168/16

        // CGNAT/Tailscale range may use plain http.
        assertNull(urlError("http://100.64.0.1:11434/v1"))      // 100.64/10
        assertNull(urlError("http://100.127.255.255:11434/v1"))

        // Public hosts need https; plain http is rejected.
        assertNull(urlError("https://example.com/v1"))
        assertNull(urlError("https://8.8.8.8/v1"))
        assertNotNull(urlError("http://example.com/v1"))
        assertNotNull(urlError("http://8.8.8.8/v1"))
        assertNotNull(urlError("http://172.32.0.1/v1"))         // outside 172.16/12
        assertNotNull(urlError("http://100.128.0.1/v1"))        // outside 100.64/10
    }

    @Test
    fun validateUrlRejectsUserInfoQueryAndFragment() {
        fun urlError(url: String): String? =
            CustomEndpointConfig(url, "m").validateUrl()

        // Rejected on public https and on private http alike.
        assertNotNull(urlError("https://user:secret@example.com/v1"))
        assertNotNull(urlError("https://user@example.com/v1"))
        assertNotNull(urlError("http://user@192.168.1.5:11434/v1"))
        assertNotNull(urlError("https://example.com/v1?api-version=1"))
        assertNotNull(urlError("http://localhost:11434/v1?debug=1"))
        assertNotNull(urlError("https://example.com/v1#section"))
        assertNotNull(urlError("http://100.64.0.1:11434/v1#section"))

        // The error names the fix, and the config stays unusable.
        val withQuery = CustomEndpointConfig("https://example.com/v1?x=1", "m")
        assertTrue(withQuery.validateUrl()!!.contains("Remove"))
        assertFalse(withQuery.isConfigured)
    }

    @Test
    fun requiresUrlAndModelId() {
        assertNotNull(CustomEndpointConfig("", "m").validate())
        assertNotNull(CustomEndpointConfig("https://example.com/v1", "   ").validate())
        assertFalse(CustomEndpointConfig("https://example.com/v1", "").isConfigured)
    }

    @Test
    fun hostLabelOmitsDefaultPortsAndKeepsCustomPorts() {
        assertEquals(
            "api.openai.com",
            CustomEndpointConfig("https://api.openai.com/v1", "gpt-4o-mini").hostLabel(),
        )
        assertEquals(
            "api.openai.com",
            CustomEndpointConfig("https://api.openai.com:443/v1", "gpt-4o-mini").hostLabel(),
        )
        assertEquals(
            "localhost:11434",
            CustomEndpointConfig("http://localhost:11434/v1", "qwen3:8b").hostLabel(),
        )
        assertEquals(
            "llm.internal:8443",
            CustomEndpointConfig("https://llm.internal:8443/v1", "model").hostLabel(),
        )
    }
}
