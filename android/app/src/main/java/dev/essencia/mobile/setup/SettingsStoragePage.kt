package dev.essencia.mobile.setup

import android.net.Uri

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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

@Composable
internal fun SettingsStoragePage(
    storage: Triple<Long, Long, Long>?,
    backupExporting: Boolean,
    backupImporting: Boolean,
    backupResult: BackupOutcome?,
    backupError: String?,
    backupImportResult: String?,
    backupImportError: String?,
    coreAvailable: Boolean,
    trashCount: Int,
    onOpenTrash: () -> Unit,
    onExportBackup: (Uri) -> Unit,
    onPickBackupFolder: () -> Unit,
    onImportBackup: () -> Unit,
    backupIncludeMedia: Boolean = true,
    onBackupIncludeMediaChange: (Boolean) -> Unit = {},
    backupMediaSummaryText: String? = null,
    // Dismissal clears the SetupScreen-owned errors so an identical
    // failure repeating later shows the toast again.
    onBackupErrorDismiss: () -> Unit = {},
    onBackupImportErrorDismiss: () -> Unit = {},
) {
    val colors = EssenciaTheme.colors
val context = LocalContext.current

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
            SettingsStorageRow("Models", formatBytes(sizes.first))
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaDivider()
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            SettingsStorageRow("Audio", formatBytes(sizes.second))
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaDivider()
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            SettingsStorageRow("Database", formatBytes(sizes.third))
        }
    }
    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
    EssenciaCard(padding = EssenciaSpacing.md) {
        SettingsCardTitle("Backup")
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        SettingsCardDescription(
            "Export every capture, task, and collection to a " +
                "folder with Markdown notes and a lossless backup.json. " +
                "With media on below, image and voice files ride " +
                "along under media/ so an import restores them too. " +
                "Import merges a backup folder back in — newer local " +
                "changes win, nothing is deleted.",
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
            description = "Copy image and voice files into the " +
                "backup folder under media/. Off exports text " +
                "only — imported notes keep transcripts and " +
                "captions but have no pictures or playable audio." +
                (backupMediaSummaryText?.let { " $it" } ?: ""),
            checked = backupIncludeMedia,
            enabled = coreAvailable && !backupExporting && !backupImporting,
            onCheckedChange = onBackupIncludeMediaChange,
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
                    onExportBackup(saved)
                } else {
                    onPickBackupFolder()
                }
            },
        )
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
            backupError?.let { AppToasts.show(it, onBackupErrorDismiss) }
        }
        LaunchedEffect(backupImportError) {
            backupImportError?.let { AppToasts.show(it, onBackupImportErrorDismiss) }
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
                onImportBackup()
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
            if (trashCount == 1) {
                "1 deleted capture. Restore it or delete it forever."
            } else {
                "$trashCount deleted captures. Restore them or delete them forever."
            },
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
