package dev.essencia.mobile.localapi

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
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
import androidx.compose.runtime.setValue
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
import kotlinx.coroutines.withContext
import dev.essencia.mobile.capture.ClipboardWriter
import dev.essencia.mobile.components.AppToasts
import dev.essencia.mobile.components.EssenciaBanner
import dev.essencia.mobile.components.EssenciaBannerTone
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.EssenciaPill
import dev.essencia.mobile.components.EssenciaPillRow
import dev.essencia.mobile.setup.SettingsMonoPanel
import dev.essencia.mobile.setup.SettingsSwitchSection
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes

/**
 * Shared Local API / MCP UI plumbing (post-v0.6.2 dedup): host
 * discovery, the LAN+mutable warning toast, the notification-permission
 * gated service start/stop, the bind-mode pills, the live status
 * readout, the MCP endpoint copy block, the sensitive token clipboard
 * copy, and the Write/Update/Delete permissions toggles — used by
 * [dev.essencia.mobile.setup.SettingsLocalApiPage] and
 * [dev.essencia.mobile.onboarding.OnboardingMcpStep] so the two
 * surfaces never drift apart in copy or behavior.
 */

/** Zero-permission host discovery refreshes when the page resumes and
 *  when the bind mode changes. Enumeration is defensive and off the
 *  main thread; failure degrades to the existing clear placeholder. */
@Composable
internal fun rememberLocalApiAddresses(
    bindMode: LocalApiBindMode,
): List<LocalApiRules.DetectedIpv4> {
    var addresses by remember {
        mutableStateOf(emptyList<LocalApiRules.DetectedIpv4>())
    }
    var resumeTick by remember { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) resumeTick++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(bindMode, resumeTick) {
        addresses = withContext(Dispatchers.IO) {
            LocalApiRules.detectLocalIpv4Entries()
        }
    }
    return addresses
}

/** ADR-0106 LAN+mutable warning (2026-12-22 maintainer request):
 *  floats as a pinned toast with the Close action above the dock —
 *  never inline in the Permissions card. A dismissal stays dismissed
 *  until the condition itself changes; the reset on inactive makes a
 *  later re-enable warn again. */
@Composable
internal fun LocalApiLanMutableWarningEffect(
    isLan: Boolean,
    writeEnabled: Boolean,
    updateEnabled: Boolean,
    deleteEnabled: Boolean,
) {
    val warningActive = isLan &&
        !LocalApiRules.isReadOnly(writeEnabled, updateEnabled, deleteEnabled)
    var warningDismissed by remember { mutableStateOf(false) }
    // Pairing-toast precedent (v0.6.2 e9bc1e5): the pinned warning
    // never lingers after the reader leaves the screen — hide on
    // dispose so Settings/Onboarding exits clear it.
    DisposableEffect(Unit) {
        onDispose { AppToasts.hide(LocalApiRules.LAN_MUTABLE_WARNING) }
    }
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
}

/** Android 13+ notification permission is asked at this user-initiated
 *  moment; the start proceeds either way (the service guard skips live
 *  updates when denied). [bindModeOverride]/[readOnlyOverride] attach
 *  their service extras only when non-null — a null override lets the
 *  service read the persisted settings unchanged. */
@Composable
internal fun rememberLocalApiStarter(): (LocalApiBindMode?, Boolean?) -> Unit {
    val context = LocalContext.current
    val notifPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* no dead end: the server runs regardless */ }
    return { bindModeOverride, readOnlyOverride ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        val intent = Intent(context, LocalApiService::class.java)
        if (bindModeOverride != null) {
            intent.putExtra(LocalApiService.EXTRA_BIND_MODE, bindModeOverride.name)
        }
        if (readOnlyOverride != null) {
            intent.putExtra(LocalApiService.EXTRA_READ_ONLY, readOnlyOverride)
        }
        ContextCompat.startForegroundService(context, intent)
    }
}

/** Stop only a server this screen actually started or observed
 *  running — a stopped server stays stopped, silently. */
internal fun stopLocalApiService(context: Context, status: LocalApiUiStatus) {
    if (status.running || status.starting) {
        ContextCompat.startForegroundService(
            context,
            Intent(context, LocalApiService::class.java)
                .setAction(LocalApiService.ACTION_STOP),
        )
    }
}

/** Loopback/LAN bind pills plus the STE100 reach helper text. */
@Composable
internal fun LocalApiBindModePicker(
    bindMode: LocalApiBindMode,
    port: Int,
    onSelect: (LocalApiBindMode) -> Unit,
) {
    val colors = EssenciaTheme.colors
    EssenciaPillRow {
        EssenciaPill(
            label = "Loopback",
            selected = bindMode == LocalApiBindMode.LOOPBACK,
            modifier = Modifier.weight(1f),
            onClick = { onSelect(LocalApiBindMode.LOOPBACK) },
        )
        EssenciaPill(
            label = "LAN / Tailscale",
            selected = bindMode == LocalApiBindMode.LAN,
            modifier = Modifier.weight(1f),
            onClick = { onSelect(LocalApiBindMode.LAN) },
        )
    }
    Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
    Text(
        text = if (bindMode == LocalApiBindMode.LOOPBACK) {
            "Allow connections from this phone only. From a " +
                "computer, run: adb forward tcp:$port tcp:$port"
        } else {
            "Allow connections from devices on your network. " +
                "Use only on trusted Wi-Fi or Tailscale."
        },
        color = colors.textSecondary,
        fontSize = EssenciaTypeSizes.small,
    )
}

/** Live service readout: error banner (dismiss clears the error),
 *  Starting…, the tabular-mono listening line with the RUNNING
 *  server's committed scopes, or Stopped. */
@Composable
internal fun LocalApiLiveStatusLine(status: LocalApiUiStatus) {
    val colors = EssenciaTheme.colors
    when {
        status.error != null -> EssenciaBanner(
            message = status.error,
            tone = EssenciaBannerTone.Error,
            onDismiss = { LocalApiStateHolder.set(status.copy(error = null)) },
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
}

/** MCP endpoint copy block: URL panel with its corner copy glyph, the
 *  setup-prompt helper, the optional alternate host, the optional
 *  no-address hint ([emptyLanHint] tail: "reopen this page" in
 *  Settings, "return to this step" in Onboarding), and the Copy
 *  prompt button. */
@Composable
internal fun LocalApiEndpointSection(
    endpointUrl: String,
    alternateHost: String?,
    isLan: Boolean,
    selectedHost: String,
    agentPrompt: String,
    emptyLanHint: String,
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    Text(
        text = "MCP endpoint",
        color = colors.textPrimary,
        fontSize = EssenciaTypeSizes.body,
        fontWeight = FontWeight.SemiBold,
    )
    Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
    SettingsMonoPanel(
        endpointUrl,
        onCopy = {
            clipboard.setText(AnnotatedString(endpointUrl))
            AppToasts.notify(context, "Endpoint URL copied", showCopy = false)
        },
        copyDescription = "Copy endpoint URL",
    )
    Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
    Text(
        text = "Copy this setup prompt into your MCP agent. " +
            "Paste the token separately when requested; the " +
            "prompt omits the token.",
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
            text = "No LAN or Tailscale address is visible yet. " +
                "Connect to the network, then $emptyLanHint.",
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
}

/** Sensitive bearer-token clipboard copy (2026-12-22 security): the
 *  token grants Local API access, so the clip is flagged IS_SENSITIVE
 *  and never lands in a preview. The confirmation toast never offers
 *  to copy the confirmation itself. */
internal fun copyLocalApiTokenSensitive(context: Context, token: String) {
    val copied = ClipboardWriter.writeSensitiveText(context, token)
    AppToasts.notify(
        context,
        if (copied) "Token copied" else "Token not copied",
        showCopy = false,
    )
}

/** ADR-0106 Write/Update/Delete scope toggles with the STE100
 *  descriptions shared by Settings and Onboarding. */
@Composable
internal fun LocalApiPermissionsSection(
    writeEnabled: Boolean,
    updateEnabled: Boolean,
    deleteEnabled: Boolean,
    enabled: Boolean,
    onWriteChange: (Boolean) -> Unit,
    onUpdateChange: (Boolean) -> Unit,
    onDeleteChange: (Boolean) -> Unit,
) {
    val colors = EssenciaTheme.colors
    Text(
        text = "Permissions",
        color = colors.textPrimary,
        fontSize = EssenciaTypeSizes.body,
        fontWeight = FontWeight.SemiBold,
    )
    Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
    Text(
        text = LocalApiRules.scopeSummary(
            writeEnabled,
            updateEnabled,
            deleteEnabled,
        ),
        color = colors.textSecondary,
        fontSize = EssenciaTypeSizes.small,
    )
    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
    SettingsSwitchSection(
        title = "Write",
        description = "Allow clients to create captures, tasks, " +
            "and collections.",
        checked = writeEnabled,
        enabled = enabled,
        onCheckedChange = onWriteChange,
    )
    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
    EssenciaDivider()
    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
    SettingsSwitchSection(
        title = "Update",
        description = "Allow clients to edit captures and tasks, " +
            "rename collections, and restore items from Trash.",
        checked = updateEnabled,
        enabled = enabled,
        onCheckedChange = onUpdateChange,
    )
    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
    EssenciaDivider()
    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
    SettingsSwitchSection(
        title = "Delete",
        description = "Allow clients to move captures to Trash " +
            "and delete tasks and collections.",
        checked = deleteEnabled,
        enabled = enabled,
        onCheckedChange = onDeleteChange,
    )
}