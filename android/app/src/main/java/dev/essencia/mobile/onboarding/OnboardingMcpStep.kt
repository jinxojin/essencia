package dev.essencia.mobile.onboarding

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import kotlinx.coroutines.delay
import dev.essencia.mobile.components.AppToasts
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.EssenciaSectionLabel
import dev.essencia.mobile.components.EssenciaStatusChip
import dev.essencia.mobile.components.EssenciaSwitch
import dev.essencia.mobile.localapi.LocalApiBindMode
import dev.essencia.mobile.localapi.LocalApiBindModePicker
import dev.essencia.mobile.localapi.LocalApiEndpointSection
import dev.essencia.mobile.localapi.LocalApiLanMutableWarningEffect
import dev.essencia.mobile.localapi.LocalApiLiveStatusLine
import dev.essencia.mobile.localapi.LocalApiPermissionsSection
import dev.essencia.mobile.localapi.LocalApiRules
import dev.essencia.mobile.localapi.LocalApiStateHolder
import dev.essencia.mobile.localapi.LocalApiStore
import dev.essencia.mobile.localapi.copyLocalApiTokenSensitive
import dev.essencia.mobile.localapi.rememberLocalApiAddresses
import dev.essencia.mobile.localapi.rememberLocalApiStarter
import dev.essencia.mobile.localapi.stopLocalApiService
import dev.essencia.mobile.setup.SettingsCardDescription
import dev.essencia.mobile.setup.SettingsCardTitle
import dev.essencia.mobile.setup.SettingsMonoPanel
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes

/** Pure auto-finish rule (2026-12-22 polish; amended same day for
 *  onboarding scope picking): fires only when this step started the
 *  server AND a client that was not already connected at mount
 *  connects AND the owner applied a scope selection ([scopesApplied] —
 *  the Permissions box is the step's decision point, so an auto-exit
 *  never skips it). The mount baseline [initialClientAtMs] (null when
 *  no client was seen yet) guarantees a stale [lastConnectedClient] in
 *  revisit mode never triggers an immediate exit — only a strictly new
 *  connection timestamp counts. */
internal fun shouldAutoFinishMcp(
    startedInOnboarding: Boolean,
    initialClientAtMs: Long?,
    currentClientAtMs: Long?,
    scopesApplied: Boolean,
): Boolean {
    if (!startedInOnboarding || currentClientAtMs == null) return false
    if (!scopesApplied) return false
    return initialClientAtMs == null || currentClientAtMs != initialClientAtMs
}

/** Permissions-box visibility (2026-12-22 maintainer decision,
 *  amends ADR-0108 phase 4): the scope-selection box appears only
 *  once the MCP server is running AND a client has connected
 *  successfully — never before, so the initial read-only state stays
 *  the only surface until a real client is authenticated. */
internal fun shouldShowMcpPermissions(
    serverRunning: Boolean,
    clientConnected: Boolean,
): Boolean = serverRunning && clientConnected

/**
 * Step 4 — Local API / MCP (ADR-0108 phase 4, amended 2026-12-22):
 * explicitly optional. The server starts read-only (EXTRA_READ_ONLY) —
 * bind pills pick loopback vs LAN for this start only, and the URL/token
 * copy pair plus the live "clients seen" badge ([LocalApiStateHolder]
 * client activity) are the honest surface. Once a client has connected
 * successfully ([shouldShowMcpPermissions]), the page refreshes: the
 * initial read-only card is replaced by a Permissions box — the
 * ADR-0106 scope toggles (Write/Update/Delete). Selections persist to
 * the owner's flags and restart the server in place with the chosen
 * scopes; until then the running server stays read-only. Finish is the
 * shell's floating bottom CTA (2026-12-22: the tour's one Execute — the
 * step no longer renders its own); the shell's exit safety stops a
 * server this step started when no client ever connected. A fresh
 * authenticated client on a server this step started auto-finishes the
 * tour ~1.5 s after a confirmation toast (2026-12-22 polish, see
 * [shouldAutoFinishMcp]).
 */
@Composable
internal fun OnboardingMcpStep(
    mcpStarted: MutableState<Boolean>,
    onFinish: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    val status by LocalApiStateHolder.status.collectAsState()
    val store = remember(context) { LocalApiStore(context) }
    // Read-only use of the persisted config until a scope toggle applies.
    val settings = remember { store.loadSettings() }
    var bindMode by remember { mutableStateOf(settings.bindMode) }
    // Scope toggles in the Permissions box: seeded from the persisted
    // ADR-0106 flags; a toggle persists the new set and restarts the
    // server without EXTRA_READ_ONLY so the choice applies at once.
    var scopeWrite by remember { mutableStateOf(settings.writeEnabled) }
    var scopeUpdate by remember { mutableStateOf(settings.updateEnabled) }
    var scopeDelete by remember { mutableStateOf(settings.deleteEnabled) }
    var scopesApplied by remember { mutableStateOf(false) }
    var token by remember { mutableStateOf(store.loadToken()) }
    val permissionsVisible = shouldShowMcpPermissions(
        serverRunning = status.running || status.starting,
        clientConnected = status.lastConnectedClient != null,
    )
    // Zero-permission host discovery refreshes on resume and bind-mode
    // changes; failure degrades honestly to the clear placeholder.
    val localAddresses = rememberLocalApiAddresses(bindMode)

    // The service generates + persists the bearer token on first start;
    // reload once it is running (SettingsLocalApiPage pattern).
    LaunchedEffect(status.running) {
        if (status.running && token == null) {
            token = store.loadToken()
        }
    }

    // Auto-finish on a fresh client (2026-12-22 polish): the baseline is
    // captured once at mount, so a stale lastConnectedClient on a revisit
    // never exits immediately ([shouldAutoFinishMcp]). The delay runs in
    // its own LaunchedEffect(autoFinished) so follow-up MCP calls
    // (tools/list right after initialize) cannot cancel the 1.5 s timer.
    val initialClientAtMs = remember { status.lastConnectedClient?.connectedAtMs }
    var autoFinished by remember { mutableStateOf(false) }
    LaunchedEffect(status.lastConnectedClient, scopesApplied) {
        if (!autoFinished &&
            shouldAutoFinishMcp(
                mcpStarted.value,
                initialClientAtMs,
                status.lastConnectedClient?.connectedAtMs,
                scopesApplied,
            )
        ) {
            autoFinished = true
        }
    }
    LaunchedEffect(autoFinished) {
        if (!autoFinished) return@LaunchedEffect
        AppToasts.notify(context, "Client connected — finishing setup")
        delay(1_500)
        onFinish()
    }
    val startLocalApi = rememberLocalApiStarter()

    fun startServer(readOnly: Boolean = true) {
        mcpStarted.value = true
        startLocalApi(bindMode, readOnly)
    }

    /** Scope toggle apply (2026-12-22): persist the chosen ADR-0106
     *  flags and restart the server without EXTRA_READ_ONLY so the
     *  selection applies immediately. Bind mode/port stay untouched in
     *  storage — the bind pill is a start-only override. */
    fun setScope(write: Boolean, update: Boolean, delete: Boolean) {
        scopeWrite = write
        scopeUpdate = update
        scopeDelete = delete
        scopesApplied = true
        // Reload at save time (2026-12-22 sync audit): the
        // composition-entry snapshot could clobber port/bindMode fields
        // changed elsewhere while this step was open.
        store.saveSettings(
            store.loadSettings().copy(
                writeEnabled = write,
                updateEnabled = update,
                deleteEnabled = delete,
            ),
        )
        if (status.running || status.starting) {
            startServer(readOnly = false)
            AppToasts.notify(context, "Permissions updated — server restarted")
        } else {
            // Server stopped: the flags persist and apply on the next
            // start — never claim a restart that did not happen.
            AppToasts.notify(context, "Permissions saved")
        }
    }

    fun stopServer() {
        // The tour no longer owns a server once stopped (ADR-0108
        // phase 4 fix) — the exit safety must never stop one the owner
        // shut down here.
        mcpStarted.value = false
        stopLocalApiService(context, status)
    }

    fun setBindMode(mode: LocalApiBindMode) {
        bindMode = mode
        // A running server restarts in place with the new bind; an
        // already-applied scope selection survives the restart
        // (readOnly flips off), otherwise the start stays read-only.
        if (status.running || status.starting) startServer(readOnly = !scopesApplied)
    }

    val isLan = bindMode == LocalApiBindMode.LAN
    val selectedHost = LocalApiRules.snippetHostFromEntries(bindMode, localAddresses)
    val endpointUrl = LocalApiRules.mcpEndpointUrl(selectedHost, settings.port)
    // ADR-0106 LAN+mutable warning floats as a pinned toast above the
    // dock (2026-12-22 maintainer request): dismissal stays dismissed
    // until the condition changes; the reset on inactive makes a
    // later re-enable warn again.
    LocalApiLanMutableWarningEffect(
        isLan = isLan,
        writeEnabled = scopeWrite,
        updateEnabled = scopeUpdate,
        deleteEnabled = scopeDelete,
    )
    val alternateHost = if (isLan) {
        LocalApiRules.alternateLanHostFromEntries(localAddresses, selectedHost)
    } else {
        null
    }
    val agentPrompt = LocalApiRules.agentSetupPrompt(
        endpointUrl = endpointUrl,
        port = settings.port,
        scopesLabel = if (scopesApplied) {
            LocalApiRules.scopeChipLabel(scopeWrite, scopeUpdate, scopeDelete)
        } else {
            LocalApiRules.scopeChipLabel(false, false, false)
        },
        isLan = isLan,
    )

    EssenciaSectionLabel("OPTIONAL")
    Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
    SettingsCardTitle("Local API (MCP)")
    Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
    SettingsCardDescription(
        if (permissionsVisible) {
            "A client is connected. Choose vault permissions; the " +
                "server restarts with the selected scopes."
        } else {
            "Serve your vault to MCP clients and local tools. This " +
                "step starts a read-only server."
        },
    )
    Spacer(modifier = Modifier.height(EssenciaSpacing.smd))

    if (permissionsVisible) {
        // Permissions box (2026-12-22 maintainer decision, amends
        // ADR-0108 phase 4): visible only after a client connected
        // successfully — the initial read-only card leaves and this
        // box takes its place. Toggles persist and restart in place.
        EssenciaCard(padding = EssenciaSpacing.md) {
            // ADR-0106 LAN+mutable warning floats as a pinned toast
            // above the dock (2026-12-22 maintainer request) — the
            // shared effect near the top of this composable owns
            // show/hide/dismiss; nothing inline lives in this card.
            LocalApiPermissionsSection(
                writeEnabled = scopeWrite,
                updateEnabled = scopeUpdate,
                deleteEnabled = scopeDelete,
                enabled = !status.starting,
                onWriteChange = { checked ->
                    setScope(write = checked, update = scopeUpdate, delete = scopeDelete)
                },
                onUpdateChange = { checked ->
                    setScope(write = scopeWrite, update = checked, delete = scopeDelete)
                },
                onDeleteChange = { checked ->
                    setScope(write = scopeWrite, update = scopeUpdate, delete = checked)
                },
            )
        }
    } else {
        EssenciaCard(padding = EssenciaSpacing.md) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Run read-only server",
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.body,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "Run as a foreground service with a Stop " +
                        "action. The server never starts automatically.",
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.small,
                )
            }
            Spacer(modifier = Modifier.width(EssenciaSpacing.md))
            EssenciaSwitch(
                checked = status.running || status.starting,
                enabled = !status.starting,
                contentDescription = "Run read-only server",
                onCheckedChange = { enabled ->
                    if (enabled) startServer() else stopServer()
                },
            )
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaDivider()
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        LocalApiBindModePicker(
            bindMode = bindMode,
            port = settings.port,
            onSelect = ::setBindMode,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaDivider()
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        LocalApiLiveStatusLine(status)
        val client = status.lastConnectedClient
        if (client != null) {
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaStatusChip(
                label = "CLIENT: ${client.clientName} · ${client.surface}",
            )
        }
        }
    }

    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
    EssenciaCard(padding = EssenciaSpacing.md) {
        // Corner copy glyph (2026-12-22 maintainer request): the
        // endpoint panel carries its own copy icon — the old
        // "Copy URL" button is gone.
        LocalApiEndpointSection(
            endpointUrl = endpointUrl,
            alternateHost = alternateHost,
            isLan = isLan,
            selectedHost = selectedHost,
            agentPrompt = agentPrompt,
            emptyLanHint = "return to this step",
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
        // Masked token panel with its own corner copy glyph (2026-12-22
        // maintainer request) — the old "Copy token" button is gone.
        val currentToken = token
        if (currentToken != null) {
            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
            SettingsMonoPanel(
                LocalApiRules.maskToken(currentToken),
                // Sensitive clip (2026-12-22 security): the bearer
                // token grants Local API access, so the copy is
                // flagged IS_SENSITIVE and never lands in a preview.
                onCopy = { copyLocalApiTokenSensitive(context, currentToken) },
                copyDescription = "Copy token",
            )
        } else {
            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
            Text(
                text = "Essencia creates the token when the server starts.",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
        }
    }
}