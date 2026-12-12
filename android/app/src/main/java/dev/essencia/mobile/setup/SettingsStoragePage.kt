package dev.essencia.mobile.setup

import android.net.Uri

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import dev.essencia.mobile.components.EssenciaAiBadge
import dev.essencia.mobile.components.EssenciaBanner
import dev.essencia.mobile.components.EssenciaBannerTone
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
) {
    val colors = EssenciaTheme.colors
val context = LocalContext.current

    EssenciaCard(padding = EssenciaSpacing.lg) {
        SettingsCardTitle("On this device")
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        val sizes = storage
        if (sizes == null) {
            Text(
                "Measuring…",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
        } else {
            SettingsStorageRow("Models", formatBytes(sizes.first))
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            EssenciaDivider()
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            SettingsStorageRow("Audio", formatBytes(sizes.second))
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            EssenciaDivider()
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            SettingsStorageRow("Database", formatBytes(sizes.third))
        }
    }
    Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
    EssenciaCard(padding = EssenciaSpacing.lg) {
        SettingsCardTitle("Backup")
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        SettingsCardDescription(
            "Export every capture, task, and collection to a " +
                "folder with Markdown notes and a lossless backup.json. " +
                "Import merges a backup.json back in — newer local " +
                "changes win, nothing is deleted.",
        )
        if (backupExporting || backupImporting) {
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaAiBadge(
                if (backupImporting) "IMPORTING" else "EXPORTING",
            )
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
        EssenciaButton(
            label = if (backupExporting) {
                "Exporting…"
            } else {
                "Export backup"
            },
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
                    "${outcome.eventCount} events",
            )
        }
        backupError?.let { msg ->
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            EssenciaBanner(
                message = msg,
                tone = EssenciaBannerTone.Error,
            )
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        EssenciaDivider()
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        EssenciaButton(
            label = if (backupImporting) {
                "Importing…"
            } else {
                "Import backup"
            },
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
        backupImportError?.let { msg ->
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            EssenciaBanner(
                message = msg,
                tone = EssenciaBannerTone.Error,
            )
        }
    }
    Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
    EssenciaCard(padding = EssenciaSpacing.lg) {
        SettingsCardTitle("Trash")
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        SettingsCardDescription(
            if (trashCount == 1) {
                "1 deleted capture. Restore it or delete it forever."
            } else {
                "$trashCount deleted captures. Restore them or delete them forever."
            },
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
        EssenciaButton(
            label = if (trashCount == 1) "Open trash (1 item)" else "Open trash ($trashCount items)",
            modifier = Modifier.fillMaxWidth(),
            variant = EssenciaButtonVariant.Secondary,
            onClick = onOpenTrash,
        )
    }
}
