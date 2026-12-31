package dev.essencia.mobile.home

import dev.essencia.mobile.models.CustomEndpointConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import uniffi.essencia_mobile.ExternalLlmDriver
import uniffi.essencia_mobile.InferenceFfiException

/** Transport response abstraction for [CustomEndpointDriver] so JVM unit
 *  tests can inject a fake without making network calls. */
internal interface EndpointHttpResponse : Closeable {
    val statusCode: Int
    val contentType: String?
    val bodyStream: InputStream
    fun disconnect()
}

internal interface EndpointHttpTransport {
    fun postJson(
        url: String,
        body: String,
        headers: Map<String, String>,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        onOpen: (disconnect: () -> Unit) -> Unit,
    ): EndpointHttpResponse
}

internal class HttpUrlConnectionEndpointTransport : EndpointHttpTransport {
    override fun postJson(
        url: String,
        body: String,
        headers: Map<String, String>,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        onOpen: (disconnect: () -> Unit) -> Unit,
    ): EndpointHttpResponse {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            // Never follow a redirect: it could resend the capture and
            // the Authorization header to a different host. A 3xx reply
            // surfaces as an explicit error in the driver instead.
            instanceFollowRedirects = false
            doOutput = true
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            headers.forEach { (key, value) -> setRequestProperty(key, value) }
        }
        onOpen { runCatching { conn.disconnect() } }
        conn.outputStream.use { out ->
            out.write(body.toByteArray(Charsets.UTF_8))
            out.flush()
        }
        val code = conn.responseCode
        val stream = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?: ByteArray(0).inputStream()
        return object : EndpointHttpResponse {
            override val statusCode: Int = code
            override val contentType: String? = conn.contentType
            override val bodyStream: InputStream = stream
            override fun disconnect() {
                runCatching { conn.disconnect() }
            }
            override fun close() {
                runCatching { stream.close() }
                runCatching { conn.disconnect() }
            }
        }
    }
}

private const val ENDPOINT_RESPONSE_TOO_LARGE_MESSAGE =
    "Endpoint response is too large. Check the endpoint, then try again."

/** Counts bytes read from [delegate] and fails past [maxBytes], so an
 *  endless or oversized SSE body cannot grow memory without bound. */
private class BoundedInputStream(
    private val delegate: InputStream,
    private val maxBytes: Long,
) : InputStream() {
    private var totalBytes = 0L

    override fun read(): Int {
        val byte = delegate.read()
        if (byte >= 0) count(1)
        return byte
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val read = delegate.read(buffer, offset, length)
        if (read > 0) count(read)
        return read
    }

    override fun close() {
        delegate.close()
    }

    private fun count(read: Int) {
        totalBytes += read
        if (totalBytes > maxBytes) {
            throw InferenceFfiException.Failure(ENDPOINT_RESPONSE_TOO_LARGE_MESSAGE)
        }
    }
}

/**
 * Opt-in OpenAI-compatible Chat Completions driver implementing UniFFI's
 * [ExternalLlmDriver] so every prompt stage runs through Essencia's existing
 * `pipeline.rs`/`extraction.rs` with zero Rust changes.
 *
 * Security invariants:
 * - The API key is sent only in the `Authorization: Bearer` header and never
 *   logged or included in thrown error messages.
 * - Cleartext `http://` is rejected by [CustomEndpointConfig.validate] for
 *   public hosts; loopback, RFC1918 LAN, CGNAT/Tailscale, and `.local`
 *   hosts may use it (private LAN/Tailscale slice, 2026-12-27).
 * - Redirects are never followed, success/SSE reads stop at 2 MiB, and
 *   error-body reads stop at 64 KiB before API-key scrubbing.
 */
internal class CustomEndpointDriver(
    private val config: CustomEndpointConfig,
    private val apiKey: String,
    private val httpTransport: EndpointHttpTransport = HttpUrlConnectionEndpointTransport(),
) : ExternalLlmDriver {

    private val captureCancelled = AtomicBoolean(false)
    private val activeDisconnect = AtomicReference<(() -> Unit)?>(null)

    fun requestCaptureCancel() {
        captureCancelled.set(true)
        activeDisconnect.getAndSet(null)?.invoke()
    }

    fun clearCaptureCancel() {
        captureCancelled.set(false)
    }

    override fun generate(
        systemPrompt: String,
        userText: String,
        imagePath: String?,
        maxTokens: UInt,
        temperature: Float,
        enableReasoning: Boolean,
    ): String {
        val validationError = config.validate()
        if (validationError != null) {
            throw InferenceFfiException.Failure(validationError)
        }
        if (captureCancelled.get()) {
            throw InferenceFfiException.Failure(CANCELLED_MESSAGE)
        }
        val payload = buildRequestBody(
            systemPrompt = systemPrompt,
            userText = userText,
            imagePath = imagePath,
            maxTokens = maxTokens.toInt().coerceAtLeast(1),
            temperature = temperature,
            stream = false,
        )
        val headers = buildHeaders()
        val response = try {
            httpTransport.postJson(
                url = config.chatCompletionsUrl(),
                body = payload,
                headers = headers,
                connectTimeoutMs = CONNECT_TIMEOUT_MS,
                readTimeoutMs = READ_TIMEOUT_MS,
                onOpen = { disconnect ->
                    activeDisconnect.set(disconnect)
                    if (captureCancelled.get()) {
                        disconnect()
                    }
                },
            )
        } catch (e: Exception) {
            activeDisconnect.set(null)
            if (captureCancelled.get()) {
                throw InferenceFfiException.Failure(CANCELLED_MESSAGE)
            }
            throw InferenceFfiException.Failure(sanitizeError(e))
        }
        return response.use { res ->
            try {
                val rawBody = if (res.statusCode in 200..299) {
                    readBoundedText(res.bodyStream, MAX_RESPONSE_BYTES, failOnOverflow = true)
                } else {
                    readBoundedText(res.bodyStream, MAX_ERROR_BODY_BYTES, failOnOverflow = false)
                }
                if (captureCancelled.get()) {
                    throw InferenceFfiException.Failure(CANCELLED_MESSAGE)
                }
                if (res.statusCode !in 200..299) {
                    throw InferenceFfiException.Failure(extractHttpError(res.statusCode, rawBody))
                }
                extractMessageContent(rawBody)
            } catch (e: InferenceFfiException.Failure) {
                throw e
            } catch (e: Exception) {
                if (captureCancelled.get()) {
                    throw InferenceFfiException.Failure(CANCELLED_MESSAGE)
                }
                throw InferenceFfiException.Failure(sanitizeError(e))
            } finally {
                activeDisconnect.set(null)
            }
        }
    }

    /** Ask Vault streaming turn over SSE (`text/event-stream`), falling back
     *  to a single non-SSE JSON response if the server ignores `stream=true`. */
    fun generateStream(
        systemPrompt: String,
        userText: String,
        maxTokens: Int,
        temperature: Float,
        cancelFlag: () -> Boolean,
        onToken: (String) -> Boolean,
    ): String {
        val validationError = config.validate()
        if (validationError != null) {
            throw InferenceFfiException.Failure(validationError)
        }
        if (cancelFlag()) return ""
        val payload = buildRequestBody(
            systemPrompt = systemPrompt,
            userText = userText,
            imagePath = null,
            maxTokens = maxTokens.coerceAtLeast(1),
            temperature = temperature,
            stream = true,
        )
        val headers = buildHeaders(acceptSse = true)
        val response = try {
            httpTransport.postJson(
                url = config.chatCompletionsUrl(),
                body = payload,
                headers = headers,
                connectTimeoutMs = CONNECT_TIMEOUT_MS,
                readTimeoutMs = READ_TIMEOUT_MS,
                onOpen = { disconnect ->
                    activeDisconnect.set(disconnect)
                    if (cancelFlag()) disconnect()
                },
            )
        } catch (e: Exception) {
            activeDisconnect.set(null)
            if (cancelFlag()) return ""
            throw InferenceFfiException.Failure(sanitizeError(e))
        }
        return response.use { res ->
            try {
                if (res.statusCode !in 200..299) {
                    val errorBody = readBoundedText(
                        res.bodyStream,
                        MAX_ERROR_BODY_BYTES,
                        failOnOverflow = false,
                    )
                    throw InferenceFfiException.Failure(extractHttpError(res.statusCode, errorBody))
                }
                val isSse = res.contentType?.contains("text/event-stream", ignoreCase = true) == true
                val accumulated = StringBuilder()
                val boundedStream = BoundedInputStream(res.bodyStream, MAX_RESPONSE_BYTES.toLong())
                val reader = BufferedReader(InputStreamReader(boundedStream, Charsets.UTF_8))
                if (isSse) {
                    readSseStream(reader, res, accumulated, cancelFlag, onToken)
                } else {
                    val body = reader.readText()
                    if (body.lineSequence().any { it.trimStart().startsWith("data:") }) {
                        readSseStream(
                            BufferedReader(body.reader()),
                            res,
                            accumulated,
                            cancelFlag,
                            onToken,
                        )
                    } else {
                        val content = extractMessageContent(body)
                        if (content.isNotEmpty() && !cancelFlag()) {
                            accumulated.append(content)
                            onToken(content)
                        }
                    }
                }
                accumulated.toString()
            } catch (e: InferenceFfiException.Failure) {
                throw e
            } catch (e: Exception) {
                if (cancelFlag()) return ""
                throw InferenceFfiException.Failure(sanitizeError(e))
            } finally {
                activeDisconnect.set(null)
            }
        }
    }

    /** Minimal non-streaming health probe for Settings and Onboarding. */
    fun probe(): LiteRtProbeResult {
        val validationError = config.validate()
        if (validationError != null) {
            return LiteRtProbeResult.Failure(validationError)
        }
        val startMs = System.currentTimeMillis()
        return try {
            generate(
                systemPrompt = "",
                userText = PROBE_PROMPT,
                imagePath = null,
                maxTokens = PROBE_MAX_TOKENS.toUInt(),
                temperature = 0.0f,
                enableReasoning = false,
            )
            val elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            LiteRtProbeResult.Success(
                backendLabel = "Endpoint (${config.hostLabel()})",
                elapsedMs = elapsedMs,
                tokenCount = 1,
                firstTokenMs = elapsedMs,
                decodeTokPerSec = null,
                supportsVision = config.supportsVision,
            )
        } catch (e: InferenceFfiException.Failure) {
            LiteRtProbeResult.Failure(e.message?.takeIf { it.isNotBlank() } ?: "connection failed")
        } catch (e: Throwable) {
            LiteRtProbeResult.Failure(sanitizeError(e))
        }
    }

    override fun release() {
        // No resident local model RAM to release.
    }

    private fun readSseStream(
        reader: BufferedReader,
        res: EndpointHttpResponse,
        accumulated: StringBuilder,
        cancelFlag: () -> Boolean,
        onToken: (String) -> Boolean,
    ) {
        while (true) {
            if (cancelFlag()) {
                res.disconnect()
                break
            }
            val line = reader.readLine() ?: break
            val trimmed = line.trim()
            if (!trimmed.startsWith("data:")) continue
            val data = trimmed.removePrefix("data:").trim()
            if (data.isEmpty()) continue
            if (data == "[DONE]") break
            val delta = extractStreamDelta(data)
            if (!delta.isNullOrEmpty()) {
                accumulated.append(delta)
                if (!onToken(delta)) {
                    res.disconnect()
                    break
                }
            }
        }
    }

    internal fun buildRequestBody(
        systemPrompt: String,
        userText: String,
        imagePath: String?,
        maxTokens: Int,
        temperature: Float,
        stream: Boolean,
    ): String {
        val messages = JSONArray()
        if (systemPrompt.isNotBlank()) {
            messages.put(
                JSONObject()
                    .put("role", "system")
                    .put("content", systemPrompt),
            )
        }
        val imageFile = if (imagePath != null && config.supportsVision) {
            File(imagePath).takeIf { it.isFile }
        } else {
            null
        }
        val userContent: Any = if (imageFile != null) {
            val mime = mimeTypeForImage(imageFile.name)
            val b64 = Base64.getEncoder().encodeToString(imageFile.readBytes())
            JSONArray()
                .put(
                    JSONObject()
                        .put("type", "text")
                        .put("text", userText),
                )
                .put(
                    JSONObject()
                        .put("type", "image_url")
                        .put(
                            "image_url",
                            JSONObject().put("url", "data:$mime;base64,$b64"),
                        ),
                )
        } else {
            userText
        }
        messages.put(
            JSONObject()
                .put("role", "user")
                .put("content", userContent),
        )
        return JSONObject()
            .put("model", config.modelId.trim())
            .put("messages", messages)
            .put("max_tokens", maxTokens)
            .put("temperature", temperature.toDouble())
            .put("stream", stream)
            .toString()
    }

    private fun buildHeaders(acceptSse: Boolean = false): Map<String, String> = buildMap {
        put("Content-Type", "application/json")
        if (acceptSse) {
            put("Accept", "text/event-stream")
        }
        val key = apiKey.trim()
        if (key.isNotEmpty()) {
            put("Authorization", "Bearer $key")
        }
    }

    private fun extractMessageContent(rawBody: String): String {
        val root = JSONObject(rawBody)
        val choices = root.optJSONArray("choices")
            ?: throw InferenceFfiException.Failure("Invalid response: missing choices.")
        if (choices.length() == 0) {
            throw InferenceFfiException.Failure("Invalid response: empty choices.")
        }
        val message = choices.optJSONObject(0)?.optJSONObject("message")
            ?: throw InferenceFfiException.Failure("Invalid response: missing message.")
        val rawContent = message.opt("content") ?: return ""
        return when (rawContent) {
            is String -> rawContent
            is JSONArray -> buildString {
                for (i in 0 until rawContent.length()) {
                    val part = rawContent.optJSONObject(i) ?: continue
                    if (part.optString("type") == "text") {
                        append(part.optString("text"))
                    }
                }
            }
            JSONObject.NULL -> ""
            else -> rawContent.toString()
        }
    }

    private fun extractStreamDelta(dataJson: String): String? {
        val root = runCatching { JSONObject(dataJson) }.getOrNull() ?: return null
        val choices = root.optJSONArray("choices") ?: return null
        if (choices.length() == 0) return null
        val delta = choices.optJSONObject(0)?.optJSONObject("delta") ?: return null
        val content = delta.opt("content")
        return if (content is String && content.isNotEmpty()) content else null
    }

    /** Reads at most [maxBytes] of UTF-8 text. Success bodies fail past
     *  the cap; error bodies truncate, so scrubbing stays bounded and
     *  the HTTP status still surfaces. */
    private fun readBoundedText(
        stream: InputStream,
        maxBytes: Int,
        failOnOverflow: Boolean,
    ): String {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(READ_CHUNK_BYTES)
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            val remaining = maxBytes - output.size()
            if (read > remaining) {
                if (failOnOverflow) {
                    throw InferenceFfiException.Failure(ENDPOINT_RESPONSE_TOO_LARGE_MESSAGE)
                }
                if (remaining > 0) output.write(buffer, 0, remaining)
                break
            }
            output.write(buffer, 0, read)
        }
        return String(output.toByteArray(), Charsets.UTF_8)
    }

    private fun extractHttpError(statusCode: Int, rawBody: String): String {
        if (statusCode in 300..399) {
            return "HTTP $statusCode: Essencia does not follow redirects. " +
                "Check the endpoint URL, then try again."
        }
        val apiMessage = runCatching {
            val root = JSONObject(rawBody)
            root.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
                ?: root.optString("message").takeIf { it.isNotBlank() }
        }.getOrNull()
        val scrubbed = apiMessage?.let(::scrubSecret)
        return if (!scrubbed.isNullOrBlank()) {
            "HTTP $statusCode: $scrubbed"
        } else {
            "HTTP $statusCode"
        }
    }

    private fun sanitizeError(error: Throwable): String {
        val message = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
        return scrubSecret(message)
    }

    private fun scrubSecret(text: String): String {
        val key = apiKey.trim()
        return if (key.isNotEmpty() && text.contains(key)) {
            text.replace(key, "[redacted]")
        } else {
            text
        }
    }

    private fun mimeTypeForImage(fileName: String): String {
        val lower = fileName.lowercase(Locale.ROOT)
        return when {
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".webp") -> "image/webp"
            else -> "image/jpeg"
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 15_000
        const val READ_TIMEOUT_MS = 90_000
        const val PROBE_PROMPT = "Reply with OK."
        const val PROBE_MAX_TOKENS = 16
        const val CANCELLED_MESSAGE = "capture processing cancelled"
        const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024
        const val MAX_ERROR_BODY_BYTES = 64 * 1024
        const val READ_CHUNK_BYTES = 8 * 1024
    }
}
