package dev.essencia.mobile.setup

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import dev.essencia.mobile.components.AppToasts
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.sync.BackgroundSyncScheduler
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_core.PairedDeviceFfi
import uniffi.essencia_core.SyncFailureFfi
import uniffi.essencia_mobile.TransportHandle

@Composable
internal fun SettingsSyncPage(
    core: CoreHandle?,
    deviceId: String?,
    transport: TransportHandle?,
    peers: List<PairedDeviceFfi>,
    onSyncNow: () -> Unit,
    onOpenPairing: () -> Unit,
    onDataChanged: () -> Unit = {},
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    val settingsScope = rememberCoroutineScope()
    val transportReady = transport != null

    // Vault-synced media-sync toggles (default on): loaded from the
    // core singleton so both devices show the converged values.
    var syncImagesPref by remember { mutableStateOf(true) }
    var syncAudioPref by remember { mutableStateOf(true) }
    // Opt-in iroh relay for VPN / 5G sync (default OFF, synced):
    // flips rebind dials immediately and restart the foreground
    // listener when one is running.
    var allowRelayPref by remember { mutableStateOf(false) }
    // Honest sync-settings status (audit fix): save/load failures
    // surface instead of swallowing, plus the remembered
    // failed-sync-event list for Settings > Sync.
    var syncPrefsError by remember { mutableStateOf<String?>(null) }
    var syncFailures by remember { mutableStateOf<List<SyncFailureFfi>>(emptyList()) }

    // Opt-in periodic background Wi-Fi sync (default OFF): persisted
    // locally (device choice, not synced) and re-scheduled on every
    // Settings open so a reboot cannot silently drop the opt-in.
    var backgroundSync by remember {
        mutableStateOf(BackgroundSyncScheduler.isEnabled(context))
    }
    LaunchedEffect(Unit) {
        if (backgroundSync) {
            BackgroundSyncScheduler.schedule(context)
        }
    }

    fun setSyncPrefs(syncImages: Boolean, syncAudio: Boolean, allowRelay: Boolean) {
        val currentCore = core ?: return
        val previousImages = syncImagesPref
        val previousAudio = syncAudioPref
        val previousRelay = allowRelayPref
        syncImagesPref = syncImages
        syncAudioPref = syncAudio
        allowRelayPref = allowRelay
        settingsScope.launch {
            syncPrefsError = null
            try {
                withContext(Dispatchers.IO) {
                    currentCore.setSyncPrefs(syncImages, syncAudio, allowRelay)
                    if (allowRelay != previousRelay) {
                        // Rebind with the new preset right away: the
                        // foreground listener (when running) restarts
                        // in place; the next dial reads the prefs too.
                        // A restart failure must not lie about the
                        // toggle: the setting DID save, so keep it on
                        // and say the listener picks it up next start.
                        runCatching {
                            transport?.restartLanListenerIfRunning(
                                File(context.filesDir, "blobs").absolutePath,
                            )
                        }.exceptionOrNull()?.let { restartError ->
                            syncPrefsError = "Relay setting saved, but " +
                                "the listener could not restart with it " +
                                "(${restartError.message ?: "error"}). It " +
                                "applies the next time the listener starts."
                        }
                    }
                }
                // A prefs write is a user write: the scaffold's
                // data-changed hook schedules the silent auto-sync,
                // and the post-batch blob phase applies the new
                // filter in that same session.
                onDataChanged()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                syncImagesPref = previousImages
                syncAudioPref = previousAudio
                allowRelayPref = previousRelay
                syncPrefsError = "Sync settings could not be saved " +
                    "(${e.message ?: "error"}). Showing the previous values."
            }
        }
    }

    fun clearSyncFailures() {
        val currentCore = core ?: return
        settingsScope.launch {
            try {
                withContext(Dispatchers.IO) { currentCore.clearSyncFailures() }
                syncFailures = emptyList()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                syncPrefsError = "Could not clear the sync problems " +
                    "list (${e.message ?: "error"})."
            }
        }
    }

    LaunchedEffect(core) {
        if (core != null) {
            try {
                val prefs = withContext(Dispatchers.IO) { core.getSyncPrefs() }
                syncImagesPref = prefs.syncImages
                syncAudioPref = prefs.syncAudio
                allowRelayPref = prefs.allowRelay
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                syncPrefsError = "Sync settings could not be loaded " +
                    "(${e.message ?: "error"}) — showing defaults."
            }
            syncFailures = withContext(Dispatchers.IO) {
                runCatching { core.syncFailures() }.getOrDefault(emptyList())
            }
        }
    }

    // Floating global toast (2026-12-15): pinned until dismissed.
    // Dismissal clears the owned error so a repeated identical
    // failure re-triggers the toast.
    LaunchedEffect(syncPrefsError) {
        syncPrefsError?.let { AppToasts.show(it) { syncPrefsError = null } }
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
        SettingsCardDescription(
            "Unpairing does not revoke a device's vault key — it keeps " +
                "its copy. After a reinstall, this phone's key returns " +
                "only by re-pairing with a paired device.",
        )
        if (peers.isEmpty()) {
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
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
            checked = syncImagesPref,
            onCheckedChange = { setSyncPrefs(it, syncAudioPref, allowRelayPref) },
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaDivider()
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        SettingsSwitchSection(
            title = "Sync voice memos",
            description = "Send and receive voice memo audio " +
                "with paired devices. Turning this off keeps " +
                "recordings local until it is back on.",
            checked = syncAudioPref,
            onCheckedChange = { setSyncPrefs(syncImagesPref, it, allowRelayPref) },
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
            checked = allowRelayPref,
            onCheckedChange = { setSyncPrefs(syncImagesPref, syncAudioPref, it) },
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
                onClick = { clearSyncFailures() },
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
            onCheckedChange = { enabled ->
                backgroundSync = enabled
                BackgroundSyncScheduler.setEnabled(context, enabled)
            },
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
