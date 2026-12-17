package dev.essencia.mobile.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import dev.essencia.mobile.models.ModelDownloadException
import dev.essencia.mobile.models.ModelDownloader
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant

/** Self-update failures with secret-free, user-presentable messages. */
class UpdateException(message: String) : Exception(message)

// Single update line (maintainer call, 2026-12-15): there is no
// Stable/Latest channel split — the updater always considers the
// newest published release (prereleases included). One dev, one
// line of builds; full releases appear in the same list and win
// by publication time whenever they are newest.

/** One release asset (APK or checksum sidecar) from the GitHub API. */
data class ReleaseAsset(
    val name: String,
    val url: String,
    val sizeBytes: Long,
    val digestSha256: String? = null,
)

/** The fields of a GitHub release the updater needs. */
data class ReleaseInfo(
    val tagName: String,
    val publishedAtEpochMs: Long,
    val assets: List<ReleaseAsset>,
)

// ---------------------------------------------------------------------------
// Pure helpers (JVM-unit-tested; no Android types touched).
// ---------------------------------------------------------------------------

/** ISO-8601 `published_at` → epoch millis, or null when unparseable. */
internal fun publishedAtEpochMs(iso: String?): Long? {
    if (iso.isNullOrBlank()) return null
    return try {
        Instant.parse(iso).toEpochMilli()
    } catch (e: Exception) {
        null
    }
}

/**
 * Is [release] newer than the installed build? Publication time
 * is compared against the build timestamp baked in at compile
 * time (every cut — dogfood prerelease or full release — is
 * published after it was built), and the installed build itself
 * is excluded by digest identity (see [isSameAsInstalled]).
 */
internal fun isUpdateAvailable(
    release: ReleaseInfo,
    buildTimeMs: Long,
    installedDigest: String? = null,
): Boolean =
    !isSameAsInstalled(release, installedDigest) &&
        release.publishedAtEpochMs > buildTimeMs

/**
 * True when [installedDigest] is the SHA-256 of the release's own
 * APK asset — i.e. the installed build IS this release. Needed
 * because a release is always published after its build time, so
 * the published>built comparison alone loops forever offering the
 * installed build as an update (field-reported 2026-12-14).
 */
internal fun isSameAsInstalled(release: ReleaseInfo, installedDigest: String?): Boolean {
    if (installedDigest.isNullOrBlank()) return false
    val assetDigest = pickApkAsset(release.assets)?.digestSha256?.lowercase()
        ?: return false
    return assetDigest == installedDigest.lowercase()
}

/** arm64 APK asset preferred, else the first `.apk` asset. */
internal fun pickApkAsset(assets: List<ReleaseAsset>): ReleaseAsset? =
    assets.firstOrNull { it.name.endsWith(".apk") && it.name.contains("arm64") }
        ?: assets.firstOrNull { it.name.endsWith(".apk") }

/** The `.sha256` sidecar asset, when published alongside. */
internal fun pickChecksumAsset(assets: List<ReleaseAsset>): ReleaseAsset? =
    assets.firstOrNull { it.name.endsWith(".sha256") }

/**
 * Expected SHA-256 (lowercase hex) for [asset]: its API `digest`
 * when present, else the first token of the checksum sidecar text.
 * Null when neither exists — the updater refuses unverified installs.
 */
internal fun resolveSha256(asset: ReleaseAsset, checksumText: String?): String? {
    asset.digestSha256?.let { digest ->
        val hex = digest.removePrefix("sha256:").trim()
        if (Regex("""^[0-9a-fA-F]{64}$""").matches(hex)) return hex.lowercase()
    }
    if (checksumText.isNullOrBlank()) return null
    val token = checksumText.trim().split(Regex("""\s+""")).firstOrNull() ?: return null
    return token.takeIf { Regex("""^[0-9a-fA-F]{64}$""").matches(it) }?.lowercase()
}

/**
 * Secret-free, user-presentable wording for a PackageInstaller
 * status callback that is not success/confirmation-pending (see
 * [UpdateInstallReceiver]). Prefers the installer's own
 * `EXTRA_STATUS_MESSAGE`, falling back to the raw status code so a
 * failure is never surfaced as a blank message. Pure.
 */
internal fun describeInstallStatus(status: Int, statusMessage: String?): String =
    if (statusMessage.isNullOrBlank()) "Install failed (status $status)" else statusMessage

// ---------------------------------------------------------------------------
// Minimal GitHub-release JSON extraction. Deliberately field-scoped
// (no general JSON parser): tag/published_at are the first matches,
// assets are the brace-balanced objects of the "assets" array.
// ---------------------------------------------------------------------------

private fun firstStringField(json: String, field: String): String? =
    Regex(""""$field"\s*:\s*"([^"]+)"""").find(json)?.groupValues?.get(1)

private fun parseAssetObject(obj: String): ReleaseAsset? {
    val name = firstStringField(obj, "name") ?: return null
    val url = firstStringField(obj, "browser_download_url") ?: return null
    val size = Regex(""""size"\s*:\s*(\d+)""").find(obj)
        ?.groupValues?.get(1)?.toLongOrNull() ?: 0L
    val digest = Regex(""""digest"\s*:\s*"sha256:([0-9a-fA-F]{64})"""")
        .find(obj)?.groupValues?.get(1)
    return ReleaseAsset(name, url, size, digest)
}

/** Brace-balanced top-level JSON objects in [json], string-aware. */
internal fun topLevelObjects(json: String): List<String> {
    val objects = mutableListOf<String>()
    var i = 0
    while (i < json.length) {
        val open = json.indexOf('{', i)
        if (open < 0) break
        var depth = 0
        var end = -1
        var inString = false
        var escaped = false
        var j = open
        while (j < json.length) {
            val c = json[j]
            if (inString) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') inString = false
            } else {
                when (c) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            end = j
                            break
                        }
                    }
                }
            }
            j++
        }
        if (end < 0) break
        objects.add(json.substring(open, end + 1))
        i = end + 1
    }
    return objects
}

/**
 * Newest release by `published_at` in a list response. GitHub's
 * list order is NOT chronological in practice (field-reported
 * 2026-12-14: the newest cut came back last) — never trust
 * position; take the max publication time. Releases with no
 * installable APK asset are filtered out first: a notes-only or
 * tarball-only cut is still the newest publication and would
 * otherwise hijack the slot, then fail at download time with
 * "no APK asset" (field-reported 2026-12-15).
 */
internal fun parseNewestRelease(json: String): ReleaseInfo? =
    newestRelease(
        topLevelObjects(json)
            .mapNotNull { parseReleaseObject(it) }
            .filter { pickApkAsset(it.assets) != null },
    )

/** Newest candidate by publication time, ignoring nulls. Used to
 *  merge per-page winners in [AppUpdater.fetchRelease]. */
internal fun newestRelease(candidates: List<ReleaseInfo?>): ReleaseInfo? =
    candidates.filterNotNull().maxByOrNull { it.publishedAtEpochMs }

internal fun parseReleaseObject(json: String): ReleaseInfo? {
    val tag = firstStringField(json, "tag_name") ?: return null
    val publishedMs = publishedAtEpochMs(firstStringField(json, "published_at")) ?: 0L
    val assets = mutableListOf<ReleaseAsset>()
    val assetsStart = Regex(""""assets"\s*:\s*\[""").find(json)?.range?.last ?: -1
    if (assetsStart >= 0) {
        var i = assetsStart + 1
        while (i < json.length) {
            val open = json.indexOf('{', i)
            if (open < 0) break
            // The array ends at the first ']' outside an asset object.
            val closeBracket = json.indexOf(']', i)
            if (closeBracket in 0 until open) break
            var depth = 0
            var end = -1
            var inString = false
            var escaped = false
            var j = open
            while (j < json.length) {
                val c = json[j]
                if (inString) {
                    if (escaped) escaped = false
                    else if (c == '\\') escaped = true
                    else if (c == '"') inString = false
                } else {
                    when (c) {
                        '"' -> inString = true
                        '{' -> depth++
                        '}' -> {
                            depth--
                            if (depth == 0) {
                                end = j
                                break
                            }
                        }
                    }
                }
                j++
            }
            if (end < 0) break
            parseAssetObject(json.substring(open, end + 1))?.let { assets.add(it) }
            i = end + 1
        }
    }
    return ReleaseInfo(tag, publishedMs, assets)
}

/**
 * Cache filename for the update APK, scoped to the verified release
 * SHA-256. Two consecutive cuts (or a re-offered release after a
 * failed install) land on different names, so a stale download of a
 * superseded version can never shadow or corrupt the current one.
 */
internal fun updateApkFileName(sha: String): String =
    "essencia-update-${sha.take(12)}.apk"

/**
 * True when a file in the update cache belongs to a superseded
 * download: anything other than the current scoped APK or its own
 * `.part` resume sibling is stale and safe to delete.
 */
internal fun isStaleUpdateCacheFile(name: String, fileName: String): Boolean =
    name != fileName && name != "$fileName.part"

// ---------------------------------------------------------------------------
// Android-facing fetch / download / install (ADR-0092).
// ---------------------------------------------------------------------------

object AppUpdater {
    private const val REPO = "jinxojin/essencia"
    private const val RELEASES_URL = "https://api.github.com/repos/$REPO/releases?per_page=100"

    private fun httpGet(url: String, okError: String): String {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 30_000
            readTimeout = 120_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Essencia-Android")
            setRequestProperty("Accept", "application/vnd.github+json")
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw UpdateException("$okError (HTTP $code)")
            return connection.inputStream.readBytes().toString(Charsets.UTF_8)
        } catch (e: UpdateException) {
            throw e
        } catch (e: Exception) {
            throw UpdateException("network failed: ${e.message ?: "offline"}")
        } finally {
            connection.disconnect()
        }
    }

    /** The newest published release overall (max published_at over
     *  the whole list, order untrusted; prereleases included). */
    fun fetchRelease(): ReleaseInfo =
        fetchNewestRelease()
            ?: throw UpdateException("latest release has no usable metadata")

    /**
     * Pages the release list (100/page, up to 3 pages) and merges
     * per-page winners by publication time. Pagination is
     * load-bearing, not polish (field-reported 2026-12-14): the
     * REST list order is scrambled — neither chronological nor
     * id-sorted — so the newest release can land past the first
     * page (it sat at position 23 of 33 while the OLD code read
     * only per_page=20, making the newest cut invisible in-app).
     */
    private fun fetchNewestRelease(): ReleaseInfo? {
        var best: ReleaseInfo? = null
        for (page in 1..3) {
            val json = httpGet("$RELEASES_URL&page=$page", "release list unavailable")
            best = newestRelease(listOf(best, parseNewestRelease(json)))
            if (topLevelObjects(json).size < 100) break
        }
        return best
    }

    /**
     * Downloads the release APK to the cache dir through the
     * hardened model downloader (size + SHA-256 verified, atomic).
     * Refuses to proceed without a verifiable checksum.
     */
    fun downloadApk(
        context: Context,
        release: ReleaseInfo,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): File {
        val asset = pickApkAsset(release.assets)
            ?: throw UpdateException("release ${release.tagName} has no APK asset")
        var sha = asset.digestSha256?.let { resolveSha256(asset, null) }
        if (sha == null) {
            val sidecar = pickChecksumAsset(release.assets)
                ?: throw UpdateException("no checksum published for ${asset.name}")
            val text = httpGet(sidecar.url, "checksum download failed")
            sha = resolveSha256(asset, text)
                ?: throw UpdateException("checksum for ${asset.name} is malformed")
        }
        val updateDir = File(context.cacheDir, "update").apply { mkdirs() }
        val fileName = updateApkFileName(sha)
        // Clear superseded downloads from earlier releases. The
        // current download's own .part survives so a Range resume
        // continues where the last attempt stopped.
        updateDir.listFiles()?.forEach { existing ->
            if (isStaleUpdateCacheFile(existing.name, fileName)) {
                runCatching { existing.delete() }
            }
        }
        val dest = File(updateDir, fileName)
        return try {
            ModelDownloader.download(asset.url, dest, sha, asset.sizeBytes, onProgress = onProgress)
        } catch (e: ModelDownloadException) {
            throw UpdateException(e.message ?: "download failed")
        }
    }

    /** True when the user granted the install-packages access. */
    fun canRequestInstalls(context: Context): Boolean =
        context.packageManager.canRequestPackageInstalls()

    /**
     * SHA-256 of the installed base APK (streamed; ~1s for a full
     * build). Compared against the release asset digest so the
     * updater can recognize "this release is already
     * installed" instead of offering it forever.
     */
    fun installedApkSha256(context: Context): String? {
        val source = context.applicationInfo.sourceDir ?: return null
        val file = File(source)
        if (!file.isFile) return null
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
    }

    /**
     * Hands [apk] to PackageInstaller as a full-install session.
     * Status callbacks land in [UpdateInstallReceiver]; the system
     * install dialog still requires the user's tap.
     */
    fun installApk(context: Context, apk: File) {
        if (!apk.isFile || apk.length() == 0L) {
            throw UpdateException("downloaded APK is missing or empty")
        }
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(context.packageName)
        val sessionId = try {
            installer.createSession(params)
        } catch (e: Exception) {
            throw UpdateException(
                "could not start install session: ${describeInstallError(e)}",
            )
        }
        val session = try {
            installer.openSession(sessionId)
        } catch (e: Exception) {
            throw UpdateException("could not open install session: ${describeInstallError(e)}")
        }
        var committed = false
        try {
            session.openWrite("essencia-update.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { input -> input.copyTo(out) }
                session.fsync(out)
            }
            val callback = Intent(context, UpdateInstallReceiver::class.java)
            // MUST be mutable: PackageInstaller fills in EXTRA_STATUS
            // etc. on the callback intent at commit/status time —
            // FLAG_IMMUTABLE makes commit() throw IllegalStateException
            // ("status receiver should come from a mutable PendingIntent",
            // field-reported 2026-12-14; this was also the original
            // updater crash before failures were caught).
            // Request code = sessionId: a fresh PendingIntent per
            // session (distinct identity, current extras) instead of
            // one shared code-0 intent whose stale status can be
            // redelivered — field-reported flaky/missing confirm
            // dialogs (2026-12-14).
            val pending = PendingIntent.getBroadcast(
                context,
                sessionId,
                callback,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            session.commit(pending.intentSender)
            committed = true
        } catch (e: Exception) {
            if (!committed) {
                try {
                    session.abandon()
                } catch (_: Exception) {
                    // Best-effort cleanup; the honest error below matters.
                }
            }
            throw UpdateException("install session failed: ${describeInstallError(e)}")
        } finally {
            try {
                session.close()
            } catch (_: Exception) {
                // Closing an already-committed/failed session must not crash.
            }
            if (committed) {
                // The APK bytes are staged in the install session, so
                // the cache copy is dead weight once committed —
                // delete it instead of leaving ~30-70MB behind until
                // the next download overwrites it. On failure the
                // file stays so the UI can retry the install.
                try {
                    apk.delete()
                } catch (_: Exception) {
                    // Best-effort; a leftover cache file is harmless.
                }
            }
        }
    }

    /** Secret-free, user-presentable install failure wording. */
    private fun describeInstallError(e: Exception): String = when (e) {
        is SecurityException ->
            "install permission missing — grant “Allow installs” above, then retry"
        else -> e.message ?: "unknown error"
    }
}
