package dev.essencia.mobile.setup

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings as AndroidSettings
import android.view.accessibility.AccessibilityManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.material3.Icon
import androidx.compose.runtime.key
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.capture.CaptureNotification
import dev.essencia.mobile.components.EssenciaPill
import dev.essencia.mobile.components.EssenciaPillRow
import dev.essencia.mobile.components.EssenciaSectionLabel
import dev.essencia.mobile.components.EssenciaSwitch
import dev.essencia.mobile.essentialkey.CaptureAccessibles
import dev.essencia.mobile.essentialkey.EssentialKeyService
import dev.essencia.mobile.models.ModelRegistry
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_core.PairedDeviceFfi

/**
 * Setup tab, desktop settings anatomy: the root is one grouped menu panel
 * of tappable rows (title + subtitle + chevron, hairline-divided); selecting
 * a row drills into a "Settings" back header plus that group's card(s).
 * All prefs/live state is hoisted above the rendering, so drilling in or
 * back out loses nothing. Every row shows real state read from the
 * core/registry/filesystem — no decorative placeholders.
 */
@Composable
fun SetupScreen(
    core: CoreHandle?,
    deviceId: String?,
    transportReady: Boolean,
    trashCount: Int,
    onSyncNow: () -> Unit,
    onOpenPairing: () -> Unit,
    onOpenModels: () -> Unit,
    onOpenTrash: () -> Unit,
    themeMode: String,
    onThemeModeChange: (String) -> Unit,
    extraDark: Boolean,
    onExtraDarkChange: (Boolean) -> Unit,
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    var peers by remember { mutableStateOf<List<PairedDeviceFfi>>(emptyList()) }
    var storage by remember { mutableStateOf<Triple<Long, Long, Long>?>(null) }

    // Capture accessibles (ADR-0012): hotkey/notification/assistant prefs
    // plus live accessibility-service status, refreshed on resume after
    // returning from system Accessibility settings.
    var volumeShortcut by remember {
        mutableStateOf(CaptureAccessibles.volumeShortcut(context))
    }
    var assistAction by remember {
        mutableStateOf(CaptureAccessibles.assistAction(context))
    }
    var captureNotif by remember {
        mutableStateOf(CaptureAccessibles.notificationEnabled(context))
    }
    var autoProcess by remember {
        mutableStateOf(dev.essencia.mobile.capture.AutoProcessQueue.isEnabled(context))
    }
    var resumeTick by remember { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                resumeTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val accessibilityOn = remember(resumeTick) {
        isEssentialKeyServiceEnabled(context)
    }
    val nothingPackages = remember(resumeTick) { nothingPackageStates(context) }
    val singlePressFreed = nothingPackages.isNotEmpty() &&
        nothingPackages.all { !it.enabled }

    fun setCaptureNotif(enabled: Boolean) {
        captureNotif = enabled
        CaptureAccessibles.setNotificationEnabled(context, enabled)
        if (enabled) {
            CaptureNotification.show(context)
        } else {
            CaptureNotification.cancel(context)
        }
    }

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            setCaptureNotif(true)
        }
    }
    val notifPermissionNeeded = Build.VERSION.SDK_INT >= 33 &&
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) != PackageManager.PERMISSION_GRANTED

    LaunchedEffect(core) {
        if (core != null) {
            peers = withContext(Dispatchers.IO) {
                runCatching { core.pairedDevices() }.getOrDefault(emptyList())
            }
        }
        storage = withContext(Dispatchers.IO) {
            val files = context.filesDir
            fun dirSize(name: String): Long =
                File(files, name).walkTopDown().filter { it.isFile }.sumOf { it.length() }
            // The DB runs in WAL mode: count -wal/-shm too, or the
            // headline number lags reality by megabytes (device test).
            val databaseSize = listOf(
                "essencia.db",
                "essencia.db-wal",
                "essencia.db-shm",
            ).sumOf { File(files, it).length() }
            Triple(
                dirSize("models"),
                dirSize("audio"),
                databaseSize,
            )
        }
    }

    val registry = remember(context) { ModelRegistry(context) }

    var page by remember { mutableStateOf<SetupPage?>(null) }
    androidx.activity.compose.BackHandler(enabled = page != null) { page = null }

    // Desktop settings anatomy: root = grouped menu rows in one panel;
    // detail = back header + the selected group's card. key(page) resets
    // the scroll position per page.
    key(page) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
        ) {
            if (page == null) {
                Text(
                    "Setup",
                    fontSize = EssenciaTypeSizes.xl,
                    color = colors.textDisplay,
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
                EssenciaCard {
                    EssenciaSectionLabel("SETTINGS")
                    SetupPage.entries.forEachIndexed { index, entry ->
                        if (index > 0) {
                            EssenciaDivider()
                        }
                        SetupMenuRow(entry) { page = entry }
                    }
                }
            } else {
                val current = page!!
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clickable { page = null }
                        .semantics { contentDescription = "Back to Settings" },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        painter = painterResource(
                            dev.essencia.mobile.R.drawable.ic_arrow_back,
                        ),
                        contentDescription = null,
                        tint = colors.textMuted,
                        modifier = Modifier.size(24.dp),
                    )
                    Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                    Text(
                        "Settings",
                        color = colors.textPrimary,
                        fontSize = EssenciaTypeSizes.body,
                    )
                    Spacer(modifier = Modifier.width(EssenciaSpacing.md))
                    Text(
                        current.label.uppercase(),
                        color = colors.textMuted,
                        fontSize = EssenciaTypeSizes.caption,
                        fontFamily = FontFamily.Monospace,
                        style = TextStyle(fontFeatureSettings = "tnum"),
                        maxLines = 1,
                    )
                }
                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                when (current) {
                    SetupPage.Appearance -> {
                            EssenciaCard {
                                Text(
                                    "Theme",
                                    color = colors.textPrimary,
                                    fontSize = EssenciaTypeSizes.body,
                                )
                                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                                EssenciaPillRow {
                                    listOf(
                                        "system" to "System",
                                        "light" to "Light",
                                        "dark" to "Dark",
                                    ).forEach { (key, label) ->
                                        EssenciaPill(
                                            label = label,
                                            selected = themeMode == key,
                                            onClick = { onThemeModeChange(key) },
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            "Extra dark",
                                            color = colors.textPrimary,
                                            fontSize = EssenciaTypeSizes.body,
                                        )
                                        Text(
                                            "Pure-black OLED variant of Dark.",
                                            color = colors.textSecondary,
                                            fontSize = EssenciaTypeSizes.small,
                                        )
                                    }
                                    EssenciaSwitch(
                                        checked = extraDark,
                                        enabled = themeMode == "dark" ||
                                            (themeMode == "system" && isSystemInDarkTheme()),
                                        contentDescription = "Extra dark",
                                        onCheckedChange = onExtraDarkChange,
                                    )
                                }
                            }
                    }
                    SetupPage.LocalAi -> {
                            EssenciaCard {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            "Process captures automatically",
                                            color = colors.textPrimary,
                                            fontSize = EssenciaTypeSizes.body,
                                        )
                                        Text(
                                            "Runs on this phone right after capture, while " +
                                                "the app is open. Off = manual Process only.",
                                            color = colors.textSecondary,
                                            fontSize = EssenciaTypeSizes.small,
                                        )
                                    }
                                    EssenciaSwitch(
                                        checked = autoProcess,
                                        contentDescription = "Process captures automatically",
                                        onCheckedChange = { enabled ->
                                            autoProcess = enabled
                                            dev.essencia.mobile.capture.AutoProcessQueue
                                                .setEnabled(context, enabled)
                                        },
                                    )
                                }
                                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                                Text(
                                    registry.benchSummary ?: "Engine check not run yet.",
                                    color = colors.textSecondary,
                                    fontSize = EssenciaTypeSizes.small,
                                    fontFamily = FontFamily.Monospace,
                                )
                                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                                EssenciaButton(
                                    label = "Open models",
                                    variant = EssenciaButtonVariant.Ghost,
                                    onClick = onOpenModels,
                                )
                            }
                    }
                    SetupPage.Capture -> {
                            EssenciaCard {
                                Text(
                                    "Essential Key & hotkeys",
                                    color = colors.textPrimary,
                                    fontSize = EssenciaTypeSizes.body,
                                )
                                Text(
                                    if (accessibilityOn && singlePressFreed) {
                                        "On, single press freed below. Double-press " +
                                            "captures the screen, triple-press opens a " +
                                            "note, long-press starts voice."
                                    } else if (accessibilityOn) {
                                        "On. Double-press captures the screen, triple-press " +
                                            "opens a note, long-press starts voice. Single " +
                                            "press stays with Essential Space until freed below."
                                    } else {
                                        "Off. Enable Essencia in Android Accessibility " +
                                            "settings for Essential Key and volume shortcuts. " +
                                            "Single press stays with Essential Space."
                                    },
                                    color = colors.textSecondary,
                                    fontSize = EssenciaTypeSizes.small,
                                )
                                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                                EssenciaButton(
                                    label = "Open accessibility settings",
                                    variant = EssenciaButtonVariant.Secondary,
                                    onClick = {
                                        context.startActivity(
                                            Intent(AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS),
                                        )
                                    },
                                )
                                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            "Volume-down shortcut",
                                            color = colors.textPrimary,
                                            fontSize = EssenciaTypeSizes.body,
                                        )
                                        Text(
                                            "Double-press captures the screen; long-press " +
                                                "starts a voice note. Single press still " +
                                                "adjusts volume.",
                                            color = colors.textSecondary,
                                            fontSize = EssenciaTypeSizes.small,
                                        )
                                    }
                                    EssenciaSwitch(
                                        checked = volumeShortcut,
                                        contentDescription = "Volume-down shortcut",
                                        onCheckedChange = { enabled ->
                                            volumeShortcut = enabled
                                            CaptureAccessibles.setVolumeShortcut(context, enabled)
                                        },
                                    )
                                }
                                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                                Text(
                                    "Free the single press",
                                    color = colors.textPrimary,
                                    fontSize = EssenciaTypeSizes.body,
                                )
                                Text(
                                    when {
                                        nothingPackages.isEmpty() ->
                                            "Nothing Essential handlers not found on this device."
                                        singlePressFreed ->
                                            "Freed — single press now follows your Assistant action below."
                                        else ->
                                            "Nothing OS owns the single press (Essential Space). " +
                                                "Free it below so Essencia gets it too; double, " +
                                                "triple, and long press already work."
                                    },
                                    color = colors.textSecondary,
                                    fontSize = EssenciaTypeSizes.small,
                                )
                                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                                EssenciaButton(
                                    label = "Open Intelligence toolkit",
                                    variant = EssenciaButtonVariant.Secondary,
                                    onClick = {
                                        val toolkit = Intent().apply {
                                            component = ComponentName(
                                                "com.nothing.essentialintelligence",
                                                "com.nothing.essentialintelligence.MainActivity",
                                            )
                                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        }
                                        try {
                                            context.startActivity(toolkit)
                                        } catch (e: ActivityNotFoundException) {
                                            context.startActivity(Intent(AndroidSettings.ACTION_SETTINGS))
                                        }
                                    },
                                )
                                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                                nothingPackages.forEach { state ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                state.label,
                                                color = colors.textPrimary,
                                                fontSize = EssenciaTypeSizes.body,
                                            )
                                            Text(
                                                if (state.enabled) {
                                                    "Enabled (owns single press)"
                                                } else {
                                                    "Disabled — freed"
                                                },
                                                color = colors.textMuted,
                                                fontSize = EssenciaTypeSizes.caption,
                                                fontFamily = FontFamily.Monospace,
                                                style = TextStyle(fontFeatureSettings = "tnum"),
                                            )
                                        }
                                        EssenciaButton(
                                            label = "App info",
                                            variant = EssenciaButtonVariant.Ghost,
                                            onClick = {
                                                context.startActivity(
                                                    Intent(
                                                        AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                                        android.net.Uri.parse("package:${state.pkg}"),
                                                    ),
                                                )
                                            },
                                        )
                                    }
                                    Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                                }
                                Text(
                                    "If Disable is greyed out: App info → ⋮ menu → Allow " +
                                        "restricted settings, then Disable. Restore with " +
                                        "Enable on the same page.",
                                    color = colors.textSecondary,
                                    fontSize = EssenciaTypeSizes.small,
                                )
                                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                                SelectionContainer {
                                    Text(
                                        "Desktop ADB alternative (one-time):\n" +
                                            "adb shell pm disable-user --user 0 " +
                                            "com.nothing.ntessentialspace\n" +
                                            "adb shell pm disable-user --user 0 " +
                                            "com.nothing.ntessentialrecorder\n" +
                                            "Restore: adb shell pm enable <package>",
                                        color = colors.textMuted,
                                        fontSize = EssenciaTypeSizes.caption,
                                        fontFamily = FontFamily.Monospace,
                                    )
                                }
                                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                                Text(
                                    "Assistant action",
                                    color = colors.textPrimary,
                                    fontSize = EssenciaTypeSizes.body,
                                )
                                Text(
                                    "What the default-assistant gesture (hold power) does.",
                                    color = colors.textSecondary,
                                    fontSize = EssenciaTypeSizes.small,
                                )
                                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                                EssenciaPillRow {
                                    listOf(
                                        CaptureAccessibles.ASSIST_VOICE to "Voice",
                                        CaptureAccessibles.ASSIST_NOTE to "Note",
                                        CaptureAccessibles.ASSIST_SCREENSHOT to "Screenshot",
                                    ).forEach { (key, label) ->
                                        EssenciaPill(
                                            label = label,
                                            selected = assistAction == key,
                                            onClick = {
                                                assistAction = key
                                                CaptureAccessibles.setAssistAction(context, key)
                                            },
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                                EssenciaButton(
                                    label = "Set as default assistant",
                                    variant = EssenciaButtonVariant.Secondary,
                                    onClick = {
                                        try {
                                            context.startActivity(
                                                Intent(
                                                    AndroidSettings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS,
                                                ),
                                            )
                                        } catch (e: ActivityNotFoundException) {
                                            context.startActivity(Intent(AndroidSettings.ACTION_SETTINGS))
                                        }
                                    },
                                )
                                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            "Capture notification",
                                            color = colors.textPrimary,
                                            fontSize = EssenciaTypeSizes.body,
                                        )
                                        Text(
                                            "Ongoing note, voice, and screenshot actions in " +
                                                "your notification shade.",
                                            color = colors.textSecondary,
                                            fontSize = EssenciaTypeSizes.small,
                                        )
                                    }
                                    EssenciaSwitch(
                                        checked = captureNotif,
                                        contentDescription = "Capture notification",
                                        onCheckedChange = { enabled ->
                                            if (enabled && notifPermissionNeeded) {
                                                notifPermissionLauncher.launch(
                                                    Manifest.permission.POST_NOTIFICATIONS,
                                                )
                                            } else {
                                                setCaptureNotif(enabled)
                                            }
                                        },
                                    )
                                }
                            }
                    }
                    SetupPage.Storage -> {
                            EssenciaCard {
                                val sizes = storage
                                Text(
                                    if (sizes == null) {
                                        "Measuring…"
                                    } else {
                                        "Models ${formatBytes(sizes.first)} · Audio " +
                                            "${formatBytes(sizes.second)} · Database " +
                                            formatBytes(sizes.third)
                                    },
                                    color = colors.textSecondary,
                                    fontSize = EssenciaTypeSizes.small,
                                    fontFamily = FontFamily.Monospace,
                                    style = TextStyle(fontFeatureSettings = "tnum"),
                                )
                                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                                EssenciaButton(
                                    label = if (trashCount == 1) "Open trash (1 item)" else "Open trash ($trashCount items)",
                                    variant = EssenciaButtonVariant.Ghost,
                                    onClick = onOpenTrash,
                                )
                            }
                    }
                    SetupPage.Sync -> {
                            EssenciaCard {
                                if (deviceId != null) {
                                    Text(
                                        "This device",
                                        color = colors.textPrimary,
                                        fontSize = EssenciaTypeSizes.body,
                                    )
                                    SelectionContainer {
                                        Text(
                                            deviceId,
                                            color = colors.textMuted,
                                            fontSize = EssenciaTypeSizes.caption,
                                            fontFamily = FontFamily.Monospace,
                                            style = TextStyle(fontFeatureSettings = "tnum"),
                                        )
                                    }
                                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                                }
                                if (peers.isEmpty()) {
                                    Text(
                                        "No paired devices yet. Pair this phone with your computer " +
                                            "to sync notes and finished processing.",
                                        color = colors.textSecondary,
                                        fontSize = EssenciaTypeSizes.small,
                                    )
                                } else {
                                    for (peer in peers) {
                                        Text(
                                            peer.label.ifBlank { "Paired device" },
                                            color = colors.textPrimary,
                                            fontSize = EssenciaTypeSizes.body,
                                        )
                                        SelectionContainer {
                                            Text(
                                                peer.nodeId ?: peer.deviceId,
                                                color = colors.textMuted,
                                                fontSize = EssenciaTypeSizes.caption,
                                                fontFamily = FontFamily.Monospace,
                                                style = TextStyle(fontFeatureSettings = "tnum"),
                                            )
                                        }
                                        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                                    }
                                }
                                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                                EssenciaButton(
                                    label = "Sync now",
                                    modifier = Modifier.fillMaxWidth(),
                                    variant = EssenciaButtonVariant.Primary,
                                    enabled = transportReady && peers.any { it.nodeId != null },
                                    onClick = onSyncNow,
                                )
                                EssenciaButton(
                                    label = "Pair device",
                                    modifier = Modifier.fillMaxWidth(),
                                    variant = EssenciaButtonVariant.Secondary,
                                    enabled = transportReady,
                                    onClick = onOpenPairing,
                                )
                            }
                    }
                    SetupPage.About -> {
                            EssenciaCard {
                                Text(
                                    "Essencia 0.1.0",
                                    color = colors.textPrimary,
                                    fontSize = EssenciaTypeSizes.body,
                                )
                                Text(
                                    "Development build. Local-first capture and sync — your notes " +
                                        "stay on your devices; sync traffic is end-to-end encrypted.",
                                    color = colors.textSecondary,
                                    fontSize = EssenciaTypeSizes.small,
                                )
                            }
                    }
                }
            }
            // Bottom clearance so the last card scrolls clear above the
            // floating dock overlay (ADR-0015).
            Spacer(
                modifier = Modifier.height(
                    EssenciaSpacing.xxxl + EssenciaSpacing.xl,
                ),
            )
        }
    }
}

private enum class SetupPage(val label: String, val subtitle: String) {
    Appearance(
        "Appearance",
        "System, Light, Dark, and Extra Dark (OLED) theme",
    ),
    LocalAi(
        "Local AI",
        "Automatic processing, engine check, and model packs",
    ),
    Capture(
        "Capture",
        "Essential Key, volume shortcuts, assistant, and notification",
    ),
    Storage(
        "Storage",
        "On-device models, audio, database, and trash",
    ),
    Sync(
        "Sync",
        "Pair this device and manage paired devices",
    ),
    About("About", "Essencia version info"),
}

/** Desktop settings menu row: semibold title + muted subtitle, trailing
 *  chevron, ≥48dp target, whole row tappable. */
@Composable
private fun SetupMenuRow(entry: SetupPage, onClick: () -> Unit) {
    val colors = EssenciaTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(onClick = onClick)
            .semantics { contentDescription = entry.label }
            .padding(vertical = EssenciaSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = entry.label,
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
            Text(
                text = entry.subtitle,
                color = colors.textMuted,
                fontSize = EssenciaTypeSizes.caption,
            )
        }
        Icon(
            painter = painterResource(dev.essencia.mobile.R.drawable.ic_chevron_right),
            contentDescription = null,
            tint = colors.textMuted,
            modifier = Modifier.size(24.dp),
        )
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    bytes < 1024 * 1024 * 1024 -> "%.1f MB".format(bytes.toDouble() / (1024 * 1024))
    else -> "%.2f GB".format(bytes.toDouble() / (1024 * 1024 * 1024))
}

/** True when our accessibility service is enabled in system settings. */
private fun isEssentialKeyServiceEnabled(context: Context): Boolean {
    val manager = context.getSystemService(AccessibilityManager::class.java)
        ?: return false
    return manager.getEnabledAccessibilityServiceList(
        AccessibilityServiceInfo.FEEDBACK_ALL_MASK,
    ).any { info ->
        info.resolveInfo.serviceInfo.packageName == context.packageName &&
            info.resolveInfo.serviceInfo.name == EssentialKeyService::class.java.name
    }
}

/** Live enabled-state of Nothing's Essential Key handler packages. */
private data class NothingPackageState(
    val pkg: String,
    val label: String,
    val enabled: Boolean,
)

private fun nothingPackageStates(context: Context): List<NothingPackageState> =
    listOf(
        "com.nothing.ntessentialspace" to "Essential Space",
        "com.nothing.ntessentialrecorder" to "Essential Recorder",
    ).mapNotNull { (pkg, label) ->
        try {
            val state = context.packageManager.getApplicationEnabledSetting(pkg)
            val enabled = state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED ||
                state == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
            NothingPackageState(pkg, label, enabled)
        } catch (e: Exception) {
            // NameNotFoundException, or IllegalArgumentException when
            // package visibility hides it — treat as not present.
            null
        }
    }
