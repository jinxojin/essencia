package dev.essencia.mobile.models

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.CancellationException

/** Download failures with secret-free, user-presentable messages. */
class ModelDownloadException(message: String) : Exception(message)

/**
 * Production URL gate for downloads: HTTPS only, non-blank host, and
 * no userinfo (the `https://trusted-host@evil.example` spoofing trick
 * parses to host = evil.example). Supply-chain hardening slice 2.
 */
fun requireHttpsUrl(url: String, isRedirect: Boolean) {
    val uri = try {
        URI(url)
    } catch (e: Exception) {
        throw ModelDownloadException("malformed download URL")
    }
    if (!uri.scheme.equals("https", ignoreCase = true)) {
        throw ModelDownloadException("download URL must use HTTPS")
    }
    if (uri.host.isNullOrBlank()) {
        throw ModelDownloadException("download URL has no host")
    }
    if (uri.rawUserInfo != null) {
        throw ModelDownloadException("download URL must not carry userinfo")
    }
}

/**
 * Streaming model download with integrity verification (ADR-0008 §3):
 * bytes land in `<dest>.part`, SHA-256 + size are verified, then the
 * file is atomically renamed into place. A cancelled or corrupt
 * download never leaves a partial file at the destination.
 */
object ModelDownloader {

    fun download(
        url: String,
        dest: File,
        expectedSha256: String,
        expectedSizeBytes: Long,
        isCancelled: () -> Boolean = { false },
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        urlValidator: (url: String, isRedirect: Boolean) -> Unit = ::requireHttpsUrl,
    ): File {
        dest.parentFile?.mkdirs()
        val tmp = File(dest.parentFile, dest.name + ".part")
        // Resume: a previous .part (same expected size) is continued
        // with a Range request instead of starting over (X0D4N
        // reference pattern); the digest is seeded with its bytes.
        var resumeFrom = if (tmp.isFile) tmp.length() else 0L
        if (expectedSizeBytes > 0 && resumeFrom > expectedSizeBytes) {
            tmp.delete()
            resumeFrom = 0L
        }
        // Supply-chain hardening slice 2: redirects are followed
        // manually so EVERY hop passes [urlValidator] before the next
        // request is made (instanceFollowRedirects would skip that).
        urlValidator(url, false)
        var currentUrl = url
        var connection: HttpURLConnection? = null
        try {
            var hops = 0
            while (true) {
                val candidate = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 30_000
                    readTimeout = 120_000
                    instanceFollowRedirects = false
                    setRequestProperty("User-Agent", "Essencia-Android")
                    // The resume Range header is carried across
                    // redirects so a resumed download keeps its offset.
                    if (resumeFrom > 0) {
                        setRequestProperty("Range", "bytes=$resumeFrom-")
                    }
                }
                val code = candidate.responseCode
                if (code !in REDIRECT_CODES) {
                    connection = candidate
                    break
                }
                candidate.disconnect()
                if (hops >= MAX_REDIRECT_HOPS) {
                    throw ModelDownloadException("download failed (too many redirects)")
                }
                val location = candidate.getHeaderField("Location")
                    ?: throw ModelDownloadException("download failed (redirect without Location)")
                val nextUrl = URI(currentUrl).resolve(location).toString()
                urlValidator(nextUrl, true)
                currentUrl = nextUrl
                hops++
            }
            val conn = connection ?: throw ModelDownloadException("download failed (no connection)")
            val code = conn.responseCode
            if (code !in 200..299) {
                throw ModelDownloadException("download failed (HTTP $code)")
            }
            val append = resumeAppend(resumeFrom, code)
            if (!append) {
                tmp.delete()
                resumeFrom = 0L
            } else if (!contentRangeMatches(
                    conn.getHeaderField("Content-Range"),
                    resumeFrom,
                    expectedSizeBytes,
                )
            ) {
                // A 206 whose Content-Range does not start at the
                // `.part` length would splice the wrong bytes onto
                // it; discard both, the retry starts from zero. A
                // missing header keeps the pre-existing behaviour
                // (the final size + SHA-256 check still gates).
                throw ModelDownloadException(
                    "download failed (unexpected Content-Range on resume)",
                )
            }
            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = resumeFrom
            if (append) {
                tmp.inputStream().use { existing ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        val read = existing.read(buffer)
                        if (read < 0) break
                        digest.update(buffer, 0, read)
                    }
                }
                onProgress(downloaded, expectedSizeBytes)
            }
            conn.inputStream.use { input ->
                FileOutputStream(tmp, append).use { output ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        if (isCancelled()) {
                            throw CancellationException("download cancelled")
                        }
                        val read = input.read(buffer)
                        if (read < 0) break
                        // Streaming cap: abort as soon as the stream
                        // passes the catalog size instead of filling
                        // storage and only failing the size check at
                        // EOF. The oversize chunk is never written;
                        // ModelDownloadException discards the `.part`.
                        if (expectedSizeBytes > 0 &&
                            downloaded + read > expectedSizeBytes
                        ) {
                            throw ModelDownloadException(
                                "download size mismatch (expected " +
                                    "$expectedSizeBytes, got ${downloaded + read})",
                            )
                        }
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        downloaded += read
                        onProgress(downloaded, expectedSizeBytes)
                    }
                }
            }
            val actualSha = digest.digest().toHex()
            when {
                expectedSizeBytes > 0 && downloaded != expectedSizeBytes ->
                    throw ModelDownloadException(
                        "download size mismatch (expected $expectedSizeBytes, got $downloaded)",
                    )
                !actualSha.equals(expectedSha256, ignoreCase = true) ->
                    throw ModelDownloadException("checksum mismatch. Download discarded")
            }
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
            return dest
        } catch (e: CancellationException) {
            tmp.delete()
            throw e
        } catch (e: ModelDownloadException) {
            tmp.delete()
            throw e
        } catch (e: IOException) {
            // Transient network failure (dropped connection, premature
            // EOF): keep the `.part` so the next attempt resumes with a
            // Range request instead of restarting from zero.
            throw ModelDownloadException("download failed: ${e.message ?: "network error"}")
        } catch (e: Exception) {
            tmp.delete()
            throw ModelDownloadException("download failed: ${e.message ?: "network error"}")
        } finally {
            connection?.disconnect()
        }
    }

    private const val MAX_REDIRECT_HOPS = 5
    private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

    /** Verifies an already-downloaded file against catalog size+SHA-256. */
    fun verifyFile(file: File, expectedSha256: String, expectedSizeBytes: Long): Boolean {
        if (!file.isFile || file.length() != expectedSizeBytes) return false
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toHex().equals(expectedSha256, ignoreCase = true)
    }

    /** Lowercase hex SHA-256 of [bytes] (unit-testable pure helper). */
    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toHex()
}

internal fun ByteArray.toHex(): String =
    joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }

/** True when the response continues an existing `.part` (HTTP 206). */
internal fun resumeAppend(partLength: Long, httpStatus: Int): Boolean =
    partLength > 0 && httpStatus == 206

/**
 * True when a resume response's `Content-Range` header
 * (`bytes <start>-<end>/<total>`, total may be `*`) continues at
 * exactly [resumeFrom] and, when both are known, its total equals
 * [expectedSizeBytes]. A missing header passes: some servers omit
 * it on 206, and the final size + SHA-256 check still gates the
 * result. A present but malformed or mismatched header fails.
 */
internal fun contentRangeMatches(
    header: String?,
    resumeFrom: Long,
    expectedSizeBytes: Long,
): Boolean {
    if (header == null) return true
    val match = CONTENT_RANGE_REGEX.matchEntire(header.trim()) ?: return false
    val start = match.groupValues[1].toLongOrNull() ?: return false
    val end = match.groupValues[2].toLongOrNull() ?: return false
    if (start != resumeFrom || end < start) return false
    val total = match.groupValues[3]
    if (total == "*") return true
    val totalBytes = total.toLongOrNull() ?: return false
    if (end >= totalBytes) return false
    return expectedSizeBytes <= 0 || totalBytes == expectedSizeBytes
}

private val CONTENT_RANGE_REGEX = Regex("""bytes (\d+)-(\d+)/(\d+|\*)""")
