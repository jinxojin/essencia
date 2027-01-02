package dev.essencia.mobile.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * Pure backup file-safety rules ([WorkspaceBackupIo]): export
 * commit-marker ordering, import size caps, and corrupt-blob
 * replacement. JVM-only — no Android runtime, no SAF, no FFI;
 * the hash function is faked with the file's own contents.
 */
class WorkspaceBackupIoTest {

    @Test
    fun importCapsMatchSpec() {
        assertEquals(64L * 1024 * 1024, WorkspaceBackupIo.MAX_BACKUP_JSON_BYTES)
        assertEquals(256L * 1024 * 1024, WorkspaceBackupIo.MAX_MEDIA_BYTES)
    }

    @Test
    fun exportWritesBackupJsonLast() {
        // Core render order puts backup.json first; export must
        // write Markdown payload first and backup.json as the
        // final commit marker.
        val rendered = listOf(
            "backup.json",
            "TASKS.md",
            "COLLECTIONS.md",
            "captures/lunch.md",
            "captures/receipt.md",
        )
        val (payload, commit) = WorkspaceBackupIo.commitLast(rendered) { it }
        assertEquals(
            listOf(
                "TASKS.md",
                "COLLECTIONS.md",
                "captures/lunch.md",
                "captures/receipt.md",
            ),
            payload,
        )
        assertEquals(listOf("backup.json"), commit)
    }

    @Test
    fun exportOrderingWithoutBackupJsonKeepsPayload() {
        val (payload, commit) = WorkspaceBackupIo.commitLast(
            listOf("TASKS.md", "captures/a.md"),
        ) { it }
        assertEquals(listOf("TASKS.md", "captures/a.md"), payload)
        assertTrue(commit.isEmpty())
    }

    @Test
    fun copyCappedAllowsExactlyTheCap() {
        val out = ByteArrayOutputStream()
        val written = WorkspaceBackupIo.copyCapped(
            ByteArrayInputStream(ByteArray(8) { it.toByte() }),
            out,
            maxBytes = 8,
            tooLargeMessage = "too large",
        )
        assertEquals(8L, written)
        assertEquals(8, out.size())
    }

    @Test
    fun copyCappedRejectsOversizedMedia() {
        val out = ByteArrayOutputStream()
        val error = assertThrows(IOException::class.java) {
            WorkspaceBackupIo.copyCapped(
                ByteArrayInputStream(ByteArray(9)),
                out,
                maxBytes = 8,
                tooLargeMessage = "media file is too large",
            )
        }
        assertEquals("media file is too large", error.message)
        assertTrue("partial output never exceeds the cap", out.size() <= 8)
    }

    @Test
    fun readCappedRejectsOversizedBackupJson() {
        val error = assertThrows(IOException::class.java) {
            WorkspaceBackupIo.readCapped(
                ByteArrayInputStream(ByteArray(9)),
                maxBytes = 8,
                tooLargeMessage = "backup.json is too large",
            )
        }
        assertEquals("backup.json is too large", error.message)
    }

    @Test
    fun copyReportsActualBytesSoTruncationIsDetectable() {
        // Export compares this count against the source length; a
        // short SAF copy must not look complete.
        val out = ByteArrayOutputStream()
        val written = WorkspaceBackupIo.copyCapped(
            ByteArrayInputStream("abc".toByteArray()),
            out,
            maxBytes = Long.MAX_VALUE,
            tooLargeMessage = "too large",
        )
        assertEquals(3L, written)
        assertFalse(written == 5L)
    }

    @Test
    fun classifyExistingBlobDistinguishesAbsentVerifiedAndCorrupt() {
        withTempDir { dir ->
            val hash = "a".repeat(64)
            val dest = File(dir, hash)
            val hashOfContents = { path: String -> File(path).readText() }

            assertEquals(
                WorkspaceBackupIo.ExistingBlob.Absent,
                WorkspaceBackupIo.classifyExistingBlob(dest, hash, hashOfContents),
            )

            dest.writeText(hash)
            assertEquals(
                WorkspaceBackupIo.ExistingBlob.PresentVerified,
                WorkspaceBackupIo.classifyExistingBlob(dest, hash, hashOfContents),
            )

            dest.writeText("corrupt")
            assertEquals(
                WorkspaceBackupIo.ExistingBlob.PresentCorrupt,
                WorkspaceBackupIo.classifyExistingBlob(dest, hash, hashOfContents),
            )

            // An unreadable/unhashable existing file is corrupt,
            // never trusted as present.
            assertEquals(
                WorkspaceBackupIo.ExistingBlob.PresentCorrupt,
                WorkspaceBackupIo.classifyExistingBlob(dest, hash) {
                    throw IOException("unreadable")
                },
            )
        }
    }

    @Test
    fun installBlobReplacesCorruptExistingBlob() {
        withTempDir { dir ->
            val hash = "b".repeat(64)
            val dest = File(dir, hash).apply { writeText("corrupt") }
            val temp = File.createTempFile("backup-media-", ".tmp", dir)
                .apply { writeText("verified-bytes") }

            assertTrue(WorkspaceBackupIo.installBlob(temp, dest))
            assertEquals("verified-bytes", dest.readText())
            assertFalse("temp is consumed by the rename", temp.exists())
        }
    }

    @Test
    fun installBlobIntoEmptyStore() {
        withTempDir { dir ->
            val dest = File(dir, "c".repeat(64))
            val temp = File.createTempFile("backup-media-", ".tmp", dir)
                .apply { writeText("bytes") }

            assertTrue(WorkspaceBackupIo.installBlob(temp, dest))
            assertEquals("bytes", dest.readText())
            assertFalse(temp.exists())
        }
    }

    private fun withTempDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("workspace-backup-io-test").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }
}
