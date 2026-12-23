package dev.essencia.mobile.setup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.EssenciaModalSheet
import dev.essencia.mobile.components.EssenciaStatusChip
import dev.essencia.mobile.components.SecureScreenEffect
import dev.essencia.mobile.localapi.LocalApiBindMode
import dev.essencia.mobile.localapi.LocalApiBindModePicker
import dev.essencia.mobile.localapi.LocalApiEndpointSection
import dev.essencia.mobile.localapi.LocalApiLiveStatusLine
import dev.essencia.mobile.localapi.LocalApiLanMutableWarningEffect
import dev.essencia.mobile.localapi.LocalApiPermissionsSection
import dev.essencia.mobile.localapi.LocalApiRules
import dev.essencia.mobile.localapi.LocalApiSettings
import dev.essencia.mobile.localapi.LocalApiStateHolder
import dev.essencia.mobile.localapi.LocalApiStore
import dev.essencia.mobile.localapi.copyLocalApiTokenSensitive
import dev.essencia.mobile.localapi.rememberLocalApiAddresses
import dev.essencia.mobile.localapi.rememberLocalApiStarter
import dev.essencia.mobile.localapi.stopLocalApiService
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
 * foreground [dev.essencia.mobile.localapi.LocalApiService]; status
 * arrives via [LocalApiStateHolder] — no polling loop. ADR-0106: the
 * scope toggles persist and restart a running server in place; the
 * chip mirrors the enabled set.
 */
@Composable
internal fun SettingsLocalApiPage() {
    val context = LocalContext.current
    val status by LocalApiStateHolder.status.collectAsState()
    val store = remember(context) { LocalApiStore(context) }
    var settings by remember { mutableStateOf(store.loadSettings()) }
    var token by remember { mutableStateOf(store.loadToken()) }
    var revealed by remember { mutableStateOf(false) }
    // Regenerate is destructive for existing clients (old tokens stop
    // working): confirm in a sheet first, never on a bare tap.
    var pendingRegenerate by remember { mutableStateOf(false) }
    val isLan = settings.bindMode == LocalApiBindMode.LAN

    // The revealed bearer token grants Local API access, so the window
    // carries FLAG_SECURE while it is on screen (2026-12-22 security):
    // a screenshot or the recents thumbnail must never capture it.
    SecureScreenEffect(revealed && token != null)

    // Zero-permission host discovery refreshes when the page resumes
    // and when the user changes bind mode (shared with Onboarding).
    val localAddresses = rememberLocalApiAddresses(settings.bindMode)

    // The service generates + persists the bearer token on first
    // start; reload it once the server is up so the Access card
    // shows the live token instead of "Generate token".
    LaunchedEffect(status.running) {
        if (status.running && token == null) {
            token = store.loadToken()
        }
    }

    // ADR-0106 LAN+mutable warning floats as a pinned toast above the
    // dock (2026-12-22 maintainer request) — the shared effect owns
    // show/hide/dismiss; no inline banner lives in this page.
    LocalApiLanMutableWarningEffect(
        isLan = isLan,
        writeEnabled = settings.writeEnabled,
        updateEnabled = settings.updateEnabled,
        deleteEnabled = settings.deleteEnabled,
    )

    val startLocalApi = rememberLocalApiStarter()

    fun setEnabled(enabled: Boolean) {
        // The switch is bound to live service status, not the stored
        // enabled flag; only drive start/stop here. Null overrides let
        // LocalApiService read the persisted settings unchanged.
        if (enabled) {
            startLocalApi(null, null)
        } else {
            stopLocalApiService(context, status)
        }
    }

    /** Persist a config change; a running server restarts in place so
     *  bind/port edits take effect immediately. */
    fun updateSettings(transform: (LocalApiSettings) -> LocalApiSettings) {
        settings = transform(settings)
        store.saveSettings(settings)
        if (status.running || status.starting) startLocalApi(null, null)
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
        if (status.running || status.starting) startLocalApi(null, null)
    }

    val busy = status.starting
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
            "Expose vault tools over a local port. Restrict bind " +
                "address and read/write scopes.",
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
        SettingsSwitchSection(
            title = "Run server",
            description = "Run as a foreground service with a Stop " +
                "notification action. The server never starts " +
                "automatically.",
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
        LocalApiBindModePicker(
            bindMode = settings.bindMode,
            port = settings.port,
            onSelect = { mode ->
                updateSettings { it.copy(bindMode = mode) }
            },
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
        LocalApiLiveStatusLine(status)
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
            "Every request requires this bearer token. Android " +
                "Keystore encrypts the token, and Essencia never " +
                "logs it.",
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
                onCopy = { copyLocalApiTokenSensitive(context, currentToken) },
                copyDescription = "Copy token",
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
            // Corner copy glyph replaces the separate "Copy URL"
            // button (2026-12-22 maintainer request).
            LocalApiEndpointSection(
                endpointUrl = endpointUrl,
                alternateHost = alternateHost,
                isLan = isLan,
                selectedHost = selectedHost,
                agentPrompt = agentPrompt,
                emptyLanHint = "reopen this page",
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
        // The LAN+mutable warning floats as a pinned toast above the
        // dock (2026-12-22 maintainer request) — the shared effect
        // near the top of this page owns show/hide/dismiss; no inline
        // banner lives in this card anymore.
        LocalApiPermissionsSection(
            writeEnabled = settings.writeEnabled,
            updateEnabled = settings.updateEnabled,
            deleteEnabled = settings.deleteEnabled,
            enabled = !busy,
            onWriteChange = { checked ->
                updateSettings { it.copy(writeEnabled = checked) }
            },
            onUpdateChange = { checked ->
                updateSettings { it.copy(updateEnabled = checked) }
            },
            onDeleteChange = { checked ->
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