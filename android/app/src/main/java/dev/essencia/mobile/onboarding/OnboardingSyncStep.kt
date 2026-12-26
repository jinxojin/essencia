package dev.essencia.mobile.onboarding

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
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
import dev.essencia.mobile.components.AdwBoxedList
import dev.essencia.mobile.components.AdwButton
import dev.essencia.mobile.components.AdwRowContainer
import dev.essencia.mobile.components.AppToasts
import dev.essencia.mobile.components.EssenciaButtonVariant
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
 * Step 3 — Sync or Import from backup file (ADR-0108 phase 4, renamed
 * 2026-12-23 per maintainer capture; the 2026-12-22 polish renamed it
 * from "Sync or Backup"):
 * the one Primary action is pairing ("Pair with desktop or phone" opens
 * the scaffold's PairingScreen above this surface; Back lands here again
 * on the same step). The live status card reads only real state — the
 * core's paired-device list (re-probed on ON_RESUME and after the
 * pairing swap) and the workspace capture count — flipping the CTA to
 * Continue once a peer exists. No invented syncing phase: the sync
 * service publishes progress to its notification only, so the card
 * honestly shows Waiting / Connected. "Import Backup" reuses the
 * existing SAF backup import as the equal-weight Secondary half of
 * the action row (2026-12-22 maintainer request — side-by-side Pair
 * + Import Backup, shorter labels; backup is a real path, not a
 * paired-only afterthought). The step's Continue action floats in the
 * shell's pinned bottom CTA (2026-12-22): published through [onCta]
 * whenever the step can advance — once paired, or on revisit with no
 * paired device (the shell Skip stays the first-launch path when
 * unpaired).
 */
@Composable
internal fun OnboardingSyncStep(
    core: CoreHandle,
    notesCount: Int,
    revisit: Boolean,
    onOpenPairing: () -> Unit,
    onDataChanged: () -> Unit,
    onContinue: () -> Unit,
    /** Publishes this step's floating-CTA spec (2026-12-22: the Continue
      *  moved to the shell's pinned bottom button; the advance gate stays
      *  here — paired, or revisit-without-pair). */
    onCta: (OnboardingCta?) -> Unit,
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

    // Tri-state probe (2026-12-22 polish): peersLoaded/peersLoadFailed
    // separate "not checked yet" from "check failed" — the error line
    // never flashes before the IO finishes.
    var peers by remember { mutableStateOf<List<PairedDeviceFfi>>(emptyList()) }
    var peersLoaded by remember { mutableStateOf(false) }
    var peersLoadFailed by remember { mutableStateOf(false) }
    LaunchedEffect(core, resumeTick) {
        val result = withContext(Dispatchers.IO) {
            runCatching { core.pairedDevices() }
        }
        result.onSuccess { list ->
            peers = list
            peersLoaded = true
            peersLoadFailed = false
        }.onFailure {
            peersLoaded = false
            peersLoadFailed = true
        }
    }
    val paired = peersLoaded && peers.isNotEmpty()

    // Backup restore: same folder-pick + core merge as Settings > Storage
    // (WorkspaceBackup.importBackup), result inline, failure as a toast.
    var importing by remember { mutableStateOf(false) }
    var importResult by remember { mutableStateOf<String?>(null) }
    var importError by remember { mutableStateOf<String?>(null) }
    // A successful import lets a first-launch user continue (2026-12-23
    // handout): the backup path is a real way through the step even
    // without a paired peer.
    var backupImported by remember { mutableStateOf(false) }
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
                    "Already up to date. Nothing new to import."
                } else {
                    "Imported ${counts.captures} captures · " +
                        "${counts.tasks} tasks · ${counts.collections} collections."
                }
                backupImported = true
                onDataChanged()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                importError = WorkspaceBackup.formatError(e, "backup import failed")
            } finally {
                importing = false
            }
        }
    }
    LaunchedEffect(importError) {
        importError?.let { AppToasts.notify(context, it) }
    }

    SettingsCardTitle("Sync or Import from backup file")
    Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
    SettingsCardDescription(
        "Pair your desktop or another phone to sync captures and " +
            "finished processing end-to-end encrypted. " +
            "Or import a backup file.",
    )
    Spacer(modifier = Modifier.height(EssenciaSpacing.smd))

    AdwBoxedList {
        AdwRowContainer {
            Text(
                text = "${if (peersLoaded) peers.size else "?"} paired · $notesCount captures",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
                fontFamily = FontFamily.Monospace,
                style = TextStyle(fontFeatureSettings = "tnum"),
                maxLines = 1,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
            Text(
                text = when {
                    peersLoadFailed -> "Could not check paired devices."
                    !peersLoaded -> "Checking paired devices…"
                    paired -> "Connected. $notesCount captures live in this vault."
                    else -> "Waiting. Pair a device to start syncing."
                },
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
        }
    }

    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
    // Pair + Import Backup side by side (2026-12-22 maintainer
    // request; button renamed 2026-12-23): equal-weight row, short
    // labels. Pair stays the one Primary; Import Backup is Secondary
    // (2026-12-23 polish handout, reversing the earlier same-styling
    // rule). The paired-state Continue lives in the shell's floating
    // bottom CTA (2026-12-22), so the paired row shows Import Backup
    // alone.
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
    ) {
        if (!paired) {
            AdwButton(
                label = "Pair",
                modifier = Modifier.weight(1f),
                variant = EssenciaButtonVariant.Primary,
                onClick = onOpenPairing,
            )
        }
        AdwButton(
            label = if (importing) "Importing…" else "Import Backup",
            modifier = Modifier.weight(1f),
            // Secondary beside the Primary Pair (2026-12-23 polish
            // handout): pairing is the one forward action on this
            // step; import is the alternate path.
            variant = EssenciaButtonVariant.Secondary,
            enabled = !importing,
            onClick = { importLauncher.launch(null) },
        )
    }
    // Floating-CTA spec (2026-12-22, amended 2026-12-23 handout):
    // published whenever the step can advance — once paired, once a
    // backup import succeeded, or on revisit with no paired device.
    // First launch unpaired without an import keeps the shell's
    // top-right Skip only.
    LaunchedEffect(paired, backupImported, revisit) {
        onCta(
            if (paired || backupImported || revisit) {
                OnboardingCta(
                    label = "Continue",
                    enabled = true,
                    variant = EssenciaButtonVariant.Primary,
                    onClick = onContinue,
                )
            } else {
                null
            },
        )
    }
    importResult?.let { result ->
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        SettingsMonoPanel(result)
    }
}