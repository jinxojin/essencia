package dev.essencia.mobile.home

import dev.essencia.mobile.models.CustomEndpointConfig
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import uniffi.essencia_mobile.InferenceFfiException

class CustomEndpointDriverTest {

    private class FakeTransport(
        private val responder: (url: String, body: String, headers: Map<String, String>) -> EndpointHttpResponse,
    ) : EndpointHttpTransport {
        var lastUrl: String? = null
        var lastBody: String? = null
        var lastHeaders: Map<String, String> = emptyMap()
        var disconnected: Boolean = false

        override fun postJson(
            url: String,
            body: String,
            headers: Map<String, String>,
            connectTimeoutMs: Int,
            readTimeoutMs: Int,
            onOpen: (disconnect: () -> Unit) -> Unit,
        ): EndpointHttpResponse {
            lastUrl = url
            lastBody = body
            lastHeaders = headers
            onOpen { disconnected = true }
            return responder(url, body, headers)
        }
    }

    private fun jsonResponse(
        status: Int,
        body: String,
        contentType: String = "application/json",
    ): EndpointHttpResponse = object : EndpointHttpResponse {
        override val statusCode: Int = status
        override val contentType: String = contentType
        override val bodyStream: InputStream = ByteArrayInputStream(body.toByteArray(Charsets.UTF_8))
        override fun disconnect() = Unit
        override fun close() = Unit
    }

    @Test
    fun textOnlyRequestSendsExpectedJsonAndOmitsBearerWhenBlank() {
        val transport = FakeTransport { _, _, _ ->
            jsonResponse(
                200,
                """{"choices":[{"message":{"content":"hello world"}}]}""",
            )
        }
        val driver = CustomEndpointDriver(
            config = CustomEndpointConfig("http://localhost:11434/v1", "qwen3:8b", supportsVision = true),
            apiKey = "",
            httpTransport = transport,
        )

        val reply = driver.generate(
            systemPrompt = "You are concise.",
            userText = "Summarize this.",
            imagePath = null,
            maxTokens = 256u,
            temperature = 0.2f,
            enableReasoning = false,
        )

        assertEquals("hello world", reply)
        assertEquals("http://localhost:11434/v1/chat/completions", transport.lastUrl)
        assertNull(transport.lastHeaders["Authorization"])
        val req = JSONObject(transport.lastBody!!)
        assertEquals("qwen3:8b", req.getString("model"))
        assertEquals(256, req.getInt("max_tokens"))
        assertFalse(req.getBoolean("stream"))
        val messages = req.getJSONArray("messages")
        assertEquals(2, messages.length())
        assertEquals("system", messages.getJSONObject(0).getString("role"))
        assertEquals("Summarize this.", messages.getJSONObject(1).getString("content"))
    }

    @Test
    fun visionRequestIncludesBase64WhenEnabledAndOmitsWhenDisabled() {
        val tmpImage = File.createTempFile("essencia-vision-", ".png")
        try {
            tmpImage.writeBytes(byteArrayOf(1, 2, 3, 4))
            val transport = FakeTransport { _, _, _ ->
                jsonResponse(200, """{"choices":[{"message":{"content":"ok"}}]}""")
            }

            val visionDriver = CustomEndpointDriver(
                config = CustomEndpointConfig("https://api.openai.com/v1", "gpt-4o-mini", supportsVision = true),
                apiKey = "sk-test-123",
                httpTransport = transport,
            )
            visionDriver.generate("", "Read image", tmpImage.absolutePath, 64u, 0.1f, false)
            assertEquals("Bearer sk-test-123", transport.lastHeaders["Authorization"])
            val visionContent = JSONObject(transport.lastBody!!)
                .getJSONArray("messages")
                .getJSONObject(0)
                .getJSONArray("content")
            assertTrue(visionContent is JSONArray)
            assertEquals("image_url", visionContent.getJSONObject(1).getString("type"))
            assertTrue(
                visionContent.getJSONObject(1)
                    .getJSONObject("image_url")
                    .getString("url")
                    .startsWith("data:image/png;base64,"),
            )

            val textOnlyDriver = CustomEndpointDriver(
                config = CustomEndpointConfig("https://api.openai.com/v1", "gpt-4o-mini", supportsVision = false),
                apiKey = "sk-test-123",
                httpTransport = transport,
            )
            textOnlyDriver.generate("", "Read image", tmpImage.absolutePath, 64u, 0.1f, false)
            val textOnlyContent = JSONObject(transport.lastBody!!)
                .getJSONArray("messages")
                .getJSONObject(0)
                .getString("content")
            assertEquals("Read image", textOnlyContent)
        } finally {
            tmpImage.delete()
        }
    }

    @Test
    fun streamParsesSseChunksAndStopsOnCancel() {
        val sse = buildString {
            appendLine("""data: {"choices":[{"delta":{"content":"Hel"}}]}""")
            appendLine()
            appendLine("""data: {"choices":[{"delta":{"content":"lo"}}]}""")
            appendLine()
            appendLine("data: [DONE]")
        }
        val transport = FakeTransport { _, _, _ ->
            jsonResponse(200, sse, contentType = "text/event-stream; charset=utf-8")
        }
        val driver = CustomEndpointDriver(
            config = CustomEndpointConfig("https://api.openai.com/v1", "gpt-4o-mini"),
            apiKey = "sk-secret",
            httpTransport = transport,
        )

        val chunks = mutableListOf<String>()
        val full = driver.generateStream(
            systemPrompt = "",
            userText = "Hi",
            maxTokens = 64,
            temperature = 0.2f,
            cancelFlag = { false },
            onToken = { piece ->
                chunks += piece
                true
            },
        )
        assertEquals("Hello", full)
        assertEquals(listOf("Hel", "lo"), chunks)

        val stoppedChunks = mutableListOf<String>()
        val partial = driver.generateStream(
            systemPrompt = "",
            userText = "Hi",
            maxTokens = 64,
            temperature = 0.2f,
            cancelFlag = { false },
            onToken = { piece ->
                stoppedChunks += piece
                false
            },
        )
        assertEquals("Hel", partial)
        assertEquals(listOf("Hel"), stoppedChunks)
    }

    @Test
    fun streamFallsBackToSingleJsonBody() {
        val transport = FakeTransport { _, _, _ ->
            jsonResponse(200, """{"choices":[{"message":{"content":"single reply"}}]}""")
        }
        val driver = CustomEndpointDriver(
            config = CustomEndpointConfig("https://example.com/v1", "m"),
            apiKey = "",
            httpTransport = transport,
        )
        val chunks = mutableListOf<String>()
        val out = driver.generateStream("", "Hi", 32, 0.1f, { false }) {
            chunks += it
            true
        }
        assertEquals("single reply", out)
        assertEquals(listOf("single reply"), chunks)
    }

    @Test
    fun httpErrorExtractsMessageAndRedactsApiKey() {
        val secret = "sk-super-secret-value"
        val transport = FakeTransport { _, _, _ ->
            jsonResponse(401, """{"error":{"message":"Invalid key $secret"}}""")
        }
        val driver = CustomEndpointDriver(
            config = CustomEndpointConfig("https://api.openai.com/v1", "gpt-4o-mini"),
            apiKey = secret,
            httpTransport = transport,
        )
        try {
            driver.generate("", "Hi", null, 16u, 0.0f, false)
            fail("expected failure")
        } catch (e: InferenceFfiException.Failure) {
            assertTrue(e.message.contains("HTTP 401"))
            assertFalse(e.message.contains(secret))
            assertTrue(e.message.contains("[redacted]"))
        }
    }

    @Test
    fun requestCaptureCancelAbortsBeforeHttpCall() {
        var called = false
        val transport = FakeTransport { _, _, _ ->
            called = true
            jsonResponse(200, """{"choices":[{"message":{"content":"ok"}}]}""")
        }
        val driver = CustomEndpointDriver(
            config = CustomEndpointConfig("https://api.openai.com/v1", "gpt-4o-mini"),
            apiKey = "",
            httpTransport = transport,
        )
        driver.requestCaptureCancel()
        try {
            driver.generate("", "Hi", null, 16u, 0.0f, false)
            fail("expected cancellation")
        } catch (e: InferenceFfiException.Failure) {
            assertTrue(e.message.contains("cancelled"))
        }
        assertFalse(called)
    }

    @Test
    fun redirectStatusIsAnExplicitError() {
        val driver = CustomEndpointDriver(
            config = CustomEndpointConfig("https://api.openai.com/v1", "gpt-4o-mini"),
            apiKey = "sk-test",
            httpTransport = FakeTransport { _, _, _ ->
                jsonResponse(302, """{"error":{"message":"moved"}}""")
            },
        )
        try {
            driver.generate("", "Hi", null, 16u, 0.0f, false)
            fail("expected redirect failure")
        } catch (e: InferenceFfiException.Failure) {
            assertTrue(e.message.contains("HTTP 302"))
            assertTrue(e.message.contains("does not follow redirects"))
        }
    }

    @Test
    fun oversizedResponseBodyFails() {
        val driver = CustomEndpointDriver(
            config = CustomEndpointConfig("https://api.openai.com/v1", "gpt-4o-mini"),
            apiKey = "sk-test",
            httpTransport = FakeTransport { _, _, _ ->
                jsonResponse(200, "a".repeat(2 * 1024 * 1024 + 1))
            },
        )
        try {
            driver.generate("", "Hi", null, 16u, 0.0f, false)
            fail("expected oversized failure")
        } catch (e: InferenceFfiException.Failure) {
            assertTrue(e.message.contains("too large"))
        }
    }

    @Test
    fun oversizedSseStreamFails() {
        val sse = "data: {\"choices\":[{\"delta\":{\"content\":\"" +
            "a".repeat(2 * 1024 * 1024) + "\"}}]}\n"
        val driver = CustomEndpointDriver(
            config = CustomEndpointConfig("https://api.openai.com/v1", "gpt-4o-mini"),
            apiKey = "sk-test",
            httpTransport = FakeTransport { _, _, _ ->
                jsonResponse(200, sse, contentType = "text/event-stream; charset=utf-8")
            },
        )
        try {
            driver.generateStream("", "Hi", 64, 0.2f, { false }) { true }
            fail("expected oversized failure")
        } catch (e: InferenceFfiException.Failure) {
            assertTrue(e.message.contains("too large"))
        }
    }

    @Test
    fun oversizedErrorBodyIsBoundedBeforeScrubbing() {
        val secret = "sk-secret-123"
        val driver = CustomEndpointDriver(
            config = CustomEndpointConfig("https://api.openai.com/v1", "gpt-4o-mini"),
            apiKey = secret,
            httpTransport = FakeTransport { _, _, _ ->
                jsonResponse(500, "a".repeat(128 * 1024) + secret)
            },
        )
        try {
            driver.generate("", "Hi", null, 16u, 0.0f, false)
            fail("expected failure")
        } catch (e: InferenceFfiException.Failure) {
            // UniFFI wraps the payload: message is "text=<text>".
            assertEquals("HTTP 500", e.text)
            assertFalse(e.message.contains(secret))
        }
    }

    @Test
    fun probeReportsSuccessAndFailure() {
        val okDriver = CustomEndpointDriver(
            config = CustomEndpointConfig("https://api.openai.com/v1", "gpt-4o-mini"),
            apiKey = "sk-ok",
            httpTransport = FakeTransport { _, _, _ ->
                jsonResponse(200, """{"choices":[{"message":{"content":"OK"}}]}""")
            },
        )
        val ok = okDriver.probe()
        assertTrue(ok is LiteRtProbeResult.Success)
        assertEquals("Endpoint (api.openai.com)", (ok as LiteRtProbeResult.Success).backendLabel)

        val failDriver = CustomEndpointDriver(
            config = CustomEndpointConfig("https://api.openai.com/v1", "gpt-4o-mini"),
            apiKey = "sk-bad",
            httpTransport = FakeTransport { _, _, _ ->
                jsonResponse(503, """{"error":{"message":"overloaded"}}""")
            },
        )
        val failed = failDriver.probe()
        assertTrue(failed is LiteRtProbeResult.Failure)
        assertTrue((failed as LiteRtProbeResult.Failure).message.contains("HTTP 503"))
    }
}
