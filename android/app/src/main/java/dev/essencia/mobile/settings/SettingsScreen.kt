package dev.essencia.mobile.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaSectionLabel
import dev.essencia.mobile.models.ModelRegistry
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_core.PairedDeviceFfi

/**
 * Settings drill-down (M1): Sync & pairing, Models, Storage, Trash
 * and About in one scroll. Every row shows real state read from the
 * core/registry/filesystem — no decorative placeholders.
 */
@Composable
fun SettingsScreen(
    core: CoreHandle?,
    deviceId: String?,
    transportReady: Boolean,
    trashCount: Int,
    onSyncNow: () -> Unit,
    onOpenPairing: () -> Unit,
    onOpenModels: () -> Unit,
    onOpenTrash: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    var peers by remember { mutableStateOf<List<PairedDeviceFfi>>(emptyList()) }
    var storage by remember { mutableStateOf<Triple<Long, Long, Long>?>(null) }

    LaunchedEffect(core) {
        if (core != null) {
            peers = withContext(Dispatchers.IO) {
                runCatching { core.pairedDevices() }.getOrDefault(emptyList())
            }
        }
        storage = withContext(Dispatchers.IO) {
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
            Triple(
                dirSize("models"),
                dirSize("audio"),
                databaseSize,
            )
        }
    }

    val registry = remember(context) { ModelRegistry(context) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        Text("Settings", fontSize = EssenciaTypeSizes.xl, color = colors.textDisplay)
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))

        EssenciaSectionLabel("SYNC")
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaCard {
            if (deviceId != null) {
                Text(
                    "This device",
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.body,
                )
                SelectionContainer {
                    Text(
                        deviceId,
                        color = colors.textMuted,
                        fontSize = EssenciaTypeSizes.caption,
                        fontFamily = FontFamily.Monospace,
                        style = TextStyle(fontFeatureSettings = "tnum"),
                    )
                }
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            }
            if (peers.isEmpty()) {
                Text(
                    "No paired devices yet. Pair this phone with your computer " +
                        "to sync notes and finished processing.",
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.small,
                )
            } else {
                for (peer in peers) {
                    Text(
                        peer.label.ifBlank { "Paired device" },
                        color = colors.textPrimary,
                        fontSize = EssenciaTypeSizes.body,
                    )
                    SelectionContainer {
                        Text(
                            peer.nodeId ?: peer.deviceId,
                            color = colors.textMuted,
                            fontSize = EssenciaTypeSizes.caption,
                            fontFamily = FontFamily.Monospace,
                            style = TextStyle(fontFeatureSettings = "tnum"),
                        )
                    }
                    Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                }
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaButton(
                label = "Sync now",
                modifier = Modifier.fillMaxWidth(),
                variant = EssenciaButtonVariant.Primary,
                enabled = transportReady && peers.any { it.nodeId != null },
                onClick = onSyncNow,
            )
            EssenciaButton(
                label = "Pair device",
                modifier = Modifier.fillMaxWidth(),
                variant = EssenciaButtonVariant.Secondary,
                enabled = transportReady,
                onClick = onOpenPairing,
            )
        }

        Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
        EssenciaSectionLabel("MODELS")
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaCard {
            Text(
                registry.benchSummary ?: "Engine check not run yet.",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
                fontFamily = FontFamily.Monospace,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaButton(
                label = "Open models",
                variant = EssenciaButtonVariant.Ghost,
                onClick = onOpenModels,
            )
        }

        Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
        EssenciaSectionLabel("STORAGE")
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaCard {
            val sizes = storage
            Text(
                if (sizes == null) {
                    "Measuring…"
                } else {
                    "Models ${formatBytes(sizes.first)} · Audio " +
                        "${formatBytes(sizes.second)} · Database " +
                        formatBytes(sizes.third)
                },
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
                fontFamily = FontFamily.Monospace,
                style = TextStyle(fontFeatureSettings = "tnum"),
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaButton(
                label = if (trashCount == 1) "Open trash (1 item)" else "Open trash ($trashCount items)",
                variant = EssenciaButtonVariant.Ghost,
                onClick = onOpenTrash,
            )
        }

        Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
        EssenciaSectionLabel("ABOUT")
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaCard {
            Text(
                "Essencia 0.1.0",
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
            )
            Text(
                "Development build. Local-first capture and sync — your notes " +
                    "stay on your devices; sync traffic is end-to-end encrypted.",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    bytes < 1024 * 1024 * 1024 -> "%.1f MB".format(bytes.toDouble() / (1024 * 1024))
    else -> "%.2f GB".format(bytes.toDouble() / (1024 * 1024 * 1024))
}
