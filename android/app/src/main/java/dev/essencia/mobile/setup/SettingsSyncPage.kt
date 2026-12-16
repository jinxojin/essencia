package dev.essencia.mobile.setup


import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import dev.essencia.mobile.components.AppToasts
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import uniffi.essencia_core.PairedDeviceFfi
import uniffi.essencia_core.SyncFailureFfi

@Composable
internal fun SettingsSyncPage(
    deviceId: String?,
    peers: List<PairedDeviceFfi>,
    transportReady: Boolean,
    onSyncNow: () -> Unit,
    onOpenPairing: () -> Unit,
    syncImages: Boolean = true,
    syncAudio: Boolean = true,
    onSyncImagesChange: (Boolean) -> Unit = {},
    onSyncAudioChange: (Boolean) -> Unit = {},
    allowRelay: Boolean = false,
    onAllowRelayChange: (Boolean) -> Unit = {},
    backgroundSync: Boolean = false,
    onBackgroundSyncChange: (Boolean) -> Unit = {},
    // Honest status (audit fix): prefs save/load failures and the
    // remembered failed-event list, both owned by SetupScreen.
    syncPrefsError: String? = null,
    syncFailures: List<SyncFailureFfi> = emptyList(),
    onClearSyncFailures: () -> Unit = {},
    // Dismissal clears the SetupScreen-owned error so an identical
    // failure repeating later shows the toast again.
    onSyncPrefsErrorDismiss: () -> Unit = {},
) {
    val colors = EssenciaTheme.colors

    // Floating global toast (2026-12-15): pinned until dismissed.
    // Dismissal clears the owned error so a repeated identical
    // failure re-triggers the toast.
    LaunchedEffect(syncPrefsError) {
        syncPrefsError?.let { AppToasts.show(it, onSyncPrefsErrorDismiss) }
    }

    if (deviceId != null) {
        EssenciaCard(padding = EssenciaSpacing.md) {
            SettingsCardTitle("This device")
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            SettingsMonoPanel(deviceId)
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
    }
    EssenciaCard(padding = EssenciaSpacing.md) {
        SettingsCardTitle("Paired devices")
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        if (peers.isEmpty()) {
            SettingsCardDescription(
                "No paired devices yet. Pair this phone with " +
                    "your computer to sync notes and finished " +
                    "processing.",
            )
        } else {
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            peers.forEachIndexed { index, peer ->
                if (index > 0) {
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    EssenciaDivider()
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                }
                Text(
                    peer.label.ifBlank { "Paired device" },
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.body,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                SelectionContainer {
                    Text(
                        peer.nodeId ?: peer.deviceId,
                        color = colors.textSecondary,
                        fontSize = EssenciaTypeSizes.caption,
                        fontFamily = FontFamily.Monospace,
                        style = TextStyle(fontFeatureSettings = "tnum"),
                    )
                }
            }
        }
    }
    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
    EssenciaCard(padding = EssenciaSpacing.md) {
        SettingsCardTitle("Media sync")
        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
        SettingsSwitchSection(
            title = "Sync pictures",
            description = "Send and receive picture blobs with " +
                "paired devices. Turning this off keeps captures " +
                "and lets synced pictures arrive on the next " +
                "sync after it is back on.",
            checked = syncImages,
            onCheckedChange = onSyncImagesChange,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaDivider()
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        SettingsSwitchSection(
            title = "Sync voice memos",
            description = "Send and receive voice memo audio " +
                "with paired devices. Turning this off keeps " +
                "recordings local until it is back on.",
            checked = syncAudio,
            onCheckedChange = onSyncAudioChange,
        )
    }
    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
    EssenciaCard(padding = EssenciaSpacing.md) {
        SettingsCardTitle("Connection")
        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
        SettingsSwitchSection(
            title = "Allow relay (VPN & 5G)",
            description = "Reach paired devices over the internet " +
                "when you are on a VPN or mobile data, not just the " +
                "same Wi-Fi. Off by default; sync stays encrypted " +
                "and only paired devices can connect.",
            checked = allowRelay,
            onCheckedChange = onAllowRelayChange,
        )
    }
    if (syncFailures.isNotEmpty()) {
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        EssenciaCard(padding = EssenciaSpacing.md) {
            SettingsCardTitle("Sync problems")
            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
            SettingsCardDescription(
                "Some synced notes could not be applied and were " +
                    "skipped. They are remembered here so nothing " +
                    "is lost silently; skipped events are not " +
                    "retried automatically.",
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            SettingsMonoPanel(
                syncFailures.joinToString("\n") { failure ->
                    "${failure.eventId.take(8)}… ${failure.reason}"
                },
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaButton(
                label = "Clear list",
                modifier = Modifier.fillMaxWidth(),
                variant = EssenciaButtonVariant.Secondary,
                onClick = onClearSyncFailures,
            )
        }
    }
    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
    EssenciaCard(padding = EssenciaSpacing.md) {
        SettingsCardTitle("Background sync")
        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
        SettingsSwitchSection(
            title = "Background Wi-Fi sync",
            description = "Syncs over Wi-Fi about every 15 minutes " +
                "even when Essencia is closed, so paired devices " +
                "stay up to date without opening the app. Off by " +
                "default; uses a little more battery.",
            checked = backgroundSync,
            onCheckedChange = onBackgroundSyncChange,
        )
    }
    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
    EssenciaCard(padding = EssenciaSpacing.md) {
        EssenciaButton(
            label = "Sync now",
            modifier = Modifier.fillMaxWidth(),
            variant = EssenciaButtonVariant.Primary,
            enabled = transportReady && peers.any { it.nodeId != null },
            onClick = onSyncNow,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        EssenciaButton(
            label = "Pair device",
            modifier = Modifier.fillMaxWidth(),
            variant = EssenciaButtonVariant.Secondary,
            enabled = transportReady,
            onClick = onOpenPairing,
        )
    }
}
