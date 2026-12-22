package dev.essencia.mobile.pairing

import android.content.Context
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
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
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import androidx.compose.ui.text.style.TextOverflow
import dev.essencia.mobile.capture.ClipboardWriter
import dev.essencia.mobile.components.EssenciaBackHeader
import dev.essencia.mobile.components.AppToasts
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaFingerprintBadge
import dev.essencia.mobile.components.EssenciaModalSheet
import dev.essencia.mobile.components.EssenciaSectionLabel
import dev.essencia.mobile.components.EssenciaTextField
import dev.essencia.mobile.components.SecureScreenEffect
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

    // Honest network gate for initial pairing (ADR-0003): LAN pairing
    // discovers Desktop over mDNS on the same Wi-Fi network. On 5G or
    // a VPN it only works when the relay opt-in is enabled on *both*
    // devices, so warn up front instead of letting the pair request
    // silently time out.
    val context = LocalContext.current
    var wifiConnected by remember { mutableStateOf(isOnWifiNetwork(context)) }
    // Tri-state: null until sync prefs load, so the banner never
    // claims "relay disabled" before the setting is actually known.
    var allowRelay by remember { mutableStateOf<Boolean?>(null) }
    // 2026-12-22 polish: the Wi-Fi/relay warning rides the floating
    // AppToasts pill (matching this screen's message toast) instead of
    // an inline banner; a dismiss hides it until the condition changes.
    var wifiWarningDismissed by remember { mutableStateOf(false) }

    // Relay opt-in (ADR-0003, default off) decides whether a 5G/VPN
    // phone has any path to Desktop; a read failure shows the honest
    // default (off => warn).
    LaunchedEffect(core) {
        allowRelay = withContext(Dispatchers.IO) {
            try {
                core.getSyncPrefs().allowRelay
            } catch (e: Exception) {
                false
            }
        }
    }

    // Follow the default network so turning Wi-Fi on/off updates the
    // warning without polling (battery rule §7).
    DisposableEffect(context) {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        var callback: ConnectivityManager.NetworkCallback? = null
        if (cm != null) {
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    wifiConnected = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                }

                override fun onLost(network: Network) {
                    wifiConnected = isOnWifiNetwork(context)
                }
            }
            if (runCatching { cm.registerDefaultNetworkCallback(cb) }.isSuccess) {
                callback = cb
            }
        }
        onDispose {
            callback?.let { cb -> runCatching { cm?.unregisterNetworkCallback(cb) } }
        }
    }

    // Floating Wi-Fi relay banner (2026-12-22 polish): shown while the
    // honest pairing-path warning holds (5G/VPN, relay off — the pair
    // request cannot reach Desktop), cleared the moment Wi-Fi connects
    // or the relay enables, and re-armable after a user dismiss.
    LaunchedEffect(wifiConnected, allowRelay, wifiWarningDismissed) {
        val warning = allowRelay?.let { relay ->
            pairingWifiWarning(wifiConnected, relay)
        }
        if (warning == null) {
            if (wifiWarningDismissed) wifiWarningDismissed = false
            AppToasts.hide(WIFI_PAIRING_WARNING)
        } else if (!wifiWarningDismissed) {
            AppToasts.show(warning) { wifiWarningDismissed = true }
        }
    }
    DisposableEffect(Unit) {
        onDispose { AppToasts.hide(WIFI_PAIRING_WARNING) }
    }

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
                // Android Wi-Fi chips drop multicast/mDNS packets unless
                // an app holds this lock; live mutual pairing needs them
                // (same pattern as SyncService/AutoSync).
                val lock = acquirePairingMulticastLock(context)
                try {
                    handle.requestPairing(nodeId, "Essencia Mobile", ownPublic)
                } finally {
                    releasePairingMulticastLock(lock)
                }
            }
            if (outcome.accepted) {
                reloadPeers()
                message = null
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
            val wifiHint = allowRelay
                ?.let { relay -> pairingWifiWarning(wifiConnected, relay) }
                ?.let { "\n\n$WIFI_PAIRING_WARNING" }
                .orEmpty()
            message = "Paired with ${toPair.label}, but it could not be reached " +
                "to confirm (${e.message ?: "network error"}). " +
                "Sync manually when it is online." + wifiHint
            messageIsError = true
        }
        // Start sync outside the request try/catch so a service-start
        // failure is reported as itself, not as "unreachable".
        acceptedNodeId?.let { node ->
            try {
                onSyncNow(node)
                AppToasts.notify(
                    context,
                    "Paired with ${toPair.label} — syncing now.",
                )
                onBack()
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

        // The Wi-Fi/relay warning lives in the floating AppToasts pill
        // now (2026-12-22 polish) — see the LaunchedEffect above; no
        // inline banner here.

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

        // Floating global toast (2026-12-15): pinned until dismissed;
        // dismissing clears the pairing message state.
        LaunchedEffect(message) {
            message?.let { msg ->
                AppToasts.show(msg) { message = null }
            }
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
    // While a reveal modal is up the window carries FLAG_SECURE
    // (2026-12-22 security): the ESSA2 code holds the vault key, so a
    // screenshot or the recents thumbnail must never capture it.
    SecureScreenEffect(showQrModal || showFingerprintModal)
    if (showQrModal) {
        EssenciaModalSheet(onDismiss = { showQrModal = false }, secure = true) {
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
        EssenciaModalSheet(onDismiss = { showFingerprintModal = false }, secure = true) {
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
                        // Sensitive clip (2026-12-22 security): the ESSA2
                        // code carries the vault key, so the copy is
                        // flagged IS_SENSITIVE and never lands in a preview.
                        val copied = ClipboardWriter.writeSensitiveText(context, code)
                        message = if (copied) {
                            "Pairing code copied — compare fingerprints on both devices before trusting the pair."
                        } else {
                            "Pairing code not copied. Compare fingerprints on both devices before trusting the pair."
                        }
                        messageIsError = !copied
                    },
                )
            } else {
                Text("Building pairing code…", fontSize = EssenciaTypeSizes.small, color = colors.textSecondary)
            }
        }
    }

    pending?.let { candidate ->
        // Both sides hold data under different vaults: the user
        // chooses merge (keep everything) or erase (ADR-0090). The
        // fingerprint gate lives in a bottom sheet (2026-12-21 audit):
        // scrollable body, one equal-weight action row at the bottom.
        val blocked = pendingAdoptsVault && pendingHasLocalData
        EssenciaModalSheet(
            onDismiss = {
                pending = null
                pendingEraseArmed = false
            },
        ) {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    "Pair with ${candidate.label}?",
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.body,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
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
                                "erases this phone and adopts that vault."
                        pendingAdoptsVault ->
                            "This phone is empty, so pairing will adopt this device's vault " +
                                "and reopen the workspace under it."
                        else ->
                            "Same vault. Pairing adds this device to sync; nothing else changes."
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
                        modifier = Modifier.fillMaxWidth(),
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
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            // Root button-pair rule: equal-weight actions, md apart —
            // Cancel Ghost beside the one forward action (Pair / Merge
            // & pair Execute, or Erase & pair Destructive once armed).
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
            ) {
                EssenciaButton(
                    label = "Cancel",
                    modifier = Modifier.weight(1f),
                    variant = EssenciaButtonVariant.Ghost,
                    onClick = {
                        pending = null
                        pendingEraseArmed = false
                    },
                )
                when {
                    blocked && pendingEraseArmed -> EssenciaButton(
                        label = "Erase & pair",
                        modifier = Modifier.weight(1f),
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
                        modifier = Modifier.weight(1f),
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
                        modifier = Modifier.weight(1f),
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
            }
        }
    }}

private const val QR_SIZE_PX = 720

/** Wi-Fi/relay multicast lock tag sent with pairing requests. */
private const val PAIRING_LOCK_TAG = "essencia-pairing"

/** Honest copy for the banner and the post-pair failure message. */
internal const val WIFI_PAIRING_WARNING: String =
    "Wi-Fi is off and Allow relay is disabled, so this phone cannot reach " +
        "Desktop over 5G or a VPN. Initial pairing needs both devices on the " +
        "same Wi-Fi network, or turn on Allow relay (VPN & 5G) in Settings → " +
        "Sync on both devices."

/**
 * Pure pairing network gate (unit-tested): LAN pairing discovers the
 * desktop over mDNS on the same Wi-Fi network, so with Wi-Fi off and
 * the relay opt-in (ADR-0003, default off) disabled there is no path
 * to the peer and the user must be told. Returns null when pairing
 * has a route (Wi-Fi connected or relay enabled).
 */
internal fun pairingWifiWarning(wifiConnected: Boolean, allowRelay: Boolean): String? =
    if (wifiConnected || allowRelay) null else WIFI_PAIRING_WARNING

/**
 * True when the phone's current default network is Wi-Fi (checked via
 * [NetworkCapabilities.TRANSPORT_WIFI]). A missing network or a
 * non-default transport (5G, ethernet, VPN-only) reads as false.
 */
private fun isOnWifiNetwork(context: Context): Boolean = try {
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    val network = cm?.activeNetwork
    val caps = network?.let { cm.getNetworkCapabilities(it) }
    caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
} catch (e: Exception) {
    false
}

/**
 * Best-effort multicast lock for live pairing: Android Wi-Fi chips
 * drop mDNS packets while the app holds none (see SyncService /
 * AutoSync). Null when the lock is unavailable — the pair request
 * itself reports honestly if discovery fails.
 */
private fun acquirePairingMulticastLock(context: Context): WifiManager.MulticastLock? {
    return try {
        val wifi = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return null
        wifi.createMulticastLock(PAIRING_LOCK_TAG).apply {
            setReferenceCounted(false)
            acquire()
        }
    } catch (e: Exception) {
        null
    }
}

private fun releasePairingMulticastLock(lock: WifiManager.MulticastLock?) {
    try {
        if (lock?.isHeld == true) {
            lock.release()
        }
    } catch (e: Exception) {
        // Already released.
    }
}
