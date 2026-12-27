package dev.essencia.mobile.setup

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import uniffi.essencia_core.BackupImportFfi
import uniffi.essencia_core.BackupMediaSummaryFfi
import uniffi.essencia_core.CoreException
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_core.blobHashFile
import java.io.File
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

        var capturesUri: Uri? = null
        for (file in rendered.files) {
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
                source.inputStream().use { input ->
                    out.use { output -> input.copyTo(output) }
                }
                mediaCount++
                mediaBytes += source.length()
            }
        }
        return BackupOutcome(
            folderName = folderName,
            captureCount = rendered.captureCount.toInt(),
            taskCount = rendered.taskCount.toInt(),
            collectionCount = rendered.collectionCount.toInt(),
            eventCount = rendered.eventCount.toInt(),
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
        val json = resolver.openInputStream(backupUri)
            ?.bufferedReader()
            ?.use { it.readText() }
            ?: throw IllegalStateException("could not read that file")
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
            if (dest.isFile) {
                alreadyPresent++
                continue
            }
            val temp = File(context.cacheDir, "backup-media-${entry.name}.tmp")
            try {
                val sourceUri = DocumentsContract.buildDocumentUriUsingTree(
                    treeUri,
                    entry.docId,
                )
                val input = resolver.openInputStream(sourceUri)
                    ?: throw IllegalStateException("could not read media file")
                input.use { stream ->
                    temp.outputStream().use { out -> stream.copyTo(out) }
                }
                val verified = try {
                    blobHashFile(temp.absolutePath) == entry.name
                } catch (e: Exception) {
                    false
                }
                if (!verified) {
                    failed++
                    continue
                }
                val moved = temp.renameTo(dest) ||
                    try {
                        temp.copyTo(dest, overwrite = false)
                        true
                    } catch (e: Exception) {
                        false
                    }
                if (moved) {
                    imported++
                } else {
                    failed++
                }
            } catch (e: Exception) {
                failed++
            } finally {
                if (temp.exists()) temp.delete()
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
