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

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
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
import dev.essencia.mobile.theme.EssenciaRadius
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_core.PairedDeviceFfi

/**
 * Settings tab, desktop settings anatomy: the root is two grouped menu
 * panels (PREFERENCES / DEVICE & DATA) of tall tappable rows (icon tile +
 * title + subtitle + live current value + chevron, hairlines inset to the
 * text); selecting a row drills into a "Settings" back header plus that
 * group's own cards, one card per section with airy spacing (ADR-0028).
 * All prefs/live state is hoisted above the rendering, so drilling in or
 * back out loses nothing. Every row shows real state read from the
 * core/registry/filesystem — no decorative placeholders.
 */
@Composable
fun SettingsScreen(
    core: CoreHandle?,
    deviceId: String?,
    transport: uniffi.essencia_mobile.TransportHandle?,
    trashCount: Int,
    onSyncNow: () -> Unit,
    onOpenPairing: () -> Unit,
    onOpenTrash: () -> Unit,
    themeMode: String,
    onThemeModeChange: (String) -> Unit,
    extraDark: Boolean,
    onExtraDarkChange: (Boolean) -> Unit,
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    val transportReady = transport != null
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
    var gesturePrewarm by remember {
        mutableStateOf(dev.essencia.mobile.capture.GesturePrewarm.isEnabled(context))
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
                // No Setup/SETTINGS title header (ADR-0018): the dock tab
                // (now "Settings") names the screen; the grouped menu
                // panels are the first thing on show (ADR-0028). Each row
                // trails its live current value so the root scans without
                // drilling in.
                val currentValues = mapOf(
                    SetupPage.Appearance to when (themeMode) {
                        "light" -> "Light"
                        "dark" -> "Dark"
                        else -> "System"
                    },
                    SetupPage.LocalAi to if (autoProcess) "Auto" else "Manual",
                    SetupPage.Capture to if (accessibilityOn) "On" else "Off",
                    SetupPage.Storage to (storage?.let {
                        formatBytes(it.first + it.second + it.third)
                    } ?: "Measuring"),
                    SetupPage.Sync to when (peers.size) {
                        0 -> "Not paired"
                        1 -> "1 paired"
                        else -> "${peers.size} paired"
                    },
                    SetupPage.About to "0.1.0",
                )
                val groups = listOf(
                    "PREFERENCES" to listOf(
                        SetupPage.Appearance,
                        SetupPage.LocalAi,
                        SetupPage.Capture,
                    ),
                    "DEVICE & DATA" to listOf(
                        SetupPage.Storage,
                        SetupPage.Sync,
                        SetupPage.About,
                    ),
                )
                groups.forEachIndexed { groupIndex, (groupLabel, entries) ->
                    if (groupIndex > 0) {
                        Spacer(modifier = Modifier.height(EssenciaSpacing.xl))
                    }
                    EssenciaSectionLabel(groupLabel)
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    EssenciaCard {
                        entries.forEachIndexed { index, entry ->
                            if (index > 0) {
                                EssenciaDivider(
                                    modifier = Modifier.padding(
                                        start = EssenciaSpacing.xxl + EssenciaSpacing.md,
                                    ),
                                )
                            }
                            SetupMenuRow(
                                entry = entry,
                                value = currentValues.getValue(entry),
                            ) { page = entry }
                        }
                    }
                }
            } else {
                val current = page!!
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .clickable { page = null }
                        .semantics { contentDescription = "Back to Settings" },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .size(EssenciaSpacing.xxl)
                            .clip(RoundedCornerShape(EssenciaRadius.medium))
                            .background(colors.surfaceRaised)
                            .border(1.dp, colors.dividerSubtle, RoundedCornerShape(EssenciaRadius.medium)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            painter = painterResource(
                                dev.essencia.mobile.R.drawable.ic_arrow_back,
                            ),
                            contentDescription = null,
                            tint = colors.textPrimary,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                    Spacer(modifier = Modifier.width(EssenciaSpacing.md))
                    Column {
                        Text(
                            "Settings",
                            color = colors.textPrimary,
                            fontSize = EssenciaTypeSizes.body,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                        )
                        EssenciaSectionLabel(current.label.uppercase())
                    }
                }
                Spacer(modifier = Modifier.height(EssenciaSpacing.xl))
                when (current) {
                    SetupPage.Appearance -> {
                            EssenciaCard(padding = EssenciaSpacing.lg) {
                                SettingsCardTitle("Theme")
                                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                                SettingsCardDescription(
                                    "Choose how Essencia looks. System follows your " +
                                        "phone's appearance; Light and Dark are fixed.",
                                )
                                Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
                                EssenciaPillRow {
                                    listOf(
                                        "system" to "System",
                                        "light" to "Light",
                                        "dark" to "Dark",
                                    ).forEach { (key, label) ->
                                        EssenciaPill(
                                            label = label,
                                            selected = themeMode == key,
                                            // Equal thirds across the card (ADR-0029).
                                            modifier = Modifier.weight(1f),
                                            onClick = { onThemeModeChange(key) },
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.height(EssenciaSpacing.xl))
                                EssenciaDivider()
                                Spacer(modifier = Modifier.height(EssenciaSpacing.xl))
                                SettingsSwitchSection(
                                    title = "Extra dark",
                                    description = "Pure-black OLED variant of Dark. " +
                                        "Available with Dark, or System while your phone " +
                                        "is in Dark mode.",
                                    checked = extraDark,
                                    enabled = themeMode == "dark" ||
                                        (themeMode == "system" && isSystemInDarkTheme()),
                                    onCheckedChange = onExtraDarkChange,
                                )
                            }
                    }
                    SetupPage.LocalAi -> {
                            EssenciaCard(padding = EssenciaSpacing.lg) {
                                SettingsSwitchSection(
                                    title = "Process captures automatically",
                                    description = "Runs on this phone right after capture, " +
                                        "while the app is open. Off = manual Process only.",
                                    checked = autoProcess,
                                    onCheckedChange = { enabled ->
                                        autoProcess = enabled
                                        dev.essencia.mobile.capture.AutoProcessQueue
                                            .setEnabled(context, enabled)
                                    },
                                )
                                Spacer(modifier = Modifier.height(EssenciaSpacing.xl))
                                EssenciaDivider()
                                Spacer(modifier = Modifier.height(EssenciaSpacing.xl))
                                SettingsSwitchSection(
                                    title = "Warm engine on capture",
                                    description = "Starts loading the AI models the moment " +
                                        "a capture gesture begins (Essential Key, volume " +
                                        "shortcut), so processing is ready as soon as you " +
                                        "finish. Holds the models in memory until idle. " +
                                        "Off = load only once the app is open.",
                                    checked = gesturePrewarm,
                                    onCheckedChange = { enabled ->
                                        gesturePrewarm = enabled
                                        dev.essencia.mobile.capture.GesturePrewarm
                                            .setEnabled(context, enabled)
                                    },
                                )
                            }
                            // Model packs, engine check, and custom imports live
                            // inline here (ADR-0029) — the former standalone
                            // Models screen's content, cleaned into cards.
                            Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
                            dev.essencia.mobile.models.ModelsContent(transport = transport)
                    }
                    SetupPage.Capture -> {
                            EssenciaCard(padding = EssenciaSpacing.lg) {
                                SettingsCardTitle("Essential Key & hotkeys")
                                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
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
                                Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
                                EssenciaButton(
                                    label = "Open accessibility settings",
                                    modifier = Modifier.fillMaxWidth(),
                                    variant = EssenciaButtonVariant.Secondary,
                                    onClick = {
                                        context.startActivity(
                                            Intent(AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS),
                                        )
                                    },
                                )
                            }
                            Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
                            EssenciaCard(padding = EssenciaSpacing.lg) {
                                SettingsSwitchSection(
                                    title = "Volume-down shortcut",
                                    description = "Double-press captures the screen; " +
                                        "long-press starts a voice note. Single press " +
                                        "still adjusts volume.",
                                    checked = volumeShortcut,
                                    onCheckedChange = { enabled ->
                                        volumeShortcut = enabled
                                        CaptureAccessibles.setVolumeShortcut(context, enabled)
                                    },
                                )
                            }
                            Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
                            EssenciaCard(padding = EssenciaSpacing.lg) {
                                SettingsCardTitle("Free the single press")
                                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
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
                                Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
                                EssenciaButton(
                                    label = "Open Intelligence toolkit",
                                    modifier = Modifier.fillMaxWidth(),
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
                                Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
                                EssenciaDivider()
                                Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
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
                                    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                                }
                                Text(
                                    "If Disable is greyed out: App info → ⋮ menu → Allow " +
                                        "restricted settings, then Disable. Restore with " +
                                        "Enable on the same page.",
                                    color = colors.textSecondary,
                                    fontSize = EssenciaTypeSizes.small,
                                )
                                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                                SettingsMonoPanel(
                                    "Desktop ADB alternative (one-time):\n" +
                                        "adb shell pm disable-user --user 0 " +
                                        "com.nothing.ntessentialspace\n" +
                                        "adb shell pm disable-user --user 0 " +
                                        "com.nothing.ntessentialrecorder\n" +
                                        "Restore: adb shell pm enable <package>",
                                )
                            }
                            Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
                            EssenciaCard(padding = EssenciaSpacing.lg) {
                                SettingsCardTitle("Assistant action")
                                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                                Text(
                                    "What the default-assistant gesture (hold power) does.",
                                    color = colors.textSecondary,
                                    fontSize = EssenciaTypeSizes.small,
                                )
                                Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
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
                                Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
                                EssenciaButton(
                                    label = "Set as default assistant",
                                    modifier = Modifier.fillMaxWidth(),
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
                            }
                            Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
                            EssenciaCard(padding = EssenciaSpacing.lg) {
                                SettingsSwitchSection(
                                    title = "Capture notification",
                                    description = "Ongoing note, voice, and screenshot " +
                                        "actions in your notification shade.",
                                    checked = captureNotif,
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
                    SetupPage.Storage -> {
                            EssenciaCard(padding = EssenciaSpacing.lg) {
                                SettingsCardTitle("On this device")
                                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                                val sizes = storage
                                if (sizes == null) {
                                    Text(
                                        "Measuring…",
                                        color = colors.textSecondary,
                                        fontSize = EssenciaTypeSizes.small,
                                    )
                                } else {
                                    SettingsStorageRow("Models", formatBytes(sizes.first))
                                    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                                    EssenciaDivider()
                                    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                                    SettingsStorageRow("Audio", formatBytes(sizes.second))
                                    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                                    EssenciaDivider()
                                    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                                    SettingsStorageRow("Database", formatBytes(sizes.third))
                                }
                            }
                            Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
                            EssenciaCard(padding = EssenciaSpacing.lg) {
                                SettingsCardTitle("Trash")
                                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                                SettingsCardDescription(
                                    if (trashCount == 1) {
                                        "1 deleted capture. Restore it or delete it forever."
                                    } else {
                                        "$trashCount deleted captures. Restore them or delete them forever."
                                    },
                                )
                                Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
                                EssenciaButton(
                                    label = if (trashCount == 1) "Open trash (1 item)" else "Open trash ($trashCount items)",
                                    modifier = Modifier.fillMaxWidth(),
                                    variant = EssenciaButtonVariant.Secondary,
                                    onClick = onOpenTrash,
                                )
                            }
                    }
                    SetupPage.Sync -> {
                            if (deviceId != null) {
                                EssenciaCard(padding = EssenciaSpacing.lg) {
                                    SettingsCardTitle("This device")
                                    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                                    SettingsMonoPanel(deviceId)
                                }
                                Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
                            }
                            EssenciaCard(padding = EssenciaSpacing.lg) {
                                SettingsCardTitle("Paired devices")
                                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                                if (peers.isEmpty()) {
                                    SettingsCardDescription(
                                        "No paired devices yet. Pair this phone with " +
                                            "your computer to sync notes and finished " +
                                            "processing.",
                                    )
                                } else {
                                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                                    peers.forEachIndexed { index, peer ->
                                        if (index > 0) {
                                            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                                            EssenciaDivider()
                                            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                                        }
                                        Text(
                                            peer.label.ifBlank { "Paired device" },
                                            color = colors.textPrimary,
                                            fontSize = EssenciaTypeSizes.body,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                                        SelectionContainer {
                                            Text(
                                                peer.nodeId ?: peer.deviceId,
                                                color = colors.textMuted,
                                                fontSize = EssenciaTypeSizes.caption,
                                                fontFamily = FontFamily.Monospace,
                                                style = TextStyle(fontFeatureSettings = "tnum"),
                                            )
                                        }
                                    }
                                }
                            }
                            Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
                            EssenciaCard(padding = EssenciaSpacing.lg) {
                                EssenciaButton(
                                    label = "Sync now",
                                    modifier = Modifier.fillMaxWidth(),
                                    variant = EssenciaButtonVariant.Primary,
                                    enabled = transportReady && peers.any { it.nodeId != null },
                                    onClick = onSyncNow,
                                )
                                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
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
                            EssenciaCard(padding = EssenciaSpacing.lg) {
                                Text(
                                    "Essencia",
                                    color = colors.textPrimary,
                                    fontSize = EssenciaTypeSizes.md,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                                Text(
                                    "0.1.0",
                                    color = colors.textMuted,
                                    fontSize = EssenciaTypeSizes.small,
                                    fontFamily = FontFamily.Monospace,
                                    style = TextStyle(fontFeatureSettings = "tnum"),
                                )
                                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                                SettingsCardDescription(
                                    "Development build. Local-first capture and sync — " +
                                        "your notes stay on your devices; sync traffic " +
                                        "is end-to-end encrypted.",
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

private enum class SetupPage(
    val label: String,
    val subtitle: String,
    val iconRes: Int,
) {
    Appearance(
        "Appearance",
        "Theme & Extra Dark",
        dev.essencia.mobile.R.drawable.ic_appearance,
    ),
    LocalAi(
        "Local AI",
        "Processing & model packs",
        dev.essencia.mobile.R.drawable.ic_brain,
    ),
    Capture(
        "Capture",
        "Essential Key & hotkeys",
        dev.essencia.mobile.R.drawable.ic_capture,
    ),
    Storage(
        "Storage",
        "Models, audio & trash",
        dev.essencia.mobile.R.drawable.ic_floppy,
    ),
    Sync(
        "Sync",
        "Pairing & devices",
        dev.essencia.mobile.R.drawable.ic_sync,
    ),
    About(
        "About",
        "Version info",
        dev.essencia.mobile.R.drawable.ic_about,
    ),
}

/** Settings root row (ADR-0028, type tier ADR-0030): 48dp icon tile on
 *  `surfaceRaised`, body SemiBold title + readable subtitle, live current
 *  [value] (tabular mono) and chevron trailing, ≥64dp row height. */
@Composable
private fun SetupMenuRow(entry: SetupPage, value: String, onClick: () -> Unit) {
    val colors = EssenciaTheme.colors
    val tileShape = RoundedCornerShape(EssenciaRadius.medium)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .clickable(onClick = onClick)
            .semantics { contentDescription = entry.label }
            .padding(vertical = EssenciaSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(EssenciaSpacing.xxl)
                .clip(tileShape)
                .background(colors.surfaceRaised)
                .border(1.dp, colors.dividerSubtle, tileShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(entry.iconRes),
                contentDescription = null,
                tint = colors.textPrimary,
                modifier = Modifier.size(24.dp),
            )
        }
        Spacer(modifier = Modifier.width(EssenciaSpacing.md))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = entry.label,
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
            Text(
                text = entry.subtitle,
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(modifier = Modifier.width(EssenciaSpacing.md))
        Text(
            text = value,
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.small,
            fontWeight = FontWeight.SemiBold,
            fontFamily = FontFamily.Monospace,
            style = TextStyle(fontFeatureSettings = "tnum"),
            maxLines = 1,
        )
        Spacer(modifier = Modifier.width(EssenciaSpacing.xs))
        Icon(
            painter = painterResource(dev.essencia.mobile.R.drawable.ic_chevron_right),
            contentDescription = null,
            tint = colors.textMuted,
            modifier = Modifier.size(24.dp),
        )
    }
}

/** Detail-card section title: body SemiBold, the same tier as capture
 *  card titles on the other tabs (ADR-0030 — Settings type matched the
 *  app instead of shouting a tier louder). */
@Composable
private fun SettingsCardTitle(text: String) {
    Text(
        text = text,
        color = EssenciaTheme.colors.textPrimary,
        fontSize = EssenciaTypeSizes.body,
        fontWeight = FontWeight.SemiBold,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
}

/** Detail-card supporting copy, full width under its title. */
@Composable
private fun SettingsCardDescription(text: String) {
    Text(
        text = text,
        color = EssenciaTheme.colors.textSecondary,
        fontSize = EssenciaTypeSizes.small,
    )
}

/** Switch section: title + switch on the first line, description full
 *  width below — never squeezed beside the switch (ADR-0028). */
@Composable
private fun SettingsSwitchSection(
    title: String,
    description: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    val colors = EssenciaTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            color = colors.textPrimary,
            fontSize = EssenciaTypeSizes.body,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(modifier = Modifier.width(EssenciaSpacing.md))
        EssenciaSwitch(
            checked = checked,
            enabled = enabled,
            contentDescription = title,
            onCheckedChange = onCheckedChange,
        )
    }
    Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
    SettingsCardDescription(description)
}

/** Copyable mono readout on a raised sub-panel (engine check, device id,
 *  ADB commands): tabular mono, never plain body text. */
@Composable
private fun SettingsMonoPanel(text: String) {
    val colors = EssenciaTheme.colors
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(EssenciaRadius.small))
            .background(colors.surfaceRaised)
            .padding(EssenciaSpacing.md),
    ) {
        SelectionContainer {
            Text(
                text = text,
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
                fontFamily = FontFamily.Monospace,
                style = TextStyle(fontFeatureSettings = "tnum"),
            )
        }
    }
}

/** Storage breakdown row: label left, tabular-mono size flush right. */
@Composable
private fun SettingsStorageRow(label: String, size: String) {
    val colors = EssenciaTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            color = colors.textPrimary,
            fontSize = EssenciaTypeSizes.body,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = size,
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.small,
            fontFamily = FontFamily.Monospace,
            style = TextStyle(fontFeatureSettings = "tnum"),
            maxLines = 1,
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
