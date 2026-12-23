package dev.essencia.mobile.setup

import android.content.Intent
import android.net.Uri

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import dev.essencia.mobile.components.AppToasts
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.essencia_core.BackupMediaSummaryFfi
import uniffi.essencia_core.CoreHandle
import java.io.File

/** Device storage accounting (2026-12-23 handout): media bytes cover
 *  blobs/ (capture images, backfilled/synced audio) plus audio/ —
 *  the old Triple omitted blobs/ entirely and underreported disk. */
internal data class DeviceStorageSizes(
    val modelsBytes: Long,
    val mediaBytes: Long,
    val databaseBytes: Long,
) {
    val totalBytes: Long get() = modelsBytes + mediaBytes + databaseBytes
}

/** Measure models/, media (blobs/ + audio/), and the WAL-mode DB
 *  trio. Blocking walk — callers run it on Dispatchers.IO. */
internal suspend fun measureDeviceStorage(
    context: android.content.Context,
): DeviceStorageSizes = withContext(Dispatchers.IO) {
    val files = context.filesDir
    fun dirSize(name: String): Long =
        File(files, name).walkTopDown().filter { it.isFile }.sumOf { it.length() }
    // The DB runs in WAL mode: count -wal/-shm too, or the
    // headline number lags reality by megabytes (device test).
    val databaseSize = listOf(
        "essencia.db",
        "essencia.db-wal",
        "essencia.db-shm",
    ).sumOf { File(files, it).length() }
    DeviceStorageSizes(
        modelsBytes = dirSize("models"),
        mediaBytes = dirSize("blobs") + dirSize("audio"),
        databaseBytes = databaseSize,
    )
}

@Composable
internal fun SettingsStoragePage(
    storage: DeviceStorageSizes?,
    core: CoreHandle?,
    trashCount: Int,
    onOpenTrash: () -> Unit,
    onDataChanged: () -> Unit = {},
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    val settingsScope = rememberCoroutineScope()
    val coreAvailable = core != null

    // Workspace backup (ADR-0036): SAF tree picker on first use, then
    // the persisted tree is reused one-tap. Mirrors the desktop flow
    // (in-progress badge, inert button, mono result, copyable error).
    var backupExporting by remember { mutableStateOf(false) }
    var backupResult by remember { mutableStateOf<BackupOutcome?>(null) }
    var backupError by remember { mutableStateOf<String?>(null) }
    // Backup import (ADR-0075): merge a backup.json back into the
    // workspace through the core's stamp-authority apply path.
    var backupImporting by remember { mutableStateOf(false) }
    var backupImportResult by remember { mutableStateOf<String?>(null) }
    var backupImportError by remember { mutableStateOf<String?>(null) }
    // Include-media switch (2026-12-14): persisted, default on.
    // The summary is the size preview under the switch; refreshed
    // on open and after each export/import (backfill/import change
    // what exists under blobs/).
    var backupIncludeMedia by remember {
        mutableStateOf(WorkspaceBackup.includeMedia(context))
    }
    var backupMediaSummary by remember {
        mutableStateOf<BackupMediaSummaryFfi?>(null)
    }
    var backupMediaTick by remember { mutableIntStateOf(0) }

    var startBackupImport: (Uri) -> Unit = {}
    // Saved-folder tracking (2026-12-23 handout): once a SAF folder is
    // stored, "Export backup" reuses it silently — the quiet
    // "Change backup folder" button below Export is the only switch.
    var hasSavedFolder by remember {
        mutableStateOf(WorkspaceBackup.savedTreeUri(context) != null)
    }

    // Folder pick (2026-12-14): a backup's media/ files are only
    // reachable through a tree grant — a single-file pick of
    // backup.json cannot read its sibling media folder.
    val backupImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri != null) {
            startBackupImport(uri)
        }
    }

    startBackupImport = { uri ->
        val currentCore = core
        if (currentCore != null) {
            backupImporting = true
            backupImportError = null
            backupImportResult = null
            settingsScope.launch {
                try {
                    val run = withContext(Dispatchers.IO) {
                        WorkspaceBackup.importBackup(context, currentCore, uri)
                    }
                    val counts = run.counts
                    val total = counts.captures + counts.trashedCaptures +
                        counts.tasks + counts.collections + counts.events
                    backupImportResult = buildString {
                        if (total == 0u) {
                            append("Already up to date. Nothing new to import")
                        } else {
                            append("Imported: ${counts.captures} captures")
                            if (counts.trashedCaptures > 0u) {
                                append(" · ${counts.trashedCaptures} trashed")
                            }
                            append(" · ${counts.tasks} tasks")
                            append(" · ${counts.collections} collections")
                            append(" · ${counts.events} events")
                        }
                        val media = run.media
                        if (!media.folderFound) {
                            append("\nNo media folder. Importing captures only.")
                        } else {
                            append("\nMedia: ${media.imported} files imported")
                            if (media.alreadyPresent > 0) {
                                append(" · ${media.alreadyPresent} already present")
                            }
                            if (media.failed > 0) {
                                append(" · ${media.failed} failed verification")
                            }
                            if (media.skipped > 0) {
                                append(" · ${media.skipped} skipped")
                            }
                        }
                    }
                    backupMediaTick++
                    onDataChanged()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    backupImportError = e.message ?: "backup import failed"
                } finally {
                    backupImporting = false
                }
            }
        }
    }

    var startBackupExport: (Uri) -> Unit = {}

    val backupTreeLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            } catch (e: Exception) {
                // One-shot grant still covers this export.
            }
            WorkspaceBackup.saveTreeUri(context, uri)
            hasSavedFolder = true
            startBackupExport(uri)
        }
    }

    startBackupExport = { treeUri ->
        val currentCore = core
        if (currentCore != null) {
            backupExporting = true
            backupError = null
            settingsScope.launch {
                try {
                    val outcome = withContext(Dispatchers.IO) {
                        WorkspaceBackup.export(
                            context,
                            currentCore,
                            treeUri,
                            backupIncludeMedia,
                        )
                    }
                    backupResult = outcome
                    backupMediaTick++
                } catch (e: CancellationException) {
                    throw e
                } catch (e: SecurityException) {
                    // Persisted grant revoked: forget the folder, re-pick.
                    WorkspaceBackup.clearTreeUri(context)
                    hasSavedFolder = false
                    backupTreeLauncher.launch(null)
                } catch (e: Exception) {
                    backupError = e.message ?: "backup export failed"
                } finally {
                    backupExporting = false
                }
            }
        }
    }

    // Media size preview under the backup switch; refreshed when
    // the core opens and after each export/import.
    LaunchedEffect(core, backupMediaTick) {
        val currentCore = core ?: return@LaunchedEffect
        backupMediaSummary = withContext(Dispatchers.IO) {
            runCatching {
                WorkspaceBackup.mediaSummary(context, currentCore)
            }.getOrNull()
        }
    }

    val backupMediaSummaryText: String? = backupMediaSummary?.let { summary ->
        if (summary.fileCount == 0u && summary.missingCount == 0u) {
            "No media files on this device yet."
        } else {
            buildString {
                append(
                    "${summary.fileCount} files · " +
                        "${formatBytes(summary.totalBytes.toLong())}.",
                )
                if (summary.missingCount > 0u) {
                    append(
                        " ${summary.missingCount} referenced " +
                            "files are missing on this device.",
                    )
                }
            }
        }
    }

    EssenciaCard(padding = EssenciaSpacing.md) {
        SettingsCardTitle("On this device")
        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
        val sizes = storage
        if (sizes == null) {
            Text(
                "Measuring…",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
        } else {
            SettingsStorageRow("Models", formatBytes(sizes.modelsBytes))
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaDivider()
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            SettingsStorageRow("Media", formatBytes(sizes.mediaBytes))
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaDivider()
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            SettingsStorageRow("Database", formatBytes(sizes.databaseBytes))
        }
    }
    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
    EssenciaCard(padding = EssenciaSpacing.md) {
        SettingsCardTitle("Backup")
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        SettingsCardDescription(
            "Export notes, tasks, and collections to backup.json. " +
                "Import merges changes and keeps local edits.",
        )
        if (backupExporting || backupImporting) {
            // Plain busy line only (2026-12-15): no yellow pill —
            // the disabled controls carry the state.
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Text(
                if (backupImporting) "Importing…" else "Exporting…",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
        SettingsSwitchSection(
            title = "Include images and voice",
            description = "Copy media files into media/. Off " +
                "exports text only." +
                (backupMediaSummaryText?.let { " $it" } ?: ""),
            checked = backupIncludeMedia,
            enabled = coreAvailable && !backupExporting && !backupImporting,
            onCheckedChange = { enabled ->
                backupIncludeMedia = enabled
                WorkspaceBackup.setIncludeMedia(context, enabled)
            },
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
        // Constant label (essencia-design-eng): busy state is the
        // plain status line above + disabled, never a text swap.
        EssenciaButton(
            label = "Export backup",
            modifier = Modifier.fillMaxWidth(),
            variant = EssenciaButtonVariant.Primary,
            enabled = coreAvailable && !backupExporting &&
                !backupImporting,
            onClick = {
                val saved = WorkspaceBackup.savedTreeUri(context)
                if (saved != null) {
                    startBackupExport(saved)
                } else {
                    backupTreeLauncher.launch(null)
                }
            },
        )
        if (hasSavedFolder) {
            // Quiet folder switch (2026-12-23 handout): re-picks the
            // SAF tree; the new pick replaces the stored one on save.
            // "location" (not "folder") keeps the strict STE100 gate:
            // the dictionary maps folder -> Collection, which would be
            // wrong for an OS directory.
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaButton(
                label = "Change backup location",
                modifier = Modifier.fillMaxWidth(),
                variant = EssenciaButtonVariant.Ghost,
                enabled = coreAvailable && !backupExporting && !backupImporting,
                onClick = { backupTreeLauncher.launch(null) },
            )
        }
        backupResult?.let { outcome ->
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            SettingsMonoPanel(
                "${outcome.folderName}\n" +
                    "${outcome.captureCount} captures · " +
                    "${outcome.taskCount} tasks · " +
                    "${outcome.collectionCount} collections · " +
                    "${outcome.eventCount} events\n" +
                    if (outcome.mediaIncluded) {
                        "Media: ${outcome.mediaCount} files · " +
                            "${formatBytes(outcome.mediaBytes)}" +
                            if (outcome.mediaMissing > 0) {
                                " · ${outcome.mediaMissing} missing"
                            } else {
                                ""
                            }
                    } else {
                        "Media: not included"
                    },
            )
        }
        // Floating global toasts (2026-12-15): pinned until dismissed.
        // Dismissal clears the owned error so a repeated identical
        // failure re-triggers the toast.
        LaunchedEffect(backupError) {
            backupError?.let { AppToasts.show(it) { backupError = null } }
        }
        LaunchedEffect(backupImportError) {
            backupImportError?.let { AppToasts.show(it) { backupImportError = null } }
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaDivider()
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaButton(
            label = "Import backup",
            modifier = Modifier.fillMaxWidth(),
            variant = EssenciaButtonVariant.Secondary,
            enabled = coreAvailable && !backupImporting &&
                !backupExporting,
            onClick = {
                backupImportLauncher.launch(null)
            },
        )
        backupImportResult?.let { result ->
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            SettingsMonoPanel(result)
        }
    }
    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
    EssenciaCard(padding = EssenciaSpacing.md) {
        SettingsCardTitle("Trash")
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        SettingsCardDescription(
            "Restore deleted captures or delete them permanently.",
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
        EssenciaButton(
            label = if (trashCount == 1) "Open trash (1 item)" else "Open trash ($trashCount items)",
            modifier = Modifier.fillMaxWidth(),
            variant = EssenciaButtonVariant.Secondary,
            onClick = onOpenTrash,
        )
    }
}
