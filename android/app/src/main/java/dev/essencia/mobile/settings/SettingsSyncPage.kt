package dev.essencia.mobile.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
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
import dev.essencia.mobile.components.EssenciaChevronToggle
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.PicaMascotPose
import dev.essencia.mobile.sync.BackgroundSyncScheduler
import dev.essencia.mobile.sync.SyncStateHolder
import dev.essencia.mobile.theme.EssenciaIcons
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import dev.essencia.mobile.theme.UiIcon
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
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
    // Vault-key recovery/rotation (ADR-0110 §6.3): scaffold-owned
    // adopt/persist operations; null hides the Vault key group.
    vaultActions: VaultKeyActions? = null,
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    val settingsScope = rememberCoroutineScope()
    val transportReady = transport != null

    // Vault-key flows (ADR-0110 §6.3): one active sheet at a
    // time; vaultBusy gates the group buttons while a flow works.
    // localPeers mirrors the scaffold's paired list so the rotation's
    // device removal shows immediately (the handle does not change,
    // so the scaffold's own reload cannot fire).
    var vaultSheet by remember { mutableStateOf<String?>(null) }
    var vaultBusy by remember { mutableStateOf(false) }
    var localPeers by remember(peers) { mutableStateOf(peers) }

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
    // F2 readout (Slice 7a): the persistent last-sync outcome — loaded
    // once on open (the small prefs file is already warm, same pattern
    // as the background-sync toggle below) and refreshed live while the
    // page stays composed.
    var lastSyncOutcome by remember {
        mutableStateOf(runCatching { SyncStateHolder.lastOutcome(context) }.getOrNull())
    }
    DisposableEffect(Unit) {
        SyncStateHolder.setOutcomeListener { lastSyncOutcome = it }
        onDispose { SyncStateHolder.setOutcomeListener(null) }
    }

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
        headerTrailing = if (localPeers.isNotEmpty()) {
            { AdwStatusChip("${localPeers.size} paired") }
        } else {
            null
        },
    ) {
        if (localPeers.isEmpty()) {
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
            lastSyncOutcome?.let { outcome ->
                EssenciaDivider()
                LastSyncOutcomeRow(outcome)
            }
        } else {
            localPeers.forEachIndexed { index, peer ->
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
            // F2 readout (Slice 7a): the last sync outcome sits inside
            // the Paired devices group, above the Sync now row.
            lastSyncOutcome?.let { outcome ->
                EssenciaDivider()
                LastSyncOutcomeRow(outcome)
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
                        enabled = transportReady && localPeers.any { it.nodeId != null },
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
            title = "Sync audio",
            subtitle = "Voice notes and Tapes.",
            checked = syncAudioPref,
            onCheckedChange = { setSyncPrefs(syncImagesPref, it, allowRelayPref) },
        )
        EssenciaDivider()
        AdwSwitchRow(
            title = "Allow relay (VPN & 5G)",
            subtitle = "Encrypted relay for VPN or mobile data.",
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
    if (core != null && vaultActions != null) {
        Spacer(modifier = Modifier.height(EssenciaSpacing.mlg))
        AdwPreferencesGroup(title = "Vault key") {
            AdwActionRow(
                title = "Export key",
                subtitle = "Save an encrypted key file offline.",
                trailing = {
                    AdwButton(
                        label = "Export",
                        variant = EssenciaButtonVariant.Secondary,
                        enabled = !vaultBusy,
                        onClick = { vaultSheet = "export" },
                    )
                },
            )
            EssenciaDivider()
            AdwActionRow(
                title = "Restore key",
                subtitle = "Load a saved key file.",
                trailing = {
                    AdwButton(
                        label = "Restore",
                        variant = EssenciaButtonVariant.Secondary,
                        enabled = !vaultBusy,
                        onClick = { vaultSheet = "restore" },
                    )
                },
            )
            EssenciaDivider()
            AdwActionRow(
                title = "Rotate key",
                subtitle = "Create a new key and unpair other devices.",
                trailing = {
                    AdwButton(
                        label = "Rotate",
                        variant = EssenciaButtonVariant.Secondary,
                        enabled = !vaultBusy,
                        onClick = { vaultSheet = "rotate" },
                    )
                },
            )
        }
        VaultKeyExportFlow(
            vaultActions = vaultActions,
            deviceId = deviceId,
            active = vaultSheet == "export",
            onClose = { vaultSheet = null },
            onBusyChange = { vaultBusy = it },
            onNotice = { AppToasts.notify(context, it) },
            onError = { AppToasts.show(it) { } },
        )
        VaultKeyRestoreFlow(
            core = core,
            vaultActions = vaultActions,
            active = vaultSheet == "restore",
            onClose = { vaultSheet = null },
            onBusyChange = { vaultBusy = it },
            onNotice = { AppToasts.notify(context, it) },
            onError = { AppToasts.show(it) { } },
            onRestored = { onDataChanged() },
        )
        VaultKeyRotateFlow(
            core = core,
            vaultActions = vaultActions,
            active = vaultSheet == "rotate",
            onClose = { vaultSheet = null },
            onBusyChange = { vaultBusy = it },
            onRotated = {
                // Rotation removed every paired device in place; the
                // handle did not change, so reload the list here.
                settingsScope.launch {
                    localPeers = withContext(Dispatchers.IO) {
                        runCatching { core.pairedDevices() }.getOrDefault(emptyList())
                    }
                }
            },
            onOfferExport = { vaultSheet = "export" },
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
                            copyTextToClipboard(
                                context = context,
                                label = "Essencia Device ID",
                                text = deviceId,
                                toastMessage = "Device ID copied.",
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

/**
 * F2 readout row (Slice 7a, Adwaita polish 2026-12-28): a calm status
 * row inside the Paired devices boxed group — "Last sync" label, the
 * concise sanitized summary, and the monospace tabular timestamp.
 * Wrapped in [AdwRowContainer] so padding matches the Sync now / Pair
 * device rows. Failure stays restrained: the concise "Failed ·"
 * summary in the palette's secondary text, never bright error text;
 * a later successful sync replaces the record and the row reads plain.
 */
@Composable
private fun LastSyncOutcomeRow(outcome: SyncStateHolder.LastSyncOutcome) {
    val colors = EssenciaTheme.colors
    // Truncation recovery (2026-12-28 on-device handout): a long
    // failure summary clips unreadably ("Failed · No addre…") — detect
    // the clip and offer the Adw chevron that expands the full message.
    // No "Last sync" label (2026-12-28 on-device handout): the status
    // word plus the stamp already say what and when — the label only
    // squeezed the summary.
    var truncated by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    AdwRowContainer {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SelectionContainer(modifier = Modifier.weight(1f)) {
                Text(
                    text = outcome.summary,
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.body,
                    maxLines = if (expanded) Int.MAX_VALUE else 1,
                    overflow = TextOverflow.Ellipsis,
                    onTextLayout = { layout ->
                        truncated = layout.didOverflowHeight || layout.didOverflowWidth
                    },
                )
            }
            // The chevron stays while expanded (the re-measured full
            // text no longer overflows) so the row can collapse again.
            if (truncated || expanded) {
                EssenciaChevronToggle(
                    expanded = expanded,
                    contentDescription =
                        if (expanded) "Collapse last sync" else "Expand last sync",
                    onToggle = { expanded = !expanded },
                )
            }
            Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
            Text(
                text = formatLastSyncStamp(outcome.timestampMs),
                color = colors.textMuted,
                fontSize = EssenciaTypeSizes.caption,
                fontFamily = FontFamily.Monospace,
                style = TextStyle(fontFeatureSettings = "tnum"),
                maxLines = 1,
            )
        }
    }
}

private val lastSyncStampFormatter: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ENGLISH)

private fun formatLastSyncStamp(timestampMs: Long): String =
    lastSyncStampFormatter.format(
        Instant.ofEpochMilli(timestampMs).atZone(ZoneId.systemDefault()),
    )
