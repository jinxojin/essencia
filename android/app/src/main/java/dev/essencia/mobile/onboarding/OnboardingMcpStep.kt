package dev.essencia.mobile.onboarding

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import dev.essencia.mobile.capture.ClipboardWriter
import dev.essencia.mobile.components.AppToasts
import dev.essencia.mobile.components.EssenciaBanner
import dev.essencia.mobile.components.EssenciaBannerTone
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.EssenciaPill
import dev.essencia.mobile.components.EssenciaPillRow
import dev.essencia.mobile.components.EssenciaSectionLabel
import dev.essencia.mobile.components.EssenciaStatusChip
import dev.essencia.mobile.components.EssenciaSwitch
import dev.essencia.mobile.localapi.LocalApiBindMode
import dev.essencia.mobile.localapi.LocalApiRules
import dev.essencia.mobile.localapi.LocalApiService
import dev.essencia.mobile.localapi.LocalApiStateHolder
import dev.essencia.mobile.localapi.LocalApiStore
import dev.essencia.mobile.setup.SettingsCardDescription
import dev.essencia.mobile.setup.SettingsCardTitle
import dev.essencia.mobile.setup.SettingsMonoPanel
import dev.essencia.mobile.setup.SettingsSwitchSection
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
    val clipboard = LocalClipboardManager.current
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
    var localAddresses by remember { mutableStateOf(emptyList<LocalApiRules.DetectedIpv4>()) }
    var resumeTick by remember { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    val permissionsVisible = shouldShowMcpPermissions(
        serverRunning = status.running || status.starting,
        clientConnected = status.lastConnectedClient != null,
    )

    // Zero-permission host discovery refreshes on resume and bind-mode
    // changes; failure degrades honestly to the clear placeholder.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) resumeTick++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(bindMode, resumeTick) {
        localAddresses = withContext(Dispatchers.IO) {
            LocalApiRules.detectLocalIpv4Entries()
        }
    }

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
    val notifPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* no dead end: the server runs regardless */ }

    fun startServer(readOnly: Boolean = true) {
        mcpStarted.value = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        ContextCompat.startForegroundService(
            context,
            Intent(context, LocalApiService::class.java)
                .putExtra(LocalApiService.EXTRA_BIND_MODE, bindMode.name)
                .putExtra(LocalApiService.EXTRA_READ_ONLY, readOnly),
        )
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
        if (status.running || status.starting) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, LocalApiService::class.java)
                    .setAction(LocalApiService.ACTION_STOP),
            )
        }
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
    val warningActive = isLan &&
        !LocalApiRules.isReadOnly(scopeWrite, scopeUpdate, scopeDelete)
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
            "A client is connected. Choose what it may do in your vault — " +
                "the server restarts with the selected scopes."
        } else {
            "Serve your vault to MCP clients and local tools. This step " +
                "runs a read-only server — clients can read, never create, " +
                "change, or delete."
        },
    )
    Spacer(modifier = Modifier.height(EssenciaSpacing.smd))

    if (permissionsVisible) {
        // Permissions box (2026-12-22 maintainer decision, amends
        // ADR-0108 phase 4): visible only after a client connected
        // successfully — the initial read-only card leaves and this
        // box takes its place. Toggles persist and restart in place.
        EssenciaCard(padding = EssenciaSpacing.md) {
            Text(
                text = "Permissions",
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
            Text(
                text = LocalApiRules.scopeSummary(scopeWrite, scopeUpdate, scopeDelete),
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
            // ADR-0106 LAN+mutable warning floats as a pinned toast
            // above the dock (2026-12-22 maintainer request) — the
            // LaunchedEffect near the top of this composable owns
            // show/hide/dismiss; nothing inline lives in this card.
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            SettingsSwitchSection(
                title = "Write",
                description = "Let clients create captures, tasks, and collections.",
                checked = scopeWrite,
                enabled = !status.starting,
                onCheckedChange = { checked ->
                    setScope(write = checked, update = scopeUpdate, delete = scopeDelete)
                },
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaDivider()
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            SettingsSwitchSection(
                title = "Update",
                description = "Let clients patch captures and tasks, rename " +
                    "collections, and restore from Trash.",
                checked = scopeUpdate,
                enabled = !status.starting,
                onCheckedChange = { checked ->
                    setScope(write = scopeWrite, update = checked, delete = scopeDelete)
                },
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaDivider()
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            SettingsSwitchSection(
                title = "Delete",
                description = "Let clients move captures to Trash and " +
                    "tombstone tasks and collections.",
                checked = scopeDelete,
                enabled = !status.starting,
                onCheckedChange = { checked ->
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
                    text = "Foreground service with a Stop action; it " +
                        "never starts by itself.",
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
        EssenciaPillRow {
            EssenciaPill(
                label = "Loopback",
                selected = bindMode == LocalApiBindMode.LOOPBACK,
                modifier = Modifier.weight(1f),
                onClick = { setBindMode(LocalApiBindMode.LOOPBACK) },
            )
            EssenciaPill(
                label = "LAN / Tailscale",
                selected = bindMode == LocalApiBindMode.LAN,
                modifier = Modifier.weight(1f),
                onClick = { setBindMode(LocalApiBindMode.LAN) },
            )
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        Text(
            text = if (bindMode == LocalApiBindMode.LOOPBACK) {
                "Only this phone can reach it. From a computer: " +
                    "adb forward tcp:${settings.port} tcp:${settings.port}"
            } else {
                "Any device on the network can attempt a connection — " +
                    "use only on trusted Wi-Fi or Tailscale."
            },
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.small,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaDivider()
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        when {
            status.error != null -> EssenciaBanner(
                message = status.error!!,
                tone = EssenciaBannerTone.Error,
                onDismiss = {
                    LocalApiStateHolder.set(status.copy(error = null))
                },
            )
            status.starting -> Text(
                text = "Starting…",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
            status.running -> Text(
                text = "Listening on ${status.bindAddr} · " +
                    status.scopes.joinToString(" · ") { it.uppercase() },
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
                fontFamily = FontFamily.Monospace,
                style = TextStyle(fontFeatureSettings = "tnum"),
            )
            else -> Text(
                text = "Stopped",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
        }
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
        Text(
            text = "MCP endpoint",
            color = colors.textPrimary,
            fontSize = EssenciaTypeSizes.body,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        // Corner copy glyph (2026-12-22 maintainer request): the
        // endpoint panel carries its own copy icon — the old
        // "Copy URL" button is gone.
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
            text = "Copy this setup prompt into your MCP agent. Paste the " +
                "token separately when it asks — the prompt never contains " +
                "the token.",
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.small,
        )
        if (alternateHost != null) {
            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
            Text(
                text = "Alternate: $alternateHost",
                color = colors.textSecondary,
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
                text = "No LAN or Tailscale address is visible yet. Connect " +
                    "to the network, then return to this step.",
                color = colors.textSecondary,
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
        Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
        // Masked token panel with its own corner copy glyph (2026-12-22
        // maintainer request) — the old "Copy token" button is gone.
        val currentToken = token
        if (currentToken != null) {
            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
            SettingsMonoPanel(
                LocalApiRules.maskToken(currentToken),
                onCopy = {
                    // Sensitive clip (2026-12-22 security): the bearer
                    // token grants Local API access, so the copy is
                    // flagged IS_SENSITIVE and never lands in a preview.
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