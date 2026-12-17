package dev.essencia.mobile.models

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files

/**
 * Streaming-downloader interruption behaviour (ADR-0008 §3): a
 * mid-stream network failure keeps `<dest>.part` so the next attempt
 * resumes with a Range request, while a cancelled or corrupt download
 * still cleans it up. Pure JVM — a loopback ServerSocket plays the
 * flaky server, no external network.
 */
class ModelDownloaderTest {

    private val payload = ByteArray(1024) { (it % 251).toByte() }
    private val payloadSha = ModelDownloader.sha256Hex(payload)

    private fun newTempDir(): File = Files.createTempDirectory("essencia-download").toFile()

    private fun readRequestHead(socket: Socket): String {
        // Consume the request before closing: an unread receive buffer
        // makes Linux send RST, which can discard our partial body.
        val input = socket.getInputStream()
        val seen = StringBuilder()
        while (seen.length < 4096) {
            val b = input.read()
            if (b < 0) break
            seen.append(b.toChar())
            if (seen.endsWith("\r\n\r\n")) break
        }
        return seen.toString()
    }

    /** Streams one valid chunk, then hangs up mid-response: chunked
     *  framing means the client's next `read()` fails with an
     *  IOException instead of silently reporting EOF as completion. */
    private fun serveTruncated(socket: Socket, sentBytes: Int) {
        readRequestHead(socket)
        val out = socket.getOutputStream()
        out.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"
            .toByteArray(Charsets.US_ASCII))
        out.write(Integer.toHexString(sentBytes).toByteArray(Charsets.US_ASCII))
        out.write("\r\n".toByteArray(Charsets.US_ASCII))
        out.write(payload, 0, sentBytes)
        out.write("\r\n".toByteArray(Charsets.US_ASCII))
        out.flush()
        socket.close() // no terminating 0-length chunk: the next read fails
    }

    /** Continues a retained `.part` from [from] (HTTP 206), else full 200. */
    private fun serveResume(socket: Socket, from: Int) {
        val request = readRequestHead(socket)
        val out = socket.getOutputStream()
        if (request.contains("Range: bytes=$from-")) {
            val rest = payload.size - from
            out.write("HTTP/1.1 206 Partial Content\r\nContent-Length: $rest\r\n\r\n"
                .toByteArray(Charsets.US_ASCII))
            out.write(payload, from, rest)
        } else {
            out.write("HTTP/1.1 200 OK\r\nContent-Length: ${payload.size}\r\n\r\n"
                .toByteArray(Charsets.US_ASCII))
            out.write(payload)
        }
        out.flush()
        socket.close()
    }

    /** Runs [handle] with an accepted-connection source on loopback. */
    private fun startServer(
        handle: (ServerSocket) -> Unit,
    ): Pair<ServerSocket, Thread> {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val worker = Thread {
            try {
                handle(server)
            } catch (e: Exception) {
                // The client decides the assertions; a hung-up peer is fine.
            } finally {
                runCatching { server.close() }
            }
        }
        worker.isDaemon = true
        worker.start()
        return server to worker
    }

    @Test
    fun midStreamFailureKeepsPartForResume() {
        val dir = newTempDir()
        val dest = File(dir, "model.gguf")
        val part = File(dir, "model.gguf.part")
        val (server, worker) = startServer { socketServer ->
            serveTruncated(socketServer.accept(), sentBytes = 64)
        }
        val url = "http://127.0.0.1:${server.localPort}/model.gguf"
        try {
            val failure = assertThrows(ModelDownloadException::class.java) {
                ModelDownloader.download(url, dest, payloadSha, payload.size.toLong())
            }
            assertTrue(
                "message must stay user-presentable, was: ${failure.message}",
                failure.message!!.startsWith("download failed: "),
            )
            assertFalse("a partial file must never land at the destination", dest.exists())
            assertTrue("the .part must survive a network failure for resume", part.isFile)
            assertEquals(64L, part.length())
            assertArrayEquals(payload.copyOfRange(0, 64), part.readBytes())
        } finally {
            runCatching { server.close() }
            worker.join(5_000)
            dir.deleteRecursively()
        }
    }

    @Test
    fun retainedPartResumesWithRangeRequest() {
        val dir = newTempDir()
        val dest = File(dir, "model.gguf")
        val part = File(dir, "model.gguf.part")
        val (server, worker) = startServer { socketServer ->
            serveTruncated(socketServer.accept(), sentBytes = 64)
            serveResume(socketServer.accept(), from = 64)
        }
        val url = "http://127.0.0.1:${server.localPort}/model.gguf"
        try {
            assertThrows(ModelDownloadException::class.java) {
                ModelDownloader.download(url, dest, payloadSha, payload.size.toLong())
            }
            assertTrue(part.isFile)
            val result = ModelDownloader.download(url, dest, payloadSha, payload.size.toLong())
            assertEquals(dest, result)
            assertArrayEquals(payload, result.readBytes())
            assertFalse("a completed download leaves no .part behind", part.exists())
            assertTrue(ModelDownloader.verifyFile(result, payloadSha, payload.size.toLong()))
        } finally {
            runCatching { server.close() }
            worker.join(5_000)
            dir.deleteRecursively()
        }
    }

    @Test
    fun cancellationStillDiscardsPart() {
        val dir = newTempDir()
        val dest = File(dir, "model.gguf")
        val part = File(dir, "model.gguf.part")
        val (server, worker) = startServer { socketServer ->
            serveTruncated(socketServer.accept(), sentBytes = 64)
        }
        val url = "http://127.0.0.1:${server.localPort}/model.gguf"
        try {
            assertThrows(java.util.concurrent.CancellationException::class.java) {
                ModelDownloader.download(url, dest, payloadSha, payload.size.toLong(), isCancelled = { true })
            }
            assertFalse("a cancelled download must not leave a .part", part.exists())
            assertFalse(dest.exists())
        } finally {
            runCatching { server.close() }
            worker.join(5_000)
            dir.deleteRecursively()
        }
    }

    @Test
    fun checksumMismatchDiscardsPart() {
        val dir = newTempDir()
        val dest = File(dir, "model.gguf")
        val part = File(dir, "model.gguf.part")
        val (server, worker) = startServer { socketServer ->
            val socket = socketServer.accept()
            readRequestHead(socket)
            val out = socket.getOutputStream()
            out.write("HTTP/1.1 200 OK\r\nContent-Length: ${payload.size}\r\n\r\n"
                .toByteArray(Charsets.US_ASCII))
            out.write(payload)
            out.flush()
            socket.close()
        }
        val url = "http://127.0.0.1:${server.localPort}/model.gguf"
        try {
            val failure = assertThrows(ModelDownloadException::class.java) {
                ModelDownloader.download(url, dest, "0".repeat(64), payload.size.toLong())
            }
            assertTrue(failure.message!!.startsWith("checksum mismatch"))
            assertFalse("a corrupt download must not land at the destination", dest.exists())
            assertFalse("a corrupt download must not leave a .part", part.exists())
        } finally {
            runCatching { server.close() }
            worker.join(5_000)
            dir.deleteRecursively()
        }
    }

    @Test
    fun transientDropPreservesPartAndNextCallResumesViaRange() {
        val dir = newTempDir()
        val dest = File(dir, "model.gguf")
        val part = File(dir, "model.gguf.part")
        val resumeRequest =
            java.util.concurrent.atomic.AtomicReference<String?>(null)
        val (server, worker) = startServer { socketServer ->
            serveTruncated(socketServer.accept(), sentBytes = 64)
            val socket = socketServer.accept()
            resumeRequest.set(readRequestHead(socket))
            val out = socket.getOutputStream()
            val rest = payload.size - 64
            out.write("HTTP/1.1 206 Partial Content\r\nContent-Length: $rest\r\n\r\n"
                .toByteArray(Charsets.US_ASCII))
            out.write(payload, 64, rest)
            out.flush()
            socket.close()
        }
        val url = "http://127.0.0.1:${server.localPort}/model.gguf"
        try {
            assertThrows(ModelDownloadException::class.java) {
                ModelDownloader.download(url, dest, payloadSha, payload.size.toLong())
            }
            assertTrue("the .part must survive a transient drop", part.isFile)
            assertEquals(64L, part.length())
            val result = ModelDownloader.download(url, dest, payloadSha, payload.size.toLong())
            assertTrue(
                "second attempt must send Range: bytes=64-, was: ${resumeRequest.get()}",
                resumeRequest.get()?.contains("Range: bytes=64-") == true,
            )
            assertEquals(dest, result)
            assertArrayEquals(payload, result.readBytes())
            assertFalse("a completed download leaves no .part behind", part.exists())
        } finally {
            runCatching { server.close() }
            worker.join(5_000)
            dir.deleteRecursively()
        }
    }

    @Test
    fun permanentHttpErrorDeletesPart() {
        val dir = newTempDir()
        val dest = File(dir, "model.gguf")
        val part = File(dir, "model.gguf.part")
        part.writeBytes(ByteArray(64))
        val (server, worker) = startServer { socketServer ->
            val socket = socketServer.accept()
            readRequestHead(socket)
            val out = socket.getOutputStream()
            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n"
                .toByteArray(Charsets.US_ASCII))
            out.flush()
            socket.close()
        }
        val url = "http://127.0.0.1:${server.localPort}/model.gguf"
        try {
            val failure = assertThrows(ModelDownloadException::class.java) {
                ModelDownloader.download(url, dest, payloadSha, payload.size.toLong())
            }
            assertTrue(failure.message!!.startsWith("download failed (HTTP 404)"))
            assertFalse("a permanent HTTP error must discard the stale .part", part.exists())
            assertFalse(dest.exists())
        } finally {
            runCatching { server.close() }
            worker.join(5_000)
            dir.deleteRecursively()
        }
    }
}
