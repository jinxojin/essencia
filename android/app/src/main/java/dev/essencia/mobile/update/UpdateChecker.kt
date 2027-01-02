package dev.essencia.mobile.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import dev.essencia.mobile.models.ModelDownloadException
import dev.essencia.mobile.models.ModelDownloader
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject

/** Self-update failures with secret-free, user-presentable messages. */
class UpdateException(message: String) : Exception(message)

/** The only repository this updater trusts for releases and assets. */
internal const val REPO = "jinxojin/essencia"

/**
 * Hosts a release-asset download may redirect to (GitHub's asset
 * CDNs). Only accepted as redirect targets, never as the initial
 * browser_download_url. Supply-chain hardening slice 2.
 */
internal val ALLOWED_UPDATE_REDIRECT_HOSTS = setOf(
    "release-assets.githubusercontent.com",
    "objects.githubusercontent.com",
)

private const val MAX_REDIRECT_HOPS = 5
private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
/** Release-list JSON cap (4 MiB); the list is never near this. */
private const val MAX_JSON_BYTES = 4 * 1024 * 1024
/** Checksum sidecar cap (4 KiB); a sha256 text is ~90 bytes. */
private const val MAX_SIDECAR_BYTES = 4 * 1024

/** Strict HTTPS parse shared by the update URL validators. */
private fun strictHttpsUri(rawUrl: String, what: String): URI {
    val uri = try {
        URI(rawUrl)
    } catch (e: Exception) {
        throw UpdateException("$what is malformed")
    }
    if (!uri.scheme.equals("https", ignoreCase = true)) {
        throw UpdateException("$what must be HTTPS")
    }
    if (uri.rawUserInfo != null) {
        throw UpdateException("$what must not carry userinfo")
    }
    if (uri.port != -1) {
        throw UpdateException("$what must not specify a port")
    }
    if ((uri.path ?: "").split('/').any { it == ".." }) {
        throw UpdateException("$what path traversal refused")
    }
    return uri
}

/**
 * Validates a release-asset download URL (initial and every redirect
 * hop): HTTPS, no userinfo/port/traversal, github.com must point at
 * this repo's download path; the asset CDNs are accepted only as
 * redirect targets. Pure — JVM-unit-tested.
 */
internal fun validateUpdateDownloadUrl(rawUrl: String, isRedirect: Boolean) {
    val uri = strictHttpsUri(rawUrl, "update URL")
    val host = uri.host?.lowercase() ?: throw UpdateException("update URL has no host")
    val path = uri.path ?: ""
    val ok = when (host) {
        "github.com" -> path.startsWith("/$REPO/releases/download/")
        in ALLOWED_UPDATE_REDIRECT_HOSTS -> isRedirect
        else -> false
    }
    if (!ok) throw UpdateException("update URL not allowlisted: $host")
}

/** Validates a GitHub API URL: api.github.com, this repo's releases path. */
internal fun validateApiUrl(rawUrl: String, isRedirect: Boolean) {
    val uri = strictHttpsUri(rawUrl, "API URL")
    val host = uri.host?.lowercase() ?: throw UpdateException("API URL has no host")
    if (host != "api.github.com") throw UpdateException("API URL host not allowlisted: $host")
    if (!(uri.path ?: "").startsWith("/repos/$REPO/releases")) {
        throw UpdateException("API URL path not allowlisted")
    }
}

// Single stable release line: the updater considers only published
// non-draft, non-prerelease releases and picks the newest by
// publication time.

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
 * time (every release is published after it was built), and the
 * installed build itself is excluded by digest identity (see
 * [isSameAsInstalled]).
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

/** arm64 APK asset preferred, else the first `.apk` asset (case-insensitive). */
internal fun pickApkAsset(assets: List<ReleaseAsset>): ReleaseAsset? =
    assets.firstOrNull {
        it.name.endsWith(".apk", ignoreCase = true) &&
            it.name.contains("arm64", ignoreCase = true)
    } ?: assets.firstOrNull { it.name.endsWith(".apk", ignoreCase = true) }

/** The `.sha256` sidecar asset (case-insensitive), when published alongside. */
internal fun pickChecksumAsset(assets: List<ReleaseAsset>): ReleaseAsset? =
    assets.firstOrNull { it.name.endsWith(".sha256", ignoreCase = true) }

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
// GitHub-release JSON parsing (org.json — real parser, not regex
// scraping; supply-chain hardening slice 2). Draft and prerelease
// entries are skipped here so they can never win the newest slot.
// ---------------------------------------------------------------------------

/** One page of the releases list plus its item count (paging stop signal). */
internal data class ReleasesPage(
    val releases: List<ReleaseInfo>,
    val totalCount: Int,
)

/** Parses a releases list response; null when the body is not a JSON array. */
internal fun parseReleasesPage(json: String): ReleasesPage? {
    val array = try {
        JSONArray(json)
    } catch (e: Exception) {
        return null
    }
    val releases = mutableListOf<ReleaseInfo>()
    for (i in 0 until array.length()) {
        parseReleaseObject(array.optJSONObject(i))?.let { releases.add(it) }
    }
    return ReleasesPage(releases, array.length())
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
    parseReleasesPage(json)?.let { page ->
        newestRelease(page.releases.filter { pickApkAsset(it.assets) != null })
    }

/** Newest candidate by publication time, ignoring nulls. Used to
 *  merge per-page winners in [AppUpdater.fetchRelease]. */
internal fun newestRelease(candidates: List<ReleaseInfo?>): ReleaseInfo? =
    candidates.filterNotNull().maxByOrNull { it.publishedAtEpochMs }

private fun JSONObject.optNonBlankString(key: String): String? =
    if (isNull(key)) null else optString(key, "").trim().takeIf { it.isNotEmpty() }

internal fun parseReleaseObject(obj: JSONObject?): ReleaseInfo? {
    if (obj == null) return null
    // Drafts and prereleases are never offered as updates — skip even when newest.
    if (obj.optBoolean("draft", false)) return null
    if (obj.optBoolean("prerelease", false)) return null
    val tag = obj.optNonBlankString("tag_name") ?: return null
    val publishedMs = publishedAtEpochMs(obj.optNonBlankString("published_at")) ?: 0L
    val assets = mutableListOf<ReleaseAsset>()
    val assetsArray = obj.optJSONArray("assets")
    if (assetsArray != null) {
        for (i in 0 until assetsArray.length()) {
            parseAssetObject(assetsArray.optJSONObject(i))?.let { assets.add(it) }
        }
    }
    return ReleaseInfo(tag, publishedMs, assets)
}

internal fun parseAssetObject(obj: JSONObject?): ReleaseAsset? {
    if (obj == null) return null
    val name = obj.optNonBlankString("name") ?: return null
    val url = obj.optNonBlankString("browser_download_url") ?: return null
    val size = obj.optLong("size", 0L).coerceAtLeast(0L)
    val digest = obj.optNonBlankString("digest")
        ?.takeIf { it.startsWith("sha256:", ignoreCase = true) }
        ?.substringAfter(':')
        ?.trim()
        ?.takeIf { Regex("""^[0-9a-fA-F]{64}$""").matches(it) }
    return ReleaseAsset(name, url, size, digest)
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
    private const val RELEASES_URL = "https://api.github.com/repos/$REPO/releases?per_page=100"

    /**
     * GET with a validated manual redirect loop and a byte cap.
     * [validateUrl] gates the initial URL (isRedirect = false) and
     * every redirect target (isRedirect = true) before the next
     * request is made. The GitHub Accept header is sent only to
     * api.github.com. Bounded read: [maxBytes] caps the body.
     */
    private fun httpGet(
        url: String,
        okError: String,
        validateUrl: (String, Boolean) -> Unit,
        maxBytes: Int,
    ): String {
        validateUrl(url, false)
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
                    if (URI(currentUrl).host.equals("api.github.com", ignoreCase = true)) {
                        setRequestProperty("Accept", "application/vnd.github+json")
                    }
                }
                val code = candidate.responseCode
                if (code !in REDIRECT_CODES) {
                    connection = candidate
                    break
                }
                candidate.disconnect()
                if (hops >= MAX_REDIRECT_HOPS) {
                    throw UpdateException("$okError (too many redirects)")
                }
                val location = candidate.getHeaderField("Location")
                    ?: throw UpdateException("$okError (redirect without Location)")
                val nextUrl = URI(currentUrl).resolve(location).toString()
                validateUrl(nextUrl, true)
                currentUrl = nextUrl
                hops++
            }
            val conn = connection ?: throw UpdateException("$okError (no connection)")
            val code = conn.responseCode
            if (code !in 200..299) throw UpdateException("$okError (HTTP $code)")
            val bytes = conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > maxBytes) throw UpdateException("$okError (response too large)")
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            }
            return bytes.toString(Charsets.UTF_8)
        } catch (e: UpdateException) {
            throw e
        } catch (e: Exception) {
            throw UpdateException("network failed: ${e.message ?: "offline"}")
        } finally {
            connection?.disconnect()
        }
    }

    /** The newest published stable release overall (max published_at over
     *  the whole list, order untrusted; drafts and prereleases excluded). */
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
     * A short page (< 100 items) means the list is exhausted.
     */
    private fun fetchNewestRelease(): ReleaseInfo? {
        var best: ReleaseInfo? = null
        for (page in 1..3) {
            val json = httpGet(
                "$RELEASES_URL&page=$page",
                "release list unavailable",
                ::validateApiUrl,
                MAX_JSON_BYTES,
            )
            val pageResult = parseReleasesPage(json) ?: break
            val pageWinner = newestRelease(
                pageResult.releases.filter { pickApkAsset(it.assets) != null },
            )
            best = newestRelease(listOf(best, pageWinner))
            if (pageResult.totalCount < 100) break
        }
        return best
    }

    /**
     * Downloads the release APK to the cache dir through the
     * hardened model downloader (size + SHA-256 verified, atomic).
     * Refuses to proceed without a verifiable checksum. Every
     * asset/sidecar URL passes [validateUpdateDownloadUrl]; the
     * downloader re-validates each redirect hop through it too.
     */
    fun downloadApk(
        context: Context,
        release: ReleaseInfo,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): File {
        val asset = pickApkAsset(release.assets)
            ?: throw UpdateException("release ${release.tagName} has no APK asset")
        validateUpdateDownloadUrl(asset.url, false)
        var sha = asset.digestSha256?.let { resolveSha256(asset, null) }
        if (sha == null) {
            val sidecar = pickChecksumAsset(release.assets)
                ?: throw UpdateException("no checksum published for ${asset.name}")
            validateUpdateDownloadUrl(sidecar.url, false)
            val text = httpGet(
                sidecar.url,
                "checksum download failed",
                ::validateUpdateDownloadUrl,
                MAX_SIDECAR_BYTES,
            )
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
            ModelDownloader.download(
                asset.url,
                dest,
                sha,
                asset.sizeBytes,
                onProgress = onProgress,
                urlValidator = { url, isRedirect ->
                    try {
                        validateUpdateDownloadUrl(url, isRedirect)
                    } catch (e: UpdateException) {
                        throw ModelDownloadException(e.message ?: "download URL refused")
                    }
                },
            )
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
            "install permission missing. Grant “Allow installs” above, then retry"
        else -> e.message ?: "unknown error"
    }
}
