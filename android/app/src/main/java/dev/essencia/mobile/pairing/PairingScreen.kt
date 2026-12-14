package dev.essencia.mobile.pairing

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import androidx.compose.ui.text.style.TextOverflow
import dev.essencia.mobile.components.EssenciaBackHeader
import dev.essencia.mobile.components.EssenciaBanner
import dev.essencia.mobile.components.EssenciaBannerTone
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaFingerprintBadge
import dev.essencia.mobile.components.EssenciaModalSheet
import dev.essencia.mobile.components.EssenciaSectionLabel
import dev.essencia.mobile.components.EssenciaTextField
import dev.essencia.mobile.theme.EssenciaRadius
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_core.PairedDeviceFfi
import uniffi.essencia_core.PairingPayloadFfi
import uniffi.essencia_core.decodePairingPayload
import uniffi.essencia_core.encodePairingPayload
import uniffi.essencia_mobile.TransportHandle
import uniffi.essencia_mobile.endpointIdFromSecret

/**
 * QR pairing (M3, ADR-0007): show our `ESSA2:` code (QR + copyable
 * text, ADR-0088 — hidden behind Show buttons opening reveal
 * modals, 2026-12-14 rework), scan a peer's or paste it, compare
 * fingerprints, then persist the pairing. Vault rules
 * (ADR-0090): same vault pairs directly; a different vault on an
 * empty phone adopts it; when both sides hold data the user
 * chooses **merge** (re-seal this phone's sync log under the
 * peer vault, keep everything) or **erase this phone** (wipe
 * and adopt). Peer list with unpair below.
 *
 * [onVaultAdopted] is called after a successful adopt-pairing with
 * the new vault key; the owner reopens the workspace under it, which
 * recomposes this screen with the fresh [CoreHandle].
 * [onVaultMerged] fires after an in-place re-seal merge so the
 * owner persists the new vault key; [onVaultEraseAdopted] asks
 * the owner to wipe the workspace DB and reopen under the peer
 * vault (the pairing record is then written on the fresh
 * workspace by this screen).
 */
@Composable
fun PairingScreen(
    core: CoreHandle,
    deviceId: String,
    secretKeyBase64: String,
    vaultKeyBase64: String,
    endpointSecretBase64: String,
    onVaultAdopted: (String) -> Unit,
    onVaultMerged: (String) -> Unit = {},
    onVaultEraseAdopted: (String) -> Unit = {},
    transport: TransportHandle? = null,
    onSyncNow: (String) -> Unit = {},
    onBack: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    val scope = rememberCoroutineScope()

    var qrBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var pairingCode by remember { mutableStateOf<String?>(null) }
    var pasteDraft by remember { mutableStateOf("") }
    var fingerprint by remember { mutableStateOf<String?>(null) }
    var peers by remember { mutableStateOf<List<PairedDeviceFfi>>(emptyList()) }
    var pending by remember { mutableStateOf<PairingPayloadFfi?>(null) }
    var pendingAdoptsVault by remember { mutableStateOf(false) }
    var pendingHasLocalData by remember { mutableStateOf(false) }
    // Erase path armed in the vault-conflict dialog (ADR-0090):
    // first tap arms the warning, the dialog's confirm erases.
    var pendingEraseArmed by remember { mutableStateOf(false) }
    // Pairing to record once an erase-adopt reopens the workspace
    // under the peer vault (the fresh DB has no pair row yet).
    var pendingErasePair by remember { mutableStateOf<PairingPayloadFfi?>(null) }
    // Adopt-path pair request to send once the owner reopens the
    // workspace under the peer vault (the request must be sealed
    // under the *new* vault, which only the reopened handle holds).
    var pendingPairRequest by remember { mutableStateOf<PairingPayloadFfi?>(null) }
    var ownPublicKeyBase64 by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var messageIsError by remember { mutableStateOf(false) }
    // Reveal modals (2026-12-14 sync rework): our QR, fingerprint,
    // and pairing code stay hidden until explicitly shown.
    var showQrModal by remember { mutableStateOf(false) }
    var showFingerprintModal by remember { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current

    fun reloadPeers() {
        scope.launch {
            try {
                peers = withContext(Dispatchers.IO) { core.pairedDevices() }
            } catch (e: Exception) {
                message = e.message ?: "failed to load paired devices"
                messageIsError = true
            }
        }
    }

    // Live mutual pairing (`essencia-pair/v1`): the QR confirm has
    // already recorded the pairing locally (and shared the vault
    // out-of-band); now ask the peer to accept. Accepted starts
    // sync immediately; declined removes the just-recorded pair;
    // unreachable/timed-out keeps the QR pairing (sync can start
    // manually later) and says so honestly.
    suspend fun requestPairAndSync(toPair: PairingPayloadFfi) {
        val nodeId = toPair.nodeId
        val handle = transport
        val ownPublic = ownPublicKeyBase64
        if (nodeId == null || handle == null || ownPublic == null) {
            reloadPeers()
            message = "Paired with ${toPair.label}."
            messageIsError = false
            return
        }
        message = "Waiting for ${toPair.label} to accept…"
        messageIsError = false
        var acceptedNodeId: String? = null
        try {
            val outcome = withContext(Dispatchers.IO) {
                handle.requestPairing(nodeId, "Essencia Mobile", ownPublic)
            }
            if (outcome.accepted) {
                reloadPeers()
                message = "Paired with ${toPair.label} — accepted. Syncing now."
                messageIsError = false
                acceptedNodeId = nodeId
            } else {
                withContext(Dispatchers.IO) {
                    core.removePairedDevice(toPair.deviceId)
                }
                reloadPeers()
                message = "${toPair.label} declined pairing. This phone was unpaired."
                messageIsError = true
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            reloadPeers()
            message = "Paired with ${toPair.label}, but it could not be reached " +
                "to confirm (${e.message ?: "network error"}). " +
                "Sync manually when it is online."
            messageIsError = true
        }
        // Start sync outside the request try/catch so a service-start
        // failure is reported as itself, not as "unreachable".
        acceptedNodeId?.let { node ->
            try {
                onSyncNow(node)
            } catch (e: Exception) {
                message = "Paired with ${toPair.label} — accepted, but sync " +
                    "could not start (${e.message ?: "unknown error"}). " +
                    "Use Sync now when ready."
                messageIsError = true
            }
        }
    }

    // One decode path for scanned and pasted codes (ADR-0088):
    // paste exists so a code can arrive without a camera — e.g.
    // copied from the desktop's text display.
    fun onCodeText(text: String) {
        scope.launch {
            try {
                val decoded = withContext(Dispatchers.IO) { decodePairingPayload(text) }
                pendingAdoptsVault = decoded.vaultKeyBase64 != vaultKeyBase64
                pendingHasLocalData = withContext(Dispatchers.IO) {
                    core.listCaptures(1u).isNotEmpty()
                }
                pasteDraft = ""
                pendingEraseArmed = false
                pending = decoded
            } catch (e: Exception) {
                message = "That is not a valid Essencia pairing code."
                messageIsError = true
            }
        }
    }

    val scanLauncher = rememberLauncherForActivityResult(ScanContract()) { result ->
        val text = result.contents
        if (text == null) {
            message = "Scan cancelled."
            messageIsError = false
        } else {
            onCodeText(text)
        }
    }

    // (Re)generate our QR + peer list whenever the workspace handle
    // or vault changes (adoption swaps the handle; merge re-seals
    // in place under the same handle) or on first composition.
    LaunchedEffect(core, vaultKeyBase64) {
        reloadPeers()
        // Erase-adopt: the owner wiped and reopened the workspace
        // under the peer vault — record the pairing on the fresh
        // DB now that this effect reran with the new handle.
        pendingErasePair?.let { toPair ->
            pendingErasePair = null
            try {
                withContext(Dispatchers.IO) {
                    core.upsertPairedDevice(
                        toPair.deviceId,
                        toPair.label,
                        toPair.publicKeyBase64,
                        toPair.nodeId,
                        toPair.serverUrl,
                    )
                }
                reloadPeers()
                message = "Paired with ${toPair.label} (phone erased, vault adopted)."
                messageIsError = false
                requestPairAndSync(toPair)
            } catch (e: Exception) {
                message = e.message ?: "pairing failed"
                messageIsError = true
            }
        }
        // Adopt-path: workspace reopened under the peer vault, so
        // the pair request can now seal under it.
        pendingPairRequest?.let { toPair ->
            pendingPairRequest = null
            requestPairAndSync(toPair)
        }
        try {
            val generated = withContext(Dispatchers.IO) {
                val nodeId = endpointIdFromSecret(endpointSecretBase64)
                val payload = encodePairingPayload(
                    label = "Essencia Mobile",
                    deviceId = deviceId,
                    secretKeyBase64 = secretKeyBase64,
                    vaultKeyBase64 = vaultKeyBase64,
                    nodeId = nodeId,
                    serverUrl = null,
                )
                val decodedOwn = decodePairingPayload(payload)
                Triple(payload, decodedOwn.fingerprint, decodedOwn.publicKeyBase64)
            }
            fingerprint = generated.second
            ownPublicKeyBase64 = generated.third
            pairingCode = generated.first
            qrBitmap = withContext(Dispatchers.IO) { qrBitmap(generated.first, QR_SIZE_PX) }
        } catch (e: Exception) {
            message = e.message ?: "failed to build pairing code"
            messageIsError = true
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
            .verticalScroll(rememberScrollState())
            .padding(
                start = EssenciaSpacing.md,
                end = EssenciaSpacing.md,
                top = EssenciaSpacing.md,
                bottom = EssenciaSpacing.xl,
            ),
    ) {
        // Settings drill-down back header (ADR-0035); system Back is
        // handled by the scaffold swap in MainActivity.
        EssenciaBackHeader(groupLabel = "Sync", onBack = onBack)
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))

        EssenciaSectionLabel("QR")
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaCard(padding = EssenciaSpacing.md) {
            Text(
                "Show your code for the other device to scan, or scan theirs.",
                fontSize = EssenciaTypeSizes.small,
                color = colors.textSecondary,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            // Everything sensitive stays hidden until the user asks
            // to see it (2026-12-14 rework): the QR lives in a reveal
            // modal, never inline. Short labels so the pair fits
            // side-by-side without wrapping.
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
            ) {
                EssenciaButton(
                    label = "Show QR",
                    modifier = Modifier.weight(1f),
                    variant = EssenciaButtonVariant.Secondary,
                    onClick = { showQrModal = true },
                )
                EssenciaButton(
                    label = "Scan QR",
                    modifier = Modifier.weight(1f),
                    variant = EssenciaButtonVariant.Primary,
                    onClick = {
                        val options = ScanOptions()
                            .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                            .setPrompt("Scan the other device's Essencia pairing QR")
                            // Custom activity: portrait (library default
                            // is sensorLandscape) + negative exposure
                            // compensation for bright-screen QRs, with
                            // live -/+ adjustment (PairingCaptureActivity).
                            .setCaptureActivity(PairingCaptureActivity::class.java)
                            .setOrientationLocked(true)
                        scanLauncher.launch(options)
                    },
                )
            }
        }

        // The pairing-code box (renamed from PASTE CODE,
        // 2026-12-14): both directions of text code transfer —
        // paste a peer's code in below, or reveal/copy this
        // phone's own fingerprint + code via the modal. Paste
        // uses the same decode/confirm flow as a scan (ADR-0088);
        // desktop shows its code as copyable text, so this is
        // also the desktop→phone path.
        Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
        EssenciaSectionLabel("PAIRING CODE")
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaCard(padding = EssenciaSpacing.md) {
            EssenciaTextField(
                value = pasteDraft,
                onValueChange = { pasteDraft = it },
                placeholder = "ESSA2:…",
                label = "Paste pairing code",
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
            Text(
                "Codes contain a vault key — only paste codes from devices you trust.",
                fontSize = EssenciaTypeSizes.caption,
                color = colors.textSecondary,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaButton(
                label = "Pair from code",
                modifier = Modifier.fillMaxWidth(),
                variant = EssenciaButtonVariant.Secondary,
                enabled = pasteDraft.isNotBlank(),
                onClick = { onCodeText(pasteDraft.trim()) },
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            EssenciaButton(
                label = "Show fingerprint and pairing code",
                modifier = Modifier.fillMaxWidth(),
                variant = EssenciaButtonVariant.Secondary,
                onClick = { showFingerprintModal = true },
            )
        }

        message?.let { msg ->
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaBanner(
                message = msg,
                tone = if (messageIsError) {
                    EssenciaBannerTone.Error
                } else {
                    EssenciaBannerTone.Neutral
                },
            )
        }

        Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
        EssenciaSectionLabel("PAIRED DEVICES")
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        if (peers.isEmpty()) {
            EssenciaCard {
                Text(
                    "No paired devices yet.",
                    fontSize = EssenciaTypeSizes.small,
                    color = colors.textSecondary,
                )
            }
        }
        peers.forEach { peer ->
            EssenciaCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            peer.label,
                            fontSize = EssenciaTypeSizes.body,
                            color = colors.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                        Text(
                            "DEVICE ${peer.deviceId}",
                            fontSize = EssenciaTypeSizes.caption,
                            color = colors.textSecondary,
                            fontFamily = FontFamily.Monospace,
                        )
                        Text(
                            peer.nodeId?.let { "NODE ${it.take(12)}…" } ?: "MAILBOX ONLY",
                            fontSize = EssenciaTypeSizes.caption,
                            color = colors.textSecondary,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                    EssenciaButton(
                        label = "Unpair",
                        variant = EssenciaButtonVariant.Destructive,
                        onClick = {
                            scope.launch {
                                try {
                                    withContext(Dispatchers.IO) {
                                        core.removePairedDevice(peer.deviceId)
                                    }
                                    reloadPeers()
                                    message = "Unpaired ${peer.label}."
                                    messageIsError = false
                                } catch (e: Exception) {
                                    message = e.message ?: "unpair failed"
                                    messageIsError = true
                                }
                            }
                        },
                    )
                }
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        }
    }

    // Reveal modals (2026-12-14 rework): the QR and the
    // fingerprint/pairing code are hidden behind their Show
    // buttons; nothing sensitive sits inline on the screen.
    if (showQrModal) {
        EssenciaModalSheet(onDismiss = { showQrModal = false }) {
            Text(
                "Your pairing QR code",
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                val bitmap = qrBitmap
                if (bitmap != null) {
                    Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = "Essencia pairing QR code",
                        modifier = Modifier.size(240.dp),
                    )
                } else {
                    Text("Building pairing code…", fontSize = EssenciaTypeSizes.small, color = colors.textSecondary)
                }
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Text(
                "This code contains your vault key. Only show it to devices you intend to pair.",
                fontSize = EssenciaTypeSizes.small,
                color = colors.textSecondary,
            )
        }
    }

    if (showFingerprintModal) {
        EssenciaModalSheet(onDismiss = { showFingerprintModal = false }) {
            Text(
                "Fingerprint and pairing code",
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            // Plain mono text + explicit copy buttons: the badge's
            // tap-to-copy would duplicate the Copy fingerprint
            // button below.
            EssenciaSectionLabel("FINGERPRINT")
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            val fp = fingerprint
            if (fp != null) {
                SelectionContainer {
                    Text(
                        text = fp,
                        color = colors.textPrimary,
                        fontSize = EssenciaTypeSizes.body,
                        fontFamily = FontFamily.Monospace,
                        style = TextStyle(
                            fontFeatureSettings = "tnum",
                        ),
                    )
                }
                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                Text(
                    "Compare this fingerprint with the other device before accepting.",
                    fontSize = EssenciaTypeSizes.small,
                    color = colors.textSecondary,
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                EssenciaButton(
                    label = "Copy fingerprint",
                    modifier = Modifier.fillMaxWidth(),
                    variant = EssenciaButtonVariant.Secondary,
                    onClick = {
                        clipboard.setText(AnnotatedString(fp))
                        message = "Fingerprint copied."
                        messageIsError = false
                    },
                )
            } else {
                Text("Building pairing code…", fontSize = EssenciaTypeSizes.small, color = colors.textSecondary)
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            EssenciaSectionLabel("PAIRING CODE")
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            val code = pairingCode
            if (code != null) {
                SelectionContainer {
                    Text(
                        text = code,
                        fontSize = EssenciaTypeSizes.caption,
                        color = colors.textSecondary,
                        fontFamily = FontFamily.Monospace,
                    )
                }
                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                Text(
                    "This code contains your vault key. Only share it with devices you intend to pair.",
                    fontSize = EssenciaTypeSizes.caption,
                    color = colors.textSecondary,
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                EssenciaButton(
                    label = "Copy pairing code",
                    modifier = Modifier.fillMaxWidth(),
                    variant = EssenciaButtonVariant.Secondary,
                    onClick = {
                        clipboard.setText(AnnotatedString(code))
                        message = "Pairing code copied — compare fingerprints on both devices before trusting the pair."
                        messageIsError = false
                    },
                )
            } else {
                Text("Building pairing code…", fontSize = EssenciaTypeSizes.small, color = colors.textSecondary)
            }
        }
    }

    pending?.let { candidate ->
        // Both sides hold data under different vaults: the user
        // chooses merge (keep everything) or erase (ADR-0090).
        val blocked = pendingAdoptsVault && pendingHasLocalData
        AlertDialog(
            onDismissRequest = {
                pending = null
                pendingEraseArmed = false
            },
            containerColor = colors.surface,
            title = {
                Text(
                    "Pair with ${candidate.label}?",
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.body,
                    fontWeight = FontWeight.SemiBold,
                )
            },
            text = {
                Column {
                    EssenciaFingerprintBadge(fingerprint = candidate.fingerprint)
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    Text(
                        "DEVICE ${candidate.deviceId}",
                        fontSize = EssenciaTypeSizes.caption,
                        color = colors.textSecondary,
                        fontFamily = FontFamily.Monospace,
                    )
                    Text(
                        candidate.nodeId?.let { "NODE ${it.take(12)}…" } ?: "MAILBOX ONLY (no direct node id)",
                        fontSize = EssenciaTypeSizes.caption,
                        color = colors.textSecondary,
                        fontFamily = FontFamily.Monospace,
                    )
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    Text(
                        when {
                            blocked && pendingEraseArmed ->
                                "Erase this phone's local workspace and adopt " +
                                    "${candidate.label}'s vault? Captures and tasks " +
                                    "that exist only on this phone will be lost. " +
                                    "This cannot be undone."
                            blocked ->
                                "Both devices hold data under different vaults. " +
                                    "Merge keeps this phone's captures and tasks: " +
                                    "its sync history is re-sealed under " +
                                    "${candidate.label}'s vault, then sync " +
                                    "combines both histories. Erase instead " +
                                    "wipes this phone and adopts that vault."
                            pendingAdoptsVault ->
                                "This phone is empty, so pairing will adopt this device's vault " +
                                    "and reopen the workspace under it."
                            else ->
                                "Same vault. Pairing records this device for sync; nothing else changes."
                        },
                        fontSize = EssenciaTypeSizes.small,
                        color = if (blocked && pendingEraseArmed) {
                            colors.error
                        } else {
                            colors.textSecondary
                        },
                    )
                    if (blocked && !pendingEraseArmed) {
                        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                        EssenciaButton(
                            label = "Erase this phone instead",
                            variant = EssenciaButtonVariant.Secondary,
                            onClick = { pendingEraseArmed = true },
                        )
                    }
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    Text(
                        "Only confirm if the fingerprint matches the other device's screen.",
                        fontSize = EssenciaTypeSizes.small,
                        color = colors.textSecondary,
                    )
                }
            },
            dismissButton = {
                EssenciaButton(
                    label = "Cancel",
                    variant = EssenciaButtonVariant.Ghost,
                    onClick = {
                        pending = null
                        pendingEraseArmed = false
                    },
                )
            },
            confirmButton = {
                when {
                    blocked && pendingEraseArmed -> EssenciaButton(
                        label = "Erase & pair",
                        variant = EssenciaButtonVariant.Destructive,
                        onClick = {
                            val toPair = candidate
                            pending = null
                            pendingEraseArmed = false
                            // Recorded now, written by this screen
                            // once the owner reopens the wiped
                            // workspace under the peer vault.
                            pendingErasePair = toPair
                            onVaultEraseAdopted(toPair.vaultKeyBase64)
                        },
                    )
                    blocked -> EssenciaButton(
                        label = "Merge & pair",
                        variant = EssenciaButtonVariant.Execute,
                        onClick = {
                            val toPair = candidate
                            pending = null
                            scope.launch {
                                try {
                                    val resealed = withContext(Dispatchers.IO) {
                                        val count = core.rewrapVault(toPair.vaultKeyBase64)
                                        core.upsertPairedDevice(
                                            toPair.deviceId,
                                            toPair.label,
                                            toPair.publicKeyBase64,
                                            toPair.nodeId,
                                            toPair.serverUrl,
                                        )
                                        count
                                    }
                                    onVaultMerged(toPair.vaultKeyBase64)
                                    reloadPeers()
                                    message = "Paired with ${toPair.label} — vaults merged " +
                                        "($resealed events re-sealed)."
                                    messageIsError = false
                                    // The live engine now seals under
                                    // the peer vault, so the pair
                                    // request can go out immediately.
                                    requestPairAndSync(toPair)
                                } catch (e: Exception) {
                                    message = e.message ?: "merge failed"
                                    messageIsError = true
                                }
                            }
                        },
                    )
                    else -> EssenciaButton(
                    label = "Pair",
                    variant = EssenciaButtonVariant.Execute,
                    onClick = {
                        val toPair = candidate
                        val adopt = pendingAdoptsVault
                        pending = null
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    core.upsertPairedDevice(
                                        toPair.deviceId,
                                        toPair.label,
                                        toPair.publicKeyBase64,
                                        toPair.nodeId,
                                        toPair.serverUrl,
                                    )
                                }
                                if (adopt) {
                                    // Owner reopens the workspace under
                                    // the new vault; LaunchedEffect(core)
                                    // reloads peers/QR with the new
                                    // handle and sends the pair request
                                    // sealed under the adopted vault.
                                    pendingPairRequest = toPair
                                    onVaultAdopted(toPair.vaultKeyBase64)
                                    message = "Paired with ${toPair.label} (vault adopted)."
                                    messageIsError = false
                                } else {
                                    reloadPeers()
                                    requestPairAndSync(toPair)
                                }
                            } catch (e: Exception) {
                                message = e.message ?: "pairing failed"
                                messageIsError = true
                            }
                        }
                    },
                    )
                }
            },
        )
    }
}

private const val QR_SIZE_PX = 720
