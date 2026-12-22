package dev.essencia.mobile.setup

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import dev.essencia.mobile.capture.ClipboardWriter
import dev.essencia.mobile.components.AppToasts
import dev.essencia.mobile.components.EssenciaBanner
import dev.essencia.mobile.components.EssenciaBannerTone
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.EssenciaModalSheet
import dev.essencia.mobile.components.EssenciaPill
import dev.essencia.mobile.components.EssenciaPillRow
import dev.essencia.mobile.components.EssenciaStatusChip
import dev.essencia.mobile.components.SecureScreenEffect
import dev.essencia.mobile.localapi.LocalApiBindMode
import dev.essencia.mobile.localapi.LocalApiRules
import dev.essencia.mobile.localapi.LocalApiService
import dev.essencia.mobile.localapi.LocalApiSettings
import dev.essencia.mobile.localapi.LocalApiStateHolder
import dev.essencia.mobile.localapi.LocalApiStore
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import uniffi.essencia_mobile.generateLocalApiToken

/**
 * Settings > Local API (ADR-0105 phase 3, extended by ADR-0106):
 * exactly two top-level cards — **Server** (master toggle default OFF,
 * Loopback/LAN bind pills, port stepper, live status readout) and
 * **Access** (masked 256-bit bearer token with Reveal/Copy/Regenerate,
 * copyable MCP endpoint URL, scope chip, and the three opt-in
 * Permissions toggles — all default OFF). Start/stop goes through the
 * foreground [LocalApiService]; status arrives via [LocalApiStateHolder]
 * — no polling loop. ADR-0106: the scope toggles persist and restart a
 * running server in place; the chip mirrors the enabled set.
 */
@Composable
internal fun SettingsLocalApiPage() {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val status by LocalApiStateHolder.status.collectAsState()
    val store = remember(context) { LocalApiStore(context) }
    var settings by remember { mutableStateOf(store.loadSettings()) }
    var token by remember { mutableStateOf(store.loadToken()) }
    var revealed by remember { mutableStateOf(false) }
    // Regenerate is destructive for existing clients (old tokens stop
    // working): confirm in a sheet first, never on a bare tap.
    var pendingRegenerate by remember { mutableStateOf(false) }
    var localAddresses by remember { mutableStateOf(emptyList<LocalApiRules.DetectedIpv4>()) }
    var resumeTick by remember { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current

    // The revealed bearer token grants Local API access, so the window
    // carries FLAG_SECURE while it is on screen (2026-12-22 security):
    // a screenshot or the recents thumbnail must never capture it.
    SecureScreenEffect(revealed && token != null)

    // Zero-permission host discovery refreshes when the page resumes and
    // when the user changes bind mode. Enumeration is defensive and off
    // the main thread; failure degrades to the existing clear placeholder.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) resumeTick++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(settings.bindMode, resumeTick) {
        localAddresses = withContext(Dispatchers.IO) {
            LocalApiRules.detectLocalIpv4Entries()
        }
    }

    // The service generates + persists the bearer token on first
    // start; reload it once the server is up so the Access card
    // shows the live token instead of "Generate token".
    LaunchedEffect(status.running) {
        if (status.running && token == null) {
            token = store.loadToken()
        }
    }

    // Android 13+: the foreground notification itself is exempt, but
    // live updates need the runtime permission — asked at this
    // user-initiated moment; start proceeds either way (the service
    // guard skips updates when denied).
    val notifPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* no dead end: the server runs regardless */ }

    // ADR-0106 LAN+mutable warning (2026-12-22 maintainer request):
    // floats as a pinned toast with the Close action above the dock —
    // never inline in the Permissions card. A dismissal stays
    // dismissed until the condition itself changes; the reset on
    // inactive makes a later re-enable warn again.
    val warningActive = settings.bindMode == LocalApiBindMode.LAN &&
        !LocalApiRules.isReadOnly(
            settings.writeEnabled,
            settings.updateEnabled,
            settings.deleteEnabled,
        )
    var warningDismissed by remember { mutableStateOf(false) }
    LaunchedEffect(warningActive, warningDismissed) {
        if (warningActive && !warningDismissed) {
            AppToasts.show(
                LocalApiRules.LAN_MUTABLE_WARNING,
                onDismiss = { warningDismissed = true },
            )
        } else {
            AppToasts.hide(LocalApiRules.LAN_MUTABLE_WARNING)
            if (!warningActive) warningDismissed = false
        }
    }

    fun startService() {
        ContextCompat.startForegroundService(
            context,
            Intent(context, LocalApiService::class.java),
        )
    }

    fun stopService() {
        if (status.running || status.starting) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, LocalApiService::class.java)
                    .setAction(LocalApiService.ACTION_STOP),
            )
        }
    }

    fun setEnabled(enabled: Boolean) {
        // The switch is bound to live service status, not the stored
        // enabled flag; only drive start/stop here.
        if (enabled) {
            // Notification permission ask lives at the launcher
            // declaration above (same user-initiated moment).
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            startService()
        } else {
            stopService()
        }
    }

    /** Persist a config change; a running server restarts in place so
     *  bind/port edits take effect immediately. */
    fun updateSettings(transform: (LocalApiSettings) -> LocalApiSettings) {
        settings = transform(settings)
        store.saveSettings(settings)
        if (status.running || status.starting) startService()
    }

    fun setPort(port: Int) {
        if (!LocalApiRules.isValidPort(port)) return
        updateSettings { it.copy(port = port) }
    }

    /** Fresh Keystore-encrypted token; revealed once so the user can
     *  copy it, and the server restarts with it when running. */
    fun regenerateToken() {
        val fresh = generateLocalApiToken()
        store.saveToken(fresh)
        token = fresh
        revealed = true
        if (status.running || status.starting) startService()
    }

    val busy = status.starting
    val isLan = settings.bindMode == LocalApiBindMode.LAN
    val selectedHost = LocalApiRules.snippetHostFromEntries(settings.bindMode, localAddresses)
    val endpointUrl = LocalApiRules.mcpEndpointUrl(selectedHost, settings.port)
    val alternateHost = if (isLan) {
        LocalApiRules.alternateLanHostFromEntries(localAddresses, selectedHost)
    } else {
        null
    }
    val agentPrompt = LocalApiRules.agentSetupPrompt(
        endpointUrl = endpointUrl,
        port = settings.port,
        scopesLabel = LocalApiRules.scopeChipLabel(
            settings.writeEnabled,
            settings.updateEnabled,
            settings.deleteEnabled,
        ),
        isLan = isLan,
    )

    // ── Card 1: Server ─────────────────────────────────────────────
    EssenciaCard(padding = EssenciaSpacing.md) {
        SettingsCardTitle("Local API server")
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        SettingsCardDescription(
            "Serves MCP and HTTP endpoints from this phone's " +
                "vault. Off by default; nothing listens until you " +
                "start it.",
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
        SettingsSwitchSection(
            title = "Run server",
            description = "Runs as a visible foreground service " +
                "with a Stop action; it never starts by itself.",
            checked = status.running || status.starting,
            enabled = !busy,
            onCheckedChange = ::setEnabled,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaDivider()
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        Text(
            text = "Reach",
            color = EssenciaTheme.colors.textPrimary,
            fontSize = EssenciaTypeSizes.body,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        EssenciaPillRow {
            EssenciaPill(
                label = "Loopback",
                selected = settings.bindMode == LocalApiBindMode.LOOPBACK,
                modifier = Modifier.weight(1f),
                onClick = { updateSettings { it.copy(bindMode = LocalApiBindMode.LOOPBACK) } },
            )
            EssenciaPill(
                label = "LAN / Tailscale",
                selected = settings.bindMode == LocalApiBindMode.LAN,
                modifier = Modifier.weight(1f),
                onClick = { updateSettings { it.copy(bindMode = LocalApiBindMode.LAN) } },
            )
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        Text(
            text = if (settings.bindMode == LocalApiBindMode.LOOPBACK) {
                "Only this phone can reach it. From a computer: " +
                    "adb forward tcp:${settings.port} tcp:${settings.port}"
            } else {
                "Any device on the network can attempt a connection " +
                    "— use only on trusted Wi-Fi or Tailscale."
            },
            color = EssenciaTheme.colors.textSecondary,
            fontSize = EssenciaTypeSizes.small,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaDivider()
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "Port",
                color = EssenciaTheme.colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                modifier = Modifier.weight(1f),
                maxLines = 1,
            )
            EssenciaButton(
                label = "−",
                variant = EssenciaButtonVariant.Ghost,
                enabled = !busy && settings.port > LocalApiRules.MIN_PORT,
                onClick = { setPort(settings.port - 1) },
            )
            Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
            Text(
                text = settings.port.toString(),
                color = EssenciaTheme.colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontFamily = FontFamily.Monospace,
                style = TextStyle(fontFeatureSettings = "tnum"),
                modifier = Modifier.padding(horizontal = EssenciaSpacing.sm),
            )
            Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
            EssenciaButton(
                label = "+",
                variant = EssenciaButtonVariant.Ghost,
                enabled = !busy && settings.port < LocalApiRules.MAX_PORT,
                onClick = { setPort(settings.port + 1) },
            )
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
        when {
            status.error != null -> EssenciaBanner(
                message = status.error!!,
                tone = EssenciaBannerTone.Error,
                onDismiss = { LocalApiStateHolder.set(status.copy(error = null)) },
            )
            busy -> Text(
                text = "Starting…",
                color = EssenciaTheme.colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
            status.running -> Text(
                // Live readout: the scopes the RUNNING server actually
                // committed (status.scopes), never the stored toggles.
                text = "Listening on ${status.bindAddr} · " +
                    status.scopes.joinToString(" · ") { it.uppercase() },
                color = EssenciaTheme.colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
                fontFamily = FontFamily.Monospace,
                style = TextStyle(fontFeatureSettings = "tnum"),
            )
            else -> Text(
                text = "Stopped",
                color = EssenciaTheme.colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
        }
    }

    Spacer(modifier = Modifier.height(EssenciaSpacing.md))

    // ── Card 2: Access ─────────────────────────────────────────────
    EssenciaCard(padding = EssenciaSpacing.md) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "Access",
                color = EssenciaTheme.colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
                maxLines = 1,
            )
            EssenciaStatusChip(
                label = LocalApiRules.scopeChipLabel(
                    settings.writeEnabled,
                    settings.updateEnabled,
                    settings.deleteEnabled,
                ),
            )
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
        SettingsCardDescription(
            "Every request needs this bearer token. It is stored " +
                "encrypted under Android Keystore and never logged.",
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
        val currentToken = token
        if (currentToken == null) {
            EssenciaButton(
                label = "Generate token",
                modifier = Modifier.fillMaxWidth(),
                variant = EssenciaButtonVariant.Primary,
                onClick = ::regenerateToken,
            )
        } else {
            // Corner copy icon (2026-12-22 maintainer request): the
            // token panel carries its own copy glyph — the separate
            // "Copy token" button row is gone. Sensitive clip: the
            // bearer token grants Local API access, so the copy is
            // flagged IS_SENSITIVE and never lands in a preview.
            SettingsMonoPanel(
                if (revealed) currentToken else LocalApiRules.maskToken(currentToken),
                onCopy = {
                    val copied = ClipboardWriter.writeSensitiveText(context, currentToken)
                    AppToasts.notify(
                        context,
                        if (copied) "Token copied" else "Token not copied",
                        showCopy = false,
                    )
                },
                copyDescription = "Copy token",
                centered = true,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            // Reveal + Regenerate side by side (2026-12-22 field
            // feedback): equal-weight row, both the visible Secondary
            // pill like the other text buttons (Regenerate was Ghost —
            // reads as plain text, not a button).
            Row(horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md)) {
                EssenciaButton(
                    label = if (revealed) "Hide" else "Reveal",
                    modifier = Modifier.weight(1f),
                    variant = EssenciaButtonVariant.Secondary,
                    onClick = { revealed = !revealed },
                )
                EssenciaButton(
                    label = "Regenerate",
                    modifier = Modifier.weight(1f),
                    variant = EssenciaButtonVariant.Secondary,
                    onClick = { pendingRegenerate = true },
                )
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaDivider()
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Text(
                text = "MCP endpoint",
                color = EssenciaTheme.colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
            // Corner copy glyph replaces the separate "Copy URL"
            // button (2026-12-22 maintainer request).
            SettingsMonoPanel(
                endpointUrl,
                onCopy = {
                    clipboard.setText(AnnotatedString(endpointUrl))
                    AppToasts.notify(context, "Endpoint URL copied", showCopy = false)
                },
                copyDescription = "Copy endpoint URL",
                centered = true,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
            Text(
                text = "Copy this setup prompt into your MCP agent. " +
                    "Paste the token separately when it asks — the prompt " +
                    "never contains the token.",
                color = EssenciaTheme.colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
            if (alternateHost != null) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                Text(
                    text = "Alternate: $alternateHost",
                    color = EssenciaTheme.colors.textSecondary,
                    fontSize = EssenciaTypeSizes.small,
                    fontFamily = FontFamily.Monospace,
                    style = TextStyle(fontFeatureSettings = "tnum"),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (isLan && selectedHost == LocalApiRules.LAN_HOST_PLACEHOLDER) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                Text(
                    text = "No LAN or Tailscale address is visible yet. " +
                        "Connect to the network, then reopen this page.",
                    color = EssenciaTheme.colors.textSecondary,
                    fontSize = EssenciaTypeSizes.small,
                )
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaButton(
                label = "Copy prompt for agent",
                modifier = Modifier.fillMaxWidth(),
                variant = EssenciaButtonVariant.Secondary,
                onClick = {
                    clipboard.setText(AnnotatedString(agentPrompt))
                    AppToasts.notify(context, "Agent setup prompt copied", showCopy = false)
                },
            )
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
        EssenciaDivider()
        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
        // Overview above the scopes (2026-12-22 maintainer request):
        // one live at-a-glance readout — server state, reach, port,
        // and the committed scope set — so the picture is verifiable
        // before/after toggling scopes. Honest values only: the
        // running server's committed scopes ride status.scopes.
        Text(
            text = "Overview",
            color = EssenciaTheme.colors.textPrimary,
            fontSize = EssenciaTypeSizes.body,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        SettingsMonoPanel(
            buildString {
                appendLine(
                    "Server   " + when {
                        status.running -> "listening"
                        status.starting -> "starting"
                        else -> "stopped"
                    },
                )
                appendLine(
                    "Reach    " + if (isLan) "LAN / Tailscale" else "Loopback",
                )
                appendLine("Port     ${settings.port}")
                append(
                    "Scopes   " + if (status.running) {
                        status.scopes.joinToString(" · ") { it.uppercase() }
                            .ifBlank { "READ" }
                    } else {
                        LocalApiRules.scopeChipLabel(
                            settings.writeEnabled,
                            settings.updateEnabled,
                            settings.deleteEnabled,
                        )
                    },
                )
            },
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
        Text(
            text = "Permissions",
            color = EssenciaTheme.colors.textPrimary,
            fontSize = EssenciaTypeSizes.body,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        Text(
            text = LocalApiRules.scopeSummary(
                settings.writeEnabled,
                settings.updateEnabled,
                settings.deleteEnabled,
            ),
            color = EssenciaTheme.colors.textSecondary,
            fontSize = EssenciaTypeSizes.small,
        )
        // The LAN+mutable warning floats as a pinned toast above the
        // dock (2026-12-22 maintainer request) — the LaunchedEffect
        // near the top of this page owns show/hide/dismiss; no inline
        // banner lives in this card anymore.
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        SettingsSwitchSection(
            title = "Write",
            description = "Let clients create captures, tasks, and collections.",
            checked = settings.writeEnabled,
            enabled = !busy,
            onCheckedChange = { checked ->
                updateSettings { it.copy(writeEnabled = checked) }
            },
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaDivider()
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        SettingsSwitchSection(
            title = "Update",
            description = "Let clients patch captures and tasks, rename collections, and restore from Trash.",
            checked = settings.updateEnabled,
            enabled = !busy,
            onCheckedChange = { checked ->
                updateSettings { it.copy(updateEnabled = checked) }
            },
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaDivider()
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        SettingsSwitchSection(
            title = "Delete",
            description = "Let clients move captures to Trash and tombstone tasks and collections.",
            checked = settings.deleteEnabled,
            enabled = !busy,
            onCheckedChange = { checked ->
                updateSettings { it.copy(deleteEnabled = checked) }
            },
        )
    }

    if (pendingRegenerate) {
        EssenciaModalSheet(onDismiss = { pendingRegenerate = false }) {
            Text(
                "Regenerate token?",
                color = EssenciaTheme.colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Text(
                "Every client using the current token loses access " +
                    "until you update it. A running server restarts " +
                    "with the new token.",
                color = EssenciaTheme.colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaDivider()
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
            ) {
                EssenciaButton(
                    modifier = Modifier.weight(1f),
                    label = "Cancel",
                    variant = EssenciaButtonVariant.Ghost,
                    onClick = { pendingRegenerate = false },
                )
                EssenciaButton(
                    modifier = Modifier.weight(1f),
                    label = "Regenerate",
                    variant = EssenciaButtonVariant.Destructive,
                    onClick = {
                        pendingRegenerate = false
                        regenerateToken()
                    },
                )
            }
        }
    }
}