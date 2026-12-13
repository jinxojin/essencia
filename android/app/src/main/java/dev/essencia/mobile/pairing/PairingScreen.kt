package dev.essencia.mobile.pairing

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import uniffi.essencia_mobile.endpointIdFromSecret

/**
 * QR pairing (M3, ADR-0007): show our `ESSA1:` code (QR + copyable
 * text, ADR-0088), scan a peer's or paste it, compare
 * fingerprints, then persist the pairing (and adopt the peer's
 * vault when this device is still empty — see the confirm dialog
 * rules). Peer list with unpair below.
 *
 * [onVaultAdopted] is called after a successful adopt-pairing with
 * the new vault key; the owner reopens the workspace under it, which
 * recomposes this screen with the fresh [CoreHandle].
 */
@Composable
fun PairingScreen(
    core: CoreHandle,
    deviceId: String,
    secretKeyBase64: String,
    vaultKeyBase64: String,
    endpointSecretBase64: String,
    onVaultAdopted: (String) -> Unit,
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
    var message by remember { mutableStateOf<String?>(null) }
    var messageIsError by remember { mutableStateOf(false) }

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
    // changes (vault adoption swaps it) or on first composition.
    LaunchedEffect(core) {
        reloadPeers()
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
                val fp = decodePairingPayload(payload).fingerprint
                payload to fp
            }
            fingerprint = generated.second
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
        Spacer(modifier = Modifier.height(EssenciaSpacing.xl))

        EssenciaSectionLabel("SHOW CODE")
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaCard(padding = EssenciaSpacing.lg) {
            val bitmap = qrBitmap
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                if (bitmap != null) {
                    Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = "Essencia pairing QR code",
                        modifier = Modifier.size(240.dp),
                    )
                } else {
                    Text("Building pairing code…", fontSize = EssenciaTypeSizes.small, color = colors.textMuted)
                }
            }
            fingerprint?.let { fp ->
                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                EssenciaFingerprintBadge(fingerprint = fp)
                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                Text(
                    "Compare this fingerprint with the other device before accepting.",
                    fontSize = EssenciaTypeSizes.small,
                    color = colors.textMuted,
                )
            }
            // The same code as copyable text (ADR-0088): desktop
            // ingests by paste, so the phone must be able to hand
            // its code over without a camera-readable QR.
            pairingCode?.let { code ->
                val clipboard = LocalClipboardManager.current
                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                SelectionContainer {
                    Text(
                        text = code,
                        fontSize = EssenciaTypeSizes.caption,
                        color = colors.textSecondary,
                        fontFamily = FontFamily.Monospace,
                    )
                }
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                EssenciaButton(
                    label = "Copy pairing code",
                    variant = EssenciaButtonVariant.Ghost,
                    onClick = {
                        clipboard.setText(AnnotatedString(code))
                        message = "Pairing code copied — compare fingerprints on both devices before trusting the pair."
                        messageIsError = false
                    },
                )
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            Text(
                "This code contains your vault key. Only show or scan it with devices you intend to pair.",
                fontSize = EssenciaTypeSizes.small,
                color = colors.textSecondary,
            )
        }

        Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
        EssenciaSectionLabel("SCAN")
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaCard(padding = EssenciaSpacing.lg) {
            Text(
                "Scan the other device's code, or paste it below.",
                fontSize = EssenciaTypeSizes.small,
                color = colors.textSecondary,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            EssenciaButton(
                label = "Scan pairing QR",
                modifier = Modifier.fillMaxWidth(),
                variant = EssenciaButtonVariant.Primary,
                onClick = {
                    val options = ScanOptions()
                        .setPrompt("Scan the other device's Essencia pairing QR")
                        .setOrientationLocked(true)
                    scanLauncher.launch(options)
                },
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            // Paste entry (ADR-0088): same decode/confirm flow as
            // a scan. Desktop shows its code as copyable text, so
            // this is the desktop→phone transfer path.
            EssenciaTextField(
                value = pasteDraft,
                onValueChange = { pasteDraft = it },
                placeholder = "ESSA1:…",
                label = "Paste pairing code",
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
            Text(
                "Codes contain a vault key — only paste codes from devices you trust.",
                fontSize = EssenciaTypeSizes.caption,
                color = colors.textMuted,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaButton(
                label = "Pair from code",
                modifier = Modifier.fillMaxWidth(),
                variant = EssenciaButtonVariant.Secondary,
                enabled = pasteDraft.isNotBlank(),
                onClick = { onCodeText(pasteDraft.trim()) },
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
                    color = colors.textMuted,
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
                            color = colors.textMuted,
                            fontFamily = FontFamily.Monospace,
                        )
                        Text(
                            peer.nodeId?.let { "NODE ${it.take(12)}…" } ?: "MAILBOX ONLY",
                            fontSize = EssenciaTypeSizes.caption,
                            color = colors.textMuted,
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

    pending?.let { candidate ->
        val blocked = pendingAdoptsVault && pendingHasLocalData
        AlertDialog(
            onDismissRequest = { pending = null },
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
                        color = colors.textMuted,
                        fontFamily = FontFamily.Monospace,
                    )
                    Text(
                        candidate.nodeId?.let { "NODE ${it.take(12)}…" } ?: "MAILBOX ONLY (no direct node id)",
                        fontSize = EssenciaTypeSizes.caption,
                        color = colors.textMuted,
                        fontFamily = FontFamily.Monospace,
                    )
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    Text(
                        when {
                            blocked ->
                                "This phone already has local captures under its current vault. " +
                                    "Pairing with a different vault is blocked until local data " +
                                    "can be cleared (reset arrives in a later step)."
                            pendingAdoptsVault ->
                                "This phone is empty, so pairing will adopt this device's vault " +
                                    "and reopen the workspace under it."
                            else ->
                                "Same vault. Pairing records this device for sync; nothing else changes."
                        },
                        fontSize = EssenciaTypeSizes.small,
                        color = if (blocked) colors.error else colors.textSecondary,
                    )
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    Text(
                        "Only confirm if the fingerprint matches the other device's screen.",
                        fontSize = EssenciaTypeSizes.small,
                        color = colors.textMuted,
                    )
                }
            },
            dismissButton = {
                EssenciaButton(
                    label = "Cancel",
                    variant = EssenciaButtonVariant.Ghost,
                    onClick = { pending = null },
                )
            },
            confirmButton = {
                EssenciaButton(
                    label = "Pair",
                    variant = EssenciaButtonVariant.Execute,
                    enabled = !blocked,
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
                                    // reloads peers/QR with the new handle.
                                    onVaultAdopted(toPair.vaultKeyBase64)
                                    message = "Paired with ${toPair.label} (vault adopted)."
                                } else {
                                    reloadPeers()
                                    message = "Paired with ${toPair.label}."
                                }
                                messageIsError = false
                            } catch (e: Exception) {
                                message = e.message ?: "pairing failed"
                                messageIsError = true
                            }
                        }
                    },
                )
            },
        )
    }
}

private const val QR_SIZE_PX = 720
