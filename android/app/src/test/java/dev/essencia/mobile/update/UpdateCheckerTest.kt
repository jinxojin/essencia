package dev.essencia.mobile.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * In-app self-update decision + parsing logic (ADR-0092): pure
 * helpers only — network, PackageInstaller, and prefs stay in the
 * Android-facing layer.
 */
class UpdateCheckerTest {

    // -- published_at parsing --------------------------------------

    @Test
    fun publishedAtParsesGitHubTimestamps() {
        // 2026-12-12T21:48:02Z == 2026-12-12 21:48:02 UTC.
        assertEquals(1_797_112_082_000L, publishedAtEpochMs("2026-12-12T21:48:02Z"))
        assertNull(publishedAtEpochMs("not-a-date"))
        assertNull(publishedAtEpochMs(null))
    }

    // -- update decision (single newest-release line) ---------------

    private fun release(tag: String, publishedMs: Long) =
        ReleaseInfo(tag, publishedMs, emptyList())

    @Test
    fun comparesPublicationToBuildTime() {
        val buildTime = 1_000_000L
        // Published after this build was made: update offered,
        // whatever the tag shape (dogfood cut or full release).
        assertTrue(
            isUpdateAvailable(
                release("android-debug-2026-12-12-r9", buildTime + 1),
                buildTimeMs = buildTime,
            ),
        )
        assertTrue(
            isUpdateAvailable(
                release("v9.9.9", buildTime + 1),
                buildTimeMs = buildTime,
            ),
        )
        // Published before (or exactly at) build time: already current.
        assertFalse(
            isUpdateAvailable(
                release("v9.9.9", buildTime),
                buildTimeMs = buildTime,
            ),
        )
    }

    @Test
    fun doesNotOfferTheInstalledBuildItself() {
        // Field-reported 2026-12-14: a release is always published
        // after its build time, so published>built alone loops
        // forever offering the installed build. Digest identity
        // breaks the loop; a different digest keeps the offer.
        val digest = "a".repeat(64)
        val release = ReleaseInfo(
            tagName = "android-debug-2026-12-14-x",
            publishedAtEpochMs = 2_000L,
            assets = listOf(ReleaseAsset("essencia-update-debug.apk", "https://example.invalid/x.apk", 1, digest)),
        )
        assertTrue(isSameAsInstalled(release, digest))
        assertFalse(isSameAsInstalled(release, "b".repeat(64)))
        assertFalse(isSameAsInstalled(release, null))
        assertFalse(
            isUpdateAvailable(
                release,
                buildTimeMs = 1_000L,
                installedDigest = digest,
            ),
        )
        assertTrue(
            isUpdateAvailable(
                release,
                buildTimeMs = 1_000L,
                installedDigest = "b".repeat(64),
            ),
        )
    }

    @Test
    fun newestReleaseMergesPageWinnersIgnoringNulls() {
        // Field-reported 2026-12-14: the newest release landed past
        // the first API page (list order is scrambled), so paging
        // merges per-page winners — publication time decides.
        val older = release("android-debug-2026-12-14-older", 1_000L)
        val newer = release("android-debug-2026-12-14-newer", 2_000L)
        assertEquals(newer, newestRelease(listOf(older, null, newer)))
        assertEquals(newer, newestRelease(listOf(newer, older)))
        assertEquals(null, newestRelease(listOf(null, null)))
        assertEquals(null, newestRelease(emptyList()))
    }

    // -- release JSON parsing --------------------------------------

    private val sampleReleaseJson = """
        {
          "tag_name": "android-debug-2026-12-12-r9",
          "name": "Essencia Android 0.1.0 (arm64, unsigned release)",
          "prerelease": true,
          "published_at": "2026-12-12T21:48:02Z",
          "assets": [
            {
              "name": "essencia-0.1.0-arm64.apk",
              "size": 30117179,
              "digest": "sha256:AAAABBBBCCCCDDDDEEEEFFFF0000111122223333444455556666777788889999",
              "browser_download_url": "https://github.com/jinxojin/essencia/releases/download/android-debug-2026-12-12-r9/essencia-0.1.0-arm64.apk"
            },
            {
              "name": "essencia-0.1.0-arm64.apk.sha256",
              "size": 90,
              "browser_download_url": "https://github.com/jinxojin/essencia/releases/download/android-debug-2026-12-12-r9/essencia-0.1.0-arm64.apk.sha256"
            }
          ]
        }
    """.trimIndent()

    @Test
    fun parsesReleaseFromListShape() {
        val info = parseNewestRelease("[$sampleReleaseJson]")!!
        assertEquals("android-debug-2026-12-12-r9", info.tagName)
        assertEquals(1_797_112_082_000L, info.publishedAtEpochMs)
        assertEquals(2, info.assets.size)
        val apk = pickApkAsset(info.assets)!!
        assertEquals("essencia-0.1.0-arm64.apk", apk.name)
        assertEquals(30_117_179L, apk.sizeBytes)
        assertEquals(
            "aaaabbbbccccddddeeeeffff0000111122223333444455556666777788889999",
            resolveSha256(apk, null),
        )
        assertEquals(
            "essencia-0.1.0-arm64.apk.sha256",
            pickChecksumAsset(info.assets)?.name,
        )
    }

    @Test
    fun checksumFallsBackToSidecarText() {
        val asset = ReleaseAsset("essencia-x.apk", "https://example.invalid/x.apk", 1)
        val sidecar = "A".repeat(64) + "  essencia-x.apk\n"
        assertEquals("a".repeat(64), resolveSha256(asset, sidecar))
        assertNull(resolveSha256(asset, "not-a-checksum"))
        assertNull(resolveSha256(asset, null))
    }

    @Test
    fun newestReleaseInListIsPickedByPublishedAtNotPosition() {
        // Field-reported 2026-12-14: GitHub's list order was not
        // chronological (newest came back last), so positioning
        // made the updater miss real updates. Max published_at wins.
        val older = sampleReleaseJson.replace(
            "\"published_at\": \"2026-12-12T21:48:02Z\"",
            "\"published_at\": \"2026-12-14T10:20:25Z\"",
        ).replace("android-debug-2026-12-12-r9", "older-cut")
        val newest = sampleReleaseJson.replace(
            "\"published_at\": \"2026-12-12T21:48:02Z\"",
            "\"published_at\": \"2026-12-14T11:01:08Z\"",
        ).replace("android-debug-2026-12-12-r9", "spacing-rhythm")
        val listJson = "[$older, $newest]"
        assertEquals("spacing-rhythm", parseNewestRelease(listJson)?.tagName)
        // And reversed order still picks the same release.
        assertEquals(
            "spacing-rhythm",
            parseNewestRelease("[$newest, $older]")?.tagName,
        )
        assertNull(parseNewestRelease("[]"))
    }

    @Test
    fun malformedJsonYieldsNoRelease() {
        assertNull(parseNewestRelease("{}"))
        assertNull(parseNewestRelease("[]"))
        assertNull(parseNewestRelease("garbage"))
    }

}
