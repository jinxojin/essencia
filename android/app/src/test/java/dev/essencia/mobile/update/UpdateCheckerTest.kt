package dev.essencia.mobile.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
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

    private fun sampleReleaseJson(
        tag: String = "android-debug-2026-12-12-r9",
        publishedAt: String = "2026-12-12T21:48:02Z",
        prerelease: Boolean = false,
        draft: Boolean = false,
    ): String = """
        {
          "tag_name": "$tag",
          "name": "Essencia Android 0.1.0 (arm64, unsigned release)",
          "draft": $draft,
          "prerelease": $prerelease,
          "published_at": "$publishedAt",
          "assets": [
            {
              "name": "essencia-0.1.0-arm64.apk",
              "size": 30117179,
              "digest": "sha256:AAAABBBBCCCCDDDDEEEEFFFF0000111122223333444455556666777788889999",
              "browser_download_url": "https://github.com/jinxojin/essencia/releases/download/$tag/essencia-0.1.0-arm64.apk"
            },
            {
              "name": "essencia-0.1.0-arm64.apk.sha256",
              "size": 90,
              "browser_download_url": "https://github.com/jinxojin/essencia/releases/download/$tag/essencia-0.1.0-arm64.apk.sha256"
            }
          ]
        }
    """.trimIndent()

    @Test
    fun parsesReleaseFromListShape() {
        val info = parseNewestRelease("[${sampleReleaseJson()}]")!!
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
        val older = sampleReleaseJson(
            tag = "older-cut",
            publishedAt = "2026-12-14T10:20:25Z",
        )
        val newest = sampleReleaseJson(
            tag = "spacing-rhythm",
            publishedAt = "2026-12-14T11:01:08Z",
        )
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

    @Test
    fun releaseWithoutApkAssetCannotHijackNewest() {
        // Field-reported 2026-12-15: a notes/tarball-only cut is the
        // newest publication by time, so picking it made every check
        // fail with "release has no APK asset" while the real,
        // installable cut sat behind it. Only APK-bearing releases
        // compete for the newest slot now.
        val notesOnly = """
            {
              "tag_name": "notes-only",
              "published_at": "2026-12-15T09:00:00Z",
              "assets": [
                { "name": "release-notes.md", "size": 512, "browser_download_url": "https://example.invalid/notes.md" },
                { "name": "essencia-source.tar.gz", "size": 12000, "browser_download_url": "https://example.invalid/src.tar.gz" }
              ]
            }
        """.trimIndent()
        val withApk = sampleReleaseJson(tag = "apk-cut")
        assertEquals("apk-cut", parseNewestRelease("[$withApk, $notesOnly]")?.tagName)
        assertEquals("apk-cut", parseNewestRelease("[$notesOnly, $withApk]")?.tagName)
        assertNull(parseNewestRelease("[$notesOnly]"))
    }

    // -- install-session failure forwarding (UpdateInstallReceiver) --

    @Test
    fun installFailureWordingPrefersInstallerMessage() {
        // Literal PackageInstaller status codes: STATUS_FAILURE = 1,
        // STATUS_FAILURE_INVALID = 6 (android.content.pm).
        assertEquals(
            "INVALID_APK: Unexpected magic value",
            describeInstallStatus(6, "INVALID_APK: Unexpected magic value"),
        )
        assertEquals("Install failed (status 1)", describeInstallStatus(1, null))
        assertEquals("Install failed (status 2)", describeInstallStatus(2, "   "))
    }

    @Test
    fun failedInstallReachesConfirmationStore() {
        // Failures used to be log-only: the About page stayed on
        // "Installing…" with dead buttons forever. markFailed stores
        // the message and wakes the UI listener.
        var woken = 0
        InstallConfirmationStore.failureListener = { woken++ }
        InstallConfirmationStore.markFailed("Install failed (status 1)")
        assertEquals("Install failed (status 1)", InstallConfirmationStore.failureMessage)
        assertEquals(1, woken)
        // A failed session must not leave a stale confirmation intent.
        assertNull(InstallConfirmationStore.pendingConfirmation)
        InstallConfirmationStore.failureListener = null
        InstallConfirmationStore.failureMessage = null
    }

    // -- SHA-scoped update cache filenames ----------------------------

    @Test
    fun updateApkFileNameScopesByShaPrefix() {
        val sha = "a".repeat(64)
        assertEquals("essencia-update-" + "a".repeat(12) + ".apk", updateApkFileName(sha))
        // A superseded release (different digest) gets a different
        // name, so a stale download can never shadow the current one.
        assertFalse(updateApkFileName(sha) == updateApkFileName("b".repeat(64)))
    }

    @Test
    fun staleCacheKeepsCurrentApkAndItsPartResumeSibling() {
        val fileName = updateApkFileName("a".repeat(64))
        // The current download and its own .part survive (Range
        // resume continues where the last attempt stopped).
        assertFalse(isStaleUpdateCacheFile(fileName, fileName))
        assertFalse(isStaleUpdateCacheFile("$fileName.part", fileName))
        // Legacy unsuffixed files and other versions' APK/.part are
        // stale and safe to delete.
        assertTrue(isStaleUpdateCacheFile("essencia-update.apk", fileName))
        assertTrue(isStaleUpdateCacheFile("essencia-update.apk.part", fileName))
        assertTrue(isStaleUpdateCacheFile("essencia-update-bbbbbbbbbb12.apk", fileName))
        assertTrue(isStaleUpdateCacheFile("essencia-update-bbbbbbbbbb12.apk.part", fileName))
    }

    // -- URL allowlists (supply-chain hardening slice 2) ----------------

    private fun assertUpdateUrlRejected(rawUrl: String, isRedirect: Boolean = false) {
        assertThrows(UpdateException::class.java) {
            validateUpdateDownloadUrl(rawUrl, isRedirect)
        }
    }

    @Test
    fun downloadUrlAllowlistAcceptsGitHubAndAssetCdnRedirects() {
        // The repo's own download URL — the only direct-download shape.
        validateUpdateDownloadUrl(
            "https://github.com/jinxojin/essencia/releases/download/v0.6.0/essencia-0.6.0-arm64.apk",
            false,
        )
        // GitHub's asset CDNs — accepted as redirect targets only.
        validateUpdateDownloadUrl(
            "https://release-assets.githubusercontent.com/production/essencia/abc123/apk",
            true,
        )
        validateUpdateDownloadUrl(
            "https://objects.githubusercontent.com/github-production-release-asset/123/def456",
            true,
        )
    }

    @Test
    fun downloadUrlAllowlistRejectsSpoofedUrls() {
        // Scheme downgrade.
        assertUpdateUrlRejected("http://github.com/jinxojin/essencia/releases/download/v0.6.0/x.apk")
        // Wrong repo path.
        assertUpdateUrlRejected("https://github.com/other/repo/releases/download/v0.6.0/x.apk")
        // Untrusted host.
        assertUpdateUrlRejected("https://evil.example/jinxojin/essencia/releases/download/v0.6.0/x.apk")
        // Userinfo spoofing: URI parses host = evil.example, userinfo = github.com.
        assertUpdateUrlRejected("https://github.com@evil.example/jinxojin/essencia/releases/download/v0.6.0/x.apk")
        // Explicit port.
        assertUpdateUrlRejected("https://github.com:8443/jinxojin/essencia/releases/download/v0.6.0/x.apk")
        // ".." path traversal.
        assertUpdateUrlRejected("https://github.com/jinxojin/essencia/releases/download/../../etc/passwd")
        // Asset-CDN hosts are redirect targets only, never initial URLs.
        assertUpdateUrlRejected("https://objects.githubusercontent.com/github-production-release-asset/1/x", false)
    }

    @Test
    fun apiUrlAllowlistOnlyGitHubReleasesEndpoint() {
        validateApiUrl("https://api.github.com/repos/jinxojin/essencia/releases?per_page=100&page=1", false)
        assertThrows(UpdateException::class.java) {
            validateApiUrl("https://api.github.com/repos/other/repo/releases", false)
        }
        assertThrows(UpdateException::class.java) {
            validateApiUrl("https://evil.example/repos/jinxojin/essencia/releases", false)
        }
        assertThrows(UpdateException::class.java) {
            validateApiUrl("http://api.github.com/repos/jinxojin/essencia/releases", false)
        }
    }

    // -- JSON hardening (org.json replaces regex scraping) --------------

    @Test
    fun escapedQuotesAndBracesInBodyCannotSpoofTags() {
        // Regression for the old regex scanner: string values full of
        // escaped quotes, fake keys and brace runs used to confuse
        // brace-balanced extraction; org.json parses the real structure.
        val spoofed = """
            [
              {
                "tag_name": "real-tag",
                "published_at": "2026-12-14T10:00:00Z",
                "body": "say \"tag_name\": \"fake\" and { { { \"assets\": [ { \"name\": \"evil.apk\" } ] } } }",
                "assets": [
                  { "name": "real.apk", "size": 5, "browser_download_url": "https://github.com/jinxojin/essencia/releases/download/real-tag/real.apk" }
                ]
              }
            ]
        """.trimIndent()
        val info = parseNewestRelease(spoofed)!!
        assertEquals("real-tag", info.tagName)
        assertEquals(1, info.assets.size)
        assertEquals("real.apk", info.assets[0].name)
    }

    @Test
    fun nestedUploaderNameDoesNotShadowAssetName() {
        // The old first-match regex grabbed the first "name" anywhere —
        // a nested uploader.name ahead of the real asset name hijacked
        // the pick. org.json reads the asset object's own fields.
        val json = """
            [
              {
                "tag_name": "v9",
                "published_at": "2026-12-14T10:00:00Z",
                "assets": [
                  {
                    "uploader": { "name": "attacker", "login": "attacker" },
                    "name": "essencia-9.9.9-arm64.apk",
                    "size": 7,
                    "browser_download_url": "https://github.com/jinxojin/essencia/releases/download/v9/essencia-9.9.9-arm64.apk"
                  }
                ]
              }
            ]
        """.trimIndent()
        val info = parseNewestRelease(json)!!
        assertEquals("essencia-9.9.9-arm64.apk", pickApkAsset(info.assets)?.name)
    }

    @Test
    fun draftReleaseIsSkippedEvenWhenNewest() {
        val draft = sampleReleaseJson(
            tag = "draft-cut",
            publishedAt = "2026-12-20T00:00:00Z",
            draft = true,
        )
        val real = sampleReleaseJson(tag = "real-cut")
        // The draft is newest by publication time but must never win.
        assertEquals("real-cut", parseNewestRelease("[$draft, $real]")?.tagName)
        assertNull(parseNewestRelease("[$draft]"))
    }

    @Test
    fun prereleaseIsSkippedWhileStableReleaseIsAccepted() {
        val prerelease = sampleReleaseJson(
            tag = "v1.0.0-rc1",
            publishedAt = "2026-12-20T00:00:00Z",
            prerelease = true,
        )
        val stable = sampleReleaseJson(
            tag = "v0.9.0",
            publishedAt = "2026-12-12T21:48:02Z",
            prerelease = false,
        )
        // The prerelease is newest by publication time but must never win.
        assertEquals("v0.9.0", parseNewestRelease("[$prerelease, $stable]")?.tagName)
        assertNull(parseNewestRelease("[$prerelease]"))
    }

    @Test
    fun parseAssetStripsSha256PrefixAndHandlesJsonNull() {
        val hex = "a".repeat(64)
        val json = """
            [
              {
                "tag_name": "v0.6.0",
                "published_at": "2026-12-22T10:00:00Z",
                "assets": [
                  {
                    "name": "essencia-0.6.0-arm64.apk",
                    "size": -5,
                    "digest": "sha256:$hex",
                    "browser_download_url": "https://github.com/jinxojin/essencia/releases/download/v0.6.0/essencia-0.6.0-arm64.apk"
                  },
                  {
                    "name": null,
                    "size": 10,
                    "browser_download_url": "https://github.com/jinxojin/essencia/releases/download/v0.6.0/ignored.apk"
                  }
                ]
              }
            ]
        """.trimIndent()
        val info = parseNewestRelease(json)!!
        assertEquals(1, info.assets.size)
        assertEquals(0L, info.assets[0].sizeBytes)
        assertEquals(hex, info.assets[0].digestSha256)
        assertTrue(isSameAsInstalled(info, hex))
    }

    @Test
    fun parseTrimsFieldsAndRejectsWhitespaceOnlyValues() {
        val hex = "b".repeat(64)
        val json = """
            [
              {
                "tag_name": "  v0.8.1  ",
                "published_at": " 2027-01-02T10:00:00Z ",
                "assets": [
                  {
                    "name": "  essencia-0.8.1-ARM64.APK  ",
                    "size": 123,
                    "digest": "  SHA256: $hex  ",
                    "browser_download_url": "  https://github.com/jinxojin/essencia/releases/download/v0.8.1/essencia-0.8.1-ARM64.APK  "
                  },
                  {
                    "name": "essencia-0.8.1.APK.SHA256",
                    "size": 65,
                    "browser_download_url": "https://github.com/jinxojin/essencia/releases/download/v0.8.1/essencia-0.8.1.APK.SHA256"
                  },
                  {
                    "name": "   ",
                    "size": 10,
                    "browser_download_url": "https://github.com/jinxojin/essencia/releases/download/v0.8.1/bad.apk"
                  },
                  {
                    "name": "bad-url.apk",
                    "size": 10,
                    "browser_download_url": "   "
                  }
                ]
              },
              {
                "tag_name": "   ",
                "published_at": "2027-01-03T10:00:00Z",
                "assets": [
                  {
                    "name": "ignored.apk",
                    "browser_download_url": "https://github.com/jinxojin/essencia/releases/download/v0.9.0/ignored.apk"
                  }
                ]
              }
            ]
        """.trimIndent()
        val info = parseNewestRelease(json)!!
        assertEquals("v0.8.1", info.tagName)
        assertEquals(2, info.assets.size)
        assertEquals("essencia-0.8.1-ARM64.APK", info.assets[0].name)
        assertEquals(
            "https://github.com/jinxojin/essencia/releases/download/v0.8.1/essencia-0.8.1-ARM64.APK",
            info.assets[0].url,
        )
        assertEquals(hex, info.assets[0].digestSha256)
        assertEquals("essencia-0.8.1-ARM64.APK", pickApkAsset(info.assets)?.name)
        assertEquals("essencia-0.8.1.APK.SHA256", pickChecksumAsset(info.assets)?.name)
    }

    @Test
    fun pickApkAssetMatchesCaseInsensitivelyAndPrefersArm64() {
        val universal = ReleaseAsset("Essencia-Universal.APK", "https://example.com/u.apk", 1L, null)
        val arm64 = ReleaseAsset("Essencia-ARM64-v8a.Apk", "https://example.com/a.apk", 1L, null)
        assertEquals(arm64, pickApkAsset(listOf(universal, arm64)))
        assertEquals(universal, pickApkAsset(listOf(universal)))
        val checksum = ReleaseAsset("Essencia.SHA256", "https://example.com/c.sha256", 1L, null)
        assertEquals(checksum, pickChecksumAsset(listOf(universal, checksum)))
    }

}
