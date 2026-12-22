package dev.essencia.mobile.onboarding

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.essencia.mobile.components.AppToasts
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.setup.SettingsCardDescription
import dev.essencia.mobile.setup.SettingsCardTitle
import dev.essencia.mobile.setup.SettingsMonoPanel
import dev.essencia.mobile.setup.WorkspaceBackup
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_core.PairedDeviceFfi

/**
 * Step 3 — Sync (ADR-0108 phase 4): the one Primary action is pairing
 * ("Pair with desktop or phone" opens the scaffold's PairingScreen above
 * this surface; Back lands here again on the same step). The live status
 * card reads only real state — the core's paired-device list (re-probed
 * on ON_RESUME and after the pairing swap) and the workspace capture
 * count — flipping the CTA to Continue once a peer exists. No invented
 * syncing phase: the sync service publishes progress to its notification
 * only, so the card honestly shows Waiting / Connected. "Restore from
 * backup file" reuses the existing SAF backup import (Ghost when paired,
 * Secondary while unpaired), and a quiet Ghost "Skip for now" keeps Step
 * 4 reachable without a peer.
 */
@Composable
internal fun OnboardingSyncStep(
    core: CoreHandle,
    notesCount: Int,
    onOpenPairing: () -> Unit,
    onDataChanged: () -> Unit,
    onContinue: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // ON_RESUME re-probe: returning from the pairing swap or from system
    // surfaces re-reads the live paired-device list.
    var resumeTick by remember { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) resumeTick++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var peers by remember { mutableStateOf<List<PairedDeviceFfi>?>(null) }
    LaunchedEffect(core, resumeTick) {
        peers = withContext(Dispatchers.IO) {
            runCatching { core.pairedDevices() }.getOrNull()
        }
    }
    val paired = peers?.isNotEmpty() == true

    // Backup restore: same folder-pick + core merge as Settings > Storage
    // (WorkspaceBackup.importBackup), result inline, failure as a toast.
    var importing by remember { mutableStateOf(false) }
    var importResult by remember { mutableStateOf<String?>(null) }
    var importError by remember { mutableStateOf<String?>(null) }
    var startImport: (Uri) -> Unit = {}
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri != null) startImport(uri)
    }
    startImport = { uri ->
        importing = true
        importError = null
        importResult = null
        scope.launch {
            try {
                val run = withContext(Dispatchers.IO) {
                    WorkspaceBackup.importBackup(context, core, uri)
                }
                val counts = run.counts
                val total = counts.captures + counts.trashedCaptures +
                    counts.tasks + counts.collections + counts.events
                importResult = if (total == 0u) {
                    "Already up to date — nothing new to import."
                } else {
                    "Imported ${counts.captures} captures · " +
                        "${counts.tasks} tasks · ${counts.collections} collections."
                }
                onDataChanged()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                importError = e.message ?: "backup import failed"
            } finally {
                importing = false
            }
        }
    }
    LaunchedEffect(importError) {
        importError?.let { AppToasts.notify(context, it) }
    }

    SettingsCardTitle("Sync")
    Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
    SettingsCardDescription(
        "Pair your desktop or another phone — captures and finished " +
            "processing sync end-to-end encrypted.",
    )
    Spacer(modifier = Modifier.height(EssenciaSpacing.smd))

    EssenciaCard(padding = EssenciaSpacing.md) {
        Text(
            text = "${peers?.size ?: "—"} paired · $notesCount captures",
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.small,
            fontFamily = FontFamily.Monospace,
            style = TextStyle(fontFeatureSettings = "tnum"),
            maxLines = 1,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        Text(
            text = when {
                peers == null -> "Could not check paired devices."
                paired -> "Connected — $notesCount captures live in this vault."
                else -> "Waiting — pair a device to start syncing."
            },
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.small,
        )
    }

    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
    if (paired) {
        EssenciaButton(
            label = "Continue",
            modifier = Modifier.fillMaxWidth(),
            variant = EssenciaButtonVariant.Primary,
            onClick = onContinue,
        )
    } else {
        EssenciaButton(
            label = "Pair with desktop or phone",
            modifier = Modifier.fillMaxWidth(),
            variant = EssenciaButtonVariant.Primary,
            onClick = onOpenPairing,
        )
    }
    Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
    // Backup restore is a quiet alternate path — promoted to Secondary
    // while unpaired so it reads as a real option next to Pair.
    EssenciaButton(
        label = if (importing) "Importing…" else "Restore from backup file",
        modifier = Modifier.fillMaxWidth(),
        variant = if (paired) EssenciaButtonVariant.Ghost else EssenciaButtonVariant.Secondary,
        enabled = !importing,
        onClick = { importLauncher.launch(null) },
    )
    // Step 4 must stay reachable without pairing (ADR-0108 phase 4 fix):
    // the quiet escape hatch only appears while no peer exists.
    if (!paired) {
        Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
        EssenciaButton(
            label = "Skip for now",
            modifier = Modifier.fillMaxWidth(),
            variant = EssenciaButtonVariant.Ghost,
            onClick = onContinue,
        )
    }
    importResult?.let { result ->
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        SettingsMonoPanel(result)
    }
}