package dev.essencia.mobile.setup

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.essencia.mobile.components.AdwActionRow
import dev.essencia.mobile.components.AdwButton
import dev.essencia.mobile.components.AdwIconButton
import dev.essencia.mobile.components.AdwPreferencesGroup
import dev.essencia.mobile.components.AdwPropertyRow
import dev.essencia.mobile.components.AdwRowContainer
import dev.essencia.mobile.components.AdwStatusChip
import dev.essencia.mobile.components.AdwStatusRow
import dev.essencia.mobile.components.AdwSwitchRow
import dev.essencia.mobile.components.AppToasts
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.PicaMascotPose
import dev.essencia.mobile.sync.BackgroundSyncScheduler
import dev.essencia.mobile.theme.EssenciaIcons
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.UiIcon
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
                    "(${e.message ?: "error"}). Showing defaults."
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

    AdwPreferencesGroup(
        title = "Paired devices",
        headerTrailing = if (peers.isNotEmpty()) {
            { AdwStatusChip("${peers.size} paired") }
        } else {
            null
        },
    ) {
        if (peers.isEmpty()) {
            AdwStatusRow(
                pose = PicaMascotPose.Sync,
                title = "No paired devices",
                body = "Pair a device to sync encrypted notes.",
            )
            EssenciaDivider()
            AdwRowContainer {
                AdwButton(
                    label = "Pair device",
                    modifier = Modifier.fillMaxWidth(),
                    variant = EssenciaButtonVariant.Primary,
                    enabled = transportReady,
                    onClick = onOpenPairing,
                )
            }
        } else {
            peers.forEachIndexed { index, peer ->
                if (index > 0) EssenciaDivider()
                AdwActionRow(
                    title = peer.label.ifBlank { "Paired device" },
                    subtitle = peer.nodeId ?: peer.deviceId,
                    leading = {
                        Icon(
                            painter = EssenciaIcons.painter(UiIcon.Sync),
                            contentDescription = null,
                            tint = colors.textSecondary,
                            modifier = Modifier.size(18.dp),
                        )
                    },
                )
            }
            EssenciaDivider()
            AdwRowContainer {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                ) {
                    AdwButton(
                        label = "Sync now",
                        modifier = Modifier.weight(1f),
                        variant = EssenciaButtonVariant.Primary,
                        enabled = transportReady && peers.any { it.nodeId != null },
                        onClick = onSyncNow,
                    )
                    AdwButton(
                        label = "Pair device",
                        modifier = Modifier.weight(1f),
                        variant = EssenciaButtonVariant.Secondary,
                        enabled = transportReady,
                        onClick = onOpenPairing,
                    )
                }
            }
        }
    }
    Spacer(modifier = Modifier.height(EssenciaSpacing.mlg))
    AdwPreferencesGroup(title = "Sync options") {
        AdwSwitchRow(
            title = "Sync images",
            checked = syncImagesPref,
            onCheckedChange = { setSyncPrefs(it, syncAudioPref, allowRelayPref) },
        )
        EssenciaDivider()
        AdwSwitchRow(
            title = "Sync voice",
            checked = syncAudioPref,
            onCheckedChange = { setSyncPrefs(syncImagesPref, it, allowRelayPref) },
        )
        EssenciaDivider()
        AdwSwitchRow(
            title = "Allow relay (VPN & 5G)",
            subtitle = "Encrypted · paired devices only.",
            checked = allowRelayPref,
            onCheckedChange = { setSyncPrefs(syncImagesPref, syncAudioPref, it) },
        )
        EssenciaDivider()
        AdwSwitchRow(
            title = "Background Wi-Fi sync",
            subtitle = "Every 15 minutes · uses more battery.",
            checked = backgroundSync,
            onCheckedChange = { enabled ->
                backgroundSync = enabled
                BackgroundSyncScheduler.setEnabled(context, enabled)
            },
        )
    }
    if (deviceId != null) {
        Spacer(modifier = Modifier.height(EssenciaSpacing.mlg))
        AdwPreferencesGroup(title = "This device") {
            AdwPropertyRow(
                label = "Device ID",
                value = deviceId,
                mono = true,
                trailing = {
                    AdwIconButton(
                        icon = UiIcon.Copy,
                        contentDescription = "Copy device ID",
                        onClick = {
                            context.getSystemService(ClipboardManager::class.java)
                                ?.setPrimaryClip(
                                    ClipData.newPlainText("Essencia Device ID", deviceId),
                                )
                            AppToasts.notify(
                                context = context,
                                text = "Device ID copied.",
                                showCopy = false,
                            )
                        },
                    )
                },
            )
        }
    }
    if (syncFailures.isNotEmpty()) {
        Spacer(modifier = Modifier.height(EssenciaSpacing.mlg))
        AdwPreferencesGroup(
            title = "Sync problems",
            description = "Skipped events are not retried automatically.",
        ) {
            AdwRowContainer {
                SettingsMonoPanel(
                    syncFailures.joinToString("\n") { failure ->
                        "${failure.eventId.take(8)}… ${failure.reason}"
                    },
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                AdwButton(
                    label = "Clear list",
                    modifier = Modifier.fillMaxWidth(),
                    variant = EssenciaButtonVariant.Secondary,
                    onClick = { clearSyncFailures() },
                )
            }
        }
    }
}
