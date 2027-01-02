package dev.essencia.mobile.settings

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import uniffi.essencia_core.BackupImportFfi
import uniffi.essencia_core.BackupMediaSummaryFfi
import uniffi.essencia_core.BackupTextFileFfi
import uniffi.essencia_core.CoreException
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_core.blobHashFile
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

private val BACKUP_STAMP_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.US)

/** Outcome of one completed backup export (counts mirror the tree). */
data class BackupOutcome(
    val folderName: String,
    val captureCount: Int,
    val taskCount: Int,
    val collectionCount: Int,
    val eventCount: Int,
    val speakerProfileCount: Int = 0,
    val mediaIncluded: Boolean,
    val mediaCount: Int,
    val mediaBytes: Long,
    val mediaMissing: Int,
)

/**
 * Shell-side media tally for one import: files admitted into the
 * blob store after BLAKE3 verification, files already present,
 * files that failed verification/copy, and non-blob names skipped.
 */
data class BackupMediaImportOutcome(
    val folderFound: Boolean,
    val imported: Int = 0,
    val alreadyPresent: Int = 0,
    val failed: Int = 0,
    val skipped: Int = 0,
)

/** One import: the core's record counts plus the media tally. */
data class BackupImportRun(
    val counts: BackupImportFfi,
    val media: BackupMediaImportOutcome,
)

/**
 * Pure backup file-safety rules (no Android, no FFI): export write
 * ordering, import size caps, and existing-blob classification.
 * Kept separate from [WorkspaceBackup] so JVM tests can pin them
 * without a SAF provider.
 */
internal object WorkspaceBackupIo {

    /** Hard cap on an imported `backup.json` (64 MiB). */
    const val MAX_BACKUP_JSON_BYTES: Long = 64L * 1024 * 1024

    /** Hard cap on one imported `media/` blob (256 MiB). */
    const val MAX_MEDIA_BYTES: Long = 256L * 1024 * 1024

    private const val BACKUP_JSON = "backup.json"
    private const val BUFFER_BYTES = 64 * 1024

    /**
     * Splits rendered export files into payload files and the
     * `backup.json` commit marker(s): payload (Markdown) and media
     * are written first, `backup.json` last, so an interrupted
     * export never leaves a folder that looks complete. Relative
     * order inside each part is preserved.
     */
    fun <T> commitLast(
        files: List<T>,
        relativePath: (T) -> String,
    ): Pair<List<T>, List<T>> =
        files.partition { relativePath(it) != BACKUP_JSON }

    /**
     * Streams [input] into [output], returning the actual byte
     * count. Throws [IOException] as soon as more than [maxBytes]
     * would be written (the partial output is the caller's to
     * delete); exactly [maxBytes] is allowed.
     */
    fun copyCapped(
        input: InputStream,
        output: OutputStream,
        maxBytes: Long,
        tooLargeMessage: String,
    ): Long {
        val buffer = ByteArray(BUFFER_BYTES)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read > maxBytes - total) throw IOException(tooLargeMessage)
            output.write(buffer, 0, read)
            total += read
        }
        output.flush()
        return total
    }

    /** Reads [input] fully, rejecting anything over [maxBytes]. */
    fun readCapped(
        input: InputStream,
        maxBytes: Long,
        tooLargeMessage: String,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        copyCapped(input, out, maxBytes, tooLargeMessage)
        return out.toByteArray()
    }

    /** State of a blob already sitting in the local blob store. */
    enum class ExistingBlob { Absent, PresentVerified, PresentCorrupt }

    /**
     * Classifies [dest] against its content address [expectedHash]:
     * only a file whose streamed hash matches may be trusted as
     * already present. A mismatch (or an unreadable file) is
     * corrupt and must be replaced by the verified import.
     */
    fun classifyExistingBlob(
        dest: File,
        expectedHash: String,
        hashFile: (String) -> String,
    ): ExistingBlob {
        if (!dest.isFile) return ExistingBlob.Absent
        val actual = try {
            hashFile(dest.absolutePath)
        } catch (e: Exception) {
            return ExistingBlob.PresentCorrupt
        }
        return if (actual == expectedHash) {
            ExistingBlob.PresentVerified
        } else {
            ExistingBlob.PresentCorrupt
        }
    }

    /**
     * Installs a verified [temp] blob at [dest]: an atomic rename
     * when both share a directory (replacing a corrupt existing
     * file in the same step), with a copy-overwrite fallback for
     * filesystems that refuse the rename.
     */
    fun installBlob(temp: File, dest: File): Boolean =
        temp.renameTo(dest) ||
            try {
                temp.copyTo(dest, overwrite = true)
                true
            } catch (e: Exception) {
                false
            }
}

/**
 * Workspace backup writer (ADR-0036): renders the tree through the
 * core (`renderWorkspaceBackup`, `backup.rs`) and writes it, via the
 * Storage Access Framework, into a timestamped
 * `essencia-backup-<yyyyMMdd-HHmmss>` folder under the user's chosen
 * tree — the same layout the desktop exporter writes. The chosen
 * tree URI is persisted (with a persistable permission grant) so
 * repeat backups are one tap; a revoked grant falls back to the
 * picker. Call from IO — all document writes block.
 *
 * Media (2026-12-14): when the include-media switch is on, the
 * blob files behind every referenced `image_asset`/`audio_asset`
 * hash are copied verbatim (content-addressed names) into a
 * `media/` folder beside `backup.json`; the JSON schema is
 * unchanged, so text-only backups and desktop-shaped folders
 * import exactly as before. Referenced-but-missing blobs are
 * counted and reported, never silently dropped. Import reads a
 * whole backup folder (tree), verifies each `media/` file's
 * BLAKE3 against its name through the core's streaming file hash,
 * and only then admits it into the blob store.
 *
 * File safety: export writes Markdown and media first and
 * `backup.json` last (commit marker), verifying each media copy's
 * actual byte count; import caps `backup.json` at 64 MiB and each
 * media blob at 256 MiB while streaming, and replaces a corrupt
 * existing blob instead of trusting its existence. The pure rules
 * live in [WorkspaceBackupIo].
 */
object WorkspaceBackup {

    private const val PREFS_NAME = "essencia_backup"
    private const val KEY_TREE_URI = "tree_uri"
    private const val KEY_INCLUDE_MEDIA = "include_media"
    private const val FOLDER_PREFIX = "essencia-backup-"
    private const val CAPTURES_DIR = "captures"
    private const val MEDIA_DIR = "media"
    private const val BACKUP_JSON = "backup.json"

    private val BLOB_HASH = Regex("^[0-9a-f]{64}$")

    private data class DocEntry(
        val docId: String,
        val name: String,
        val isDir: Boolean,
    )

    fun savedTreeUri(context: Context): Uri? =
        prefs(context).getString(KEY_TREE_URI, null)?.let { Uri.parse(it) }

    fun saveTreeUri(context: Context, uri: Uri) {
        prefs(context).edit().putString(KEY_TREE_URI, uri.toString()).commit()
    }

    fun clearTreeUri(context: Context) {
        prefs(context).edit().remove(KEY_TREE_URI).commit()
    }

    /** Whether exports include the `media/` folder (default on). */
    fun includeMedia(context: Context): Boolean =
        prefs(context).getBoolean(KEY_INCLUDE_MEDIA, true)

    fun setIncludeMedia(context: Context, include: Boolean) {
        prefs(context).edit().putBoolean(KEY_INCLUDE_MEDIA, include).commit()
    }

    fun blobDir(context: Context): File = File(context.filesDir, "blobs")

    /** Returns a clean user-facing error string, unwrapping UniFFI's
     *  `CoreException.Failure` (`message` carries a `text=` prefix). */
    fun formatError(error: Throwable, fallback: String): String = when (error) {
        is CoreException.Failure -> error.text.ifBlank { fallback }
        else -> error.message?.takeIf { it.isNotBlank() } ?: fallback
    }

    /** Size preview for the include-media switch (counts + bytes +
     *  referenced-but-missing blobs under the local blob store). */
    fun mediaSummary(context: Context, core: CoreHandle): BackupMediaSummaryFfi =
        core.backupMediaSummary(blobDir(context).absolutePath)

    fun export(
        context: Context,
        core: CoreHandle,
        treeUri: Uri,
        includeMedia: Boolean,
    ): BackupOutcome {
        val blobDir = blobDir(context)
        if (includeMedia) {
            // Voice memos recorded before blob ingest keep only a
            // device-local path; hash them into the blob store
            // first so their bytes can travel. Best effort: any
            // still-missing blobs are counted below and reported.
            try {
                core.backfillAudioBlobs(blobDir.absolutePath)
            } catch (e: Exception) {
                // Counted as missing per-file below.
            }
        }
        val rendered = core.renderWorkspaceBackup()
        val stamp = LocalDateTime.now().format(BACKUP_STAMP_FORMATTER)
        val folderName = "$FOLDER_PREFIX$stamp"
        val resolver = context.contentResolver
        val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val treeDocUri = DocumentsContract.buildDocumentUriUsingTree(
            treeUri,
            treeDocId,
        )
        val folderUri = DocumentsContract.createDocument(
            resolver,
            treeDocUri,
            DocumentsContract.Document.MIME_TYPE_DIR,
            folderName,
        ) ?: throw IllegalStateException("could not create backup folder")

        // Commit-marker ordering: Markdown payload and media blobs
        // land first, `backup.json` last — an interrupted export
        // leaves a folder without `backup.json`, which import
        // already rejects, instead of a complete-looking backup
        // with missing files.
        val (payloadFiles, commitFiles) = WorkspaceBackupIo.commitLast(
            rendered.files,
        ) { it.relativePath }
        var capturesUri: Uri? = null
        fun writeTextFile(file: BackupTextFileFfi) {
            val inCaptures = file.relativePath.startsWith("$CAPTURES_DIR/")
            val parent = if (inCaptures) {
                capturesUri ?: DocumentsContract.createDocument(
                    resolver,
                    folderUri,
                    DocumentsContract.Document.MIME_TYPE_DIR,
                    CAPTURES_DIR,
                )?.also { capturesUri = it }
                    ?: throw IllegalStateException("could not create captures folder")
            } else {
                folderUri
            }
            val name = file.relativePath.substringAfterLast('/')
            val mime = if (file.relativePath.endsWith(".json")) {
                "application/json"
            } else {
                "text/markdown"
            }
            val docUri = DocumentsContract.createDocument(
                resolver,
                parent,
                mime,
                name,
            ) ?: throw IllegalStateException("could not create $name")
            val stream = resolver.openOutputStream(docUri)
                ?: throw IllegalStateException("could not open $name for writing")
            stream.use { it.write(file.contents.toByteArray(Charsets.UTF_8)) }
        }
        payloadFiles.forEach { writeTextFile(it) }

        var mediaCount = 0
        var mediaBytes = 0L
        var mediaMissing = 0
        if (includeMedia) {
            var mediaUri: Uri? = null
            for (hash in rendered.mediaHashes) {
                val source = File(blobDir, hash)
                if (!source.isFile) {
                    mediaMissing++
                    continue
                }
                val parent = mediaUri ?: DocumentsContract.createDocument(
                    resolver,
                    folderUri,
                    DocumentsContract.Document.MIME_TYPE_DIR,
                    MEDIA_DIR,
                )?.also { mediaUri = it }
                    ?: throw IllegalStateException("could not create media folder")
                val docUri = DocumentsContract.createDocument(
                    resolver,
                    parent,
                    "application/octet-stream",
                    hash,
                ) ?: throw IllegalStateException("could not create media file")
                val out = resolver.openOutputStream(docUri)
                    ?: throw IllegalStateException("could not open media file for writing")
                val expectedBytes = source.length()
                val writtenBytes = source.inputStream().use { input ->
                    out.use { output ->
                        WorkspaceBackupIo.copyCapped(
                            input,
                            output,
                            Long.MAX_VALUE,
                            "media file is too large",
                        )
                    }
                }
                if (writtenBytes != expectedBytes) {
                    // Truncated SAF copy: remove the partial file and
                    // count it missing, exactly like an absent blob,
                    // instead of reporting a complete media copy.
                    try {
                        DocumentsContract.deleteDocument(resolver, docUri)
                    } catch (e: Exception) {
                        // Best effort; import hash-verifies media.
                    }
                    mediaMissing++
                    continue
                }
                mediaCount++
                mediaBytes += writtenBytes
            }
        }
        commitFiles.forEach { writeTextFile(it) }
        return BackupOutcome(
            folderName = folderName,
            captureCount = rendered.captureCount.toInt(),
            taskCount = rendered.taskCount.toInt(),
            collectionCount = rendered.collectionCount.toInt(),
            eventCount = rendered.eventCount.toInt(),
            speakerProfileCount = rendered.speakerProfileCount.toInt(),
            mediaIncluded = includeMedia,
            mediaCount = mediaCount,
            mediaBytes = mediaBytes,
            mediaMissing = mediaMissing,
        )
    }

    /**
     * Imports one backup folder: merges `backup.json` records
     * through the core, then admits verified `media/` files into
     * the blob store. A folder without `media/` imports
     * records-only (the pre-media backup shape). Call from IO.
     */
    fun importBackup(context: Context, core: CoreHandle, treeUri: Uri): BackupImportRun {
        val resolver = context.contentResolver
        val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val entries = childEntries(resolver, treeUri, treeDocId)
        val backupEntry = entries.firstOrNull { it.name == BACKUP_JSON && !it.isDir }
            ?: throw IllegalStateException("no backup.json in that folder")
        val backupUri = DocumentsContract.buildDocumentUriUsingTree(
            treeUri,
            backupEntry.docId,
        )
        // Size-capped read: a hostile or corrupt folder must not
        // make import buffer an unbounded `backup.json`.
        val jsonBytes = resolver.openInputStream(backupUri)
            ?.use { stream ->
                WorkspaceBackupIo.readCapped(
                    stream,
                    WorkspaceBackupIo.MAX_BACKUP_JSON_BYTES,
                    "backup.json is too large",
                )
            }
            ?: throw IllegalStateException("could not read that file")
        val json = String(jsonBytes, Charsets.UTF_8)
        val counts = core.importWorkspaceBackup(json)

        val mediaEntry = entries.firstOrNull { it.name == MEDIA_DIR && it.isDir }
            ?: return BackupImportRun(
                counts,
                BackupMediaImportOutcome(folderFound = false),
            )
        val blobDir = blobDir(context)
        if (!blobDir.exists()) blobDir.mkdirs()
        var imported = 0
        var alreadyPresent = 0
        var failed = 0
        var skipped = 0
        for (entry in childEntries(resolver, treeUri, mediaEntry.docId)) {
            if (entry.isDir || !BLOB_HASH.matches(entry.name)) {
                skipped++
                continue
            }
            val dest = File(blobDir, entry.name)
            // Existence is not proof: only a hash-verified existing
            // blob counts as present. A corrupt one is replaced by
            // the verified import below (atomically, same directory).
            if (
                WorkspaceBackupIo.classifyExistingBlob(dest, entry.name) {
                    blobHashFile(it)
                } == WorkspaceBackupIo.ExistingBlob.PresentVerified
            ) {
                alreadyPresent++
                continue
            }
            var temp: File? = null
            try {
                // Temp in the blob directory itself, so installing
                // the verified blob is a same-filesystem rename.
                val tempFile = File.createTempFile(
                    "backup-media-",
                    ".tmp",
                    blobDir,
                ).also { temp = it }
                val sourceUri = DocumentsContract.buildDocumentUriUsingTree(
                    treeUri,
                    entry.docId,
                )
                val input = resolver.openInputStream(sourceUri)
                    ?: throw IllegalStateException("could not read media file")
                input.use { stream ->
                    tempFile.outputStream().use { out ->
                        // Streaming cap: an oversized media file is
                        // rejected mid-copy and the partial temp is
                        // deleted in `finally`, never installed.
                        WorkspaceBackupIo.copyCapped(
                            stream,
                            out,
                            WorkspaceBackupIo.MAX_MEDIA_BYTES,
                            "media file is too large",
                        )
                    }
                }
                val verified = try {
                    blobHashFile(tempFile.absolutePath) == entry.name
                } catch (e: Exception) {
                    false
                }
                if (!verified) {
                    failed++
                    continue
                }
                if (WorkspaceBackupIo.installBlob(tempFile, dest)) {
                    imported++
                } else {
                    failed++
                }
            } catch (e: Exception) {
                failed++
            } finally {
                temp?.takeIf { it.exists() }?.delete()
            }
        }
        return BackupImportRun(
            counts,
            BackupMediaImportOutcome(
                folderFound = true,
                imported = imported,
                alreadyPresent = alreadyPresent,
                failed = failed,
                skipped = skipped,
            ),
        )
    }

    private fun childEntries(
        resolver: android.content.ContentResolver,
        treeUri: Uri,
        parentDocId: String,
    ): List<DocEntry> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            treeUri,
            parentDocId,
        )
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        val entries = mutableListOf<DocEntry>()
        resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val idIndex = cursor.getColumnIndexOrThrow(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            )
            val nameIndex = cursor.getColumnIndexOrThrow(
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            )
            val mimeIndex = cursor.getColumnIndexOrThrow(
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            )
            while (cursor.moveToNext()) {
                val docId = cursor.getString(idIndex) ?: continue
                val mime = cursor.getString(mimeIndex).orEmpty()
                entries.add(
                    DocEntry(
                        docId = docId,
                        name = cursor.getString(nameIndex).orEmpty(),
                        isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR,
                    ),
                )
            }
        }
        return entries
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE,
    )
}
