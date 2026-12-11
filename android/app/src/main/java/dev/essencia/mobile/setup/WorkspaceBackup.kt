package dev.essencia.mobile.setup

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import uniffi.essencia_core.CoreHandle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Outcome of one completed backup export (counts mirror the tree). */
data class BackupOutcome(
    val folderName: String,
    val captureCount: Int,
    val taskCount: Int,
    val collectionCount: Int,
    val eventCount: Int,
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
 */
object WorkspaceBackup {

    private const val PREFS_NAME = "essencia_backup"
    private const val KEY_TREE_URI = "tree_uri"
    private const val FOLDER_PREFIX = "essencia-backup-"
    private const val CAPTURES_DIR = "captures"

    fun savedTreeUri(context: Context): Uri? =
        prefs(context).getString(KEY_TREE_URI, null)?.let { Uri.parse(it) }

    fun saveTreeUri(context: Context, uri: Uri) {
        prefs(context).edit().putString(KEY_TREE_URI, uri.toString()).commit()
    }

    fun clearTreeUri(context: Context) {
        prefs(context).edit().remove(KEY_TREE_URI).commit()
    }

    fun export(context: Context, core: CoreHandle, treeUri: Uri): BackupOutcome {
        val rendered = core.renderWorkspaceBackup()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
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
        return BackupOutcome(
            folderName = folderName,
            captureCount = rendered.captureCount.toInt(),
            taskCount = rendered.taskCount.toInt(),
            collectionCount = rendered.collectionCount.toInt(),
            eventCount = rendered.eventCount.toInt(),
        )
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE,
    )
}
