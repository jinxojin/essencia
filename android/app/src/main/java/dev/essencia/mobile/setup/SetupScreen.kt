package dev.essencia.mobile.setup

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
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
import androidx.compose.runtime.rememberCoroutineScope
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
import dev.essencia.mobile.components.EssenciaAiBadge
import dev.essencia.mobile.components.EssenciaBackHeader
import dev.essencia.mobile.components.EssenciaBanner
import dev.essencia.mobile.components.EssenciaBannerTone
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.EssenciaModalSheet
import dev.essencia.mobile.capture.CaptureNotification
import dev.essencia.mobile.capture.EngineAlwaysOn
import dev.essencia.mobile.models.ModelRegistry
import dev.essencia.mobile.models.ModelTask
import dev.essencia.mobile.models.NativeCpuGate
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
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
    // Scaffold refresh after a workspace-mutating Settings action
    // (backup import, ADR-0075): reloads notes/tasks/trash count.
    onDataChanged: () -> Unit = {},
    themeMode: String,
    onThemeModeChange: (String) -> Unit,
    extraDark: Boolean,
    onExtraDarkChange: (Boolean) -> Unit,
    // Drill-down page hoisted to the scaffold (ADR-0035) so returning
    // from the full-screen Trash/Pairing swaps (and tab switches)
    // lands back on the detail page the user came from.
    pageName: String?,
    onPageChange: (String?) -> Unit,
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
    // Configurable Essential Key gestures (ADR-0037): stored action
    // per press pattern, edited via the picker sheet below.
    var essentialActions by remember {
        mutableStateOf(
            listOf(
                CaptureAccessibles.GESTURE_SINGLE,
                CaptureAccessibles.GESTURE_HOLD,
                CaptureAccessibles.GESTURE_DOUBLE,
                CaptureAccessibles.GESTURE_TRIPLE,
            ).associateWith { gesture ->
                CaptureAccessibles.essentialGestureAction(context, gesture)
            },
        )
    }
    var essentialPickerGesture by remember { mutableStateOf<String?>(null) }

    // Labels omit "Screenshot" (ADR-0038 amendment): the combo
    // functions stay, the selectors just save space — Text / Voice.
    fun essentialActionLabel(action: String): String = when (action) {
        CaptureAccessibles.ACTION_SCREENSHOT_TEXT -> "Text"
        CaptureAccessibles.ACTION_SCREENSHOT_VOICE -> "Voice"
        CaptureAccessibles.ACTION_OPEN_APP -> "Open"
        CaptureAccessibles.ACTION_ASSISTANT -> "Assistant action"
        else -> "None"
    }

    fun essentialGestureLabel(gesture: String): String = when (gesture) {
        CaptureAccessibles.GESTURE_SINGLE -> "Single press"
        CaptureAccessibles.GESTURE_HOLD -> "Press and hold"
        CaptureAccessibles.GESTURE_DOUBLE -> "Double press"
        CaptureAccessibles.GESTURE_TRIPLE -> "Triple press"
        else -> gesture
    }
    var captureNotif by remember {
        mutableStateOf(CaptureAccessibles.notificationEnabled(context))
    }
    var holdToTalk by remember {
        mutableStateOf(CaptureAccessibles.holdToTalk(context))
    }
    var autoProcess by remember {
        mutableStateOf(dev.essencia.mobile.capture.AutoProcessQueue.isEnabled(context))
    }
    var gesturePrewarm by remember {
        mutableStateOf(dev.essencia.mobile.capture.GesturePrewarm.isEnabled(context))
    }
    var engineAlwaysOn by remember {
        mutableStateOf(EngineAlwaysOn.isEnabled(context))
    }
    val settingsScope = rememberCoroutineScope()

    // Turning "always on" on warms right now (same selection + gate
    // the processor uses), so the user feels it immediately instead
    // of at the next app launch. Best-effort, off the main thread.
    fun warmEngineNow() {
        val currentTransport = transport ?: return
        settingsScope.launch {
            val registry = ModelRegistry(context)
            if (!NativeCpuGate.deviceSupported()) return@launch
            val textPath = registry.resolvedModelPath(ModelTask.TEXT) ?: ""
            val speechPath = registry.resolvedModelPath(ModelTask.SPEECH) ?: ""
            if (textPath.isEmpty() && speechPath.isEmpty()) return@launch
            withContext(Dispatchers.IO) {
                runCatching {
                    currentTransport.warmProcessingEngine(
                        textPath, 0u, speechPath, "",
                    )
                }
            }
        }
    }
    // Workspace backup (ADR-0036): SAF tree picker on first use, then
    // the persisted tree is reused one-tap. Mirrors the desktop flow
    // (in-progress badge, inert button, mono result, copyable error).
    var backupExporting by remember { mutableStateOf(false) }
    var backupResult by remember { mutableStateOf<BackupOutcome?>(null) }
    var backupError by remember { mutableStateOf<String?>(null) }
    // Backup import (ADR-0075): merge a backup.json back into the
    // workspace through the core's stamp-authority apply path.
    var backupImporting by remember { mutableStateOf(false) }
    var backupImportResult by remember { mutableStateOf<String?>(null) }
    var backupImportError by remember { mutableStateOf<String?>(null) }

    var startBackupImport: (Uri) -> Unit = {}

    val backupImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            startBackupImport(uri)
        }
    }

    startBackupImport = { uri ->
        val currentCore = core
        if (currentCore != null) {
            backupImporting = true
            backupImportError = null
            backupImportResult = null
            settingsScope.launch {
                try {
                    val counts = withContext(Dispatchers.IO) {
                        val json = context.contentResolver
                            .openInputStream(uri)
                            ?.bufferedReader()
                            ?.use { it.readText() }
                            ?: throw IllegalStateException(
                                "could not read that file",
                            )
                        currentCore.importWorkspaceBackup(json)
                    }
                    val total = counts.captures + counts.trashedCaptures +
                        counts.tasks + counts.collections + counts.events
                    backupImportResult = if (total == 0u) {
                        "Already up to date — nothing new to import"
                    } else {
                        buildString {
                            append("Imported: ${counts.captures} captures")
                            if (counts.trashedCaptures > 0u) {
                                append(" · ${counts.trashedCaptures} trashed")
                            }
                            append(" · ${counts.tasks} tasks")
                            append(" · ${counts.collections} collections")
                            append(" · ${counts.events} events")
                        }
                    }
                    onDataChanged()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    backupImportError = e.message ?: "backup import failed"
                } finally {
                    backupImporting = false
                }
            }
        }
    }

    var startBackupExport: (Uri) -> Unit = {}

    val backupTreeLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            } catch (e: Exception) {
                // One-shot grant still covers this export.
            }
            WorkspaceBackup.saveTreeUri(context, uri)
            startBackupExport(uri)
        }
    }

    startBackupExport = { treeUri ->
        val currentCore = core
        if (currentCore != null) {
            backupExporting = true
            backupError = null
            settingsScope.launch {
                try {
                    val outcome = withContext(Dispatchers.IO) {
                        WorkspaceBackup.export(context, currentCore, treeUri)
                    }
                    backupResult = outcome
                } catch (e: CancellationException) {
                    throw e
                } catch (e: SecurityException) {
                    // Persisted grant revoked: forget the folder, re-pick.
                    WorkspaceBackup.clearTreeUri(context)
                    backupTreeLauncher.launch(null)
                } catch (e: Exception) {
                    backupError = e.message ?: "backup export failed"
                } finally {
                    backupExporting = false
                }
            }
        }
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

    val page = pageName?.let { name ->
        SetupPage.entries.firstOrNull { it.name == name }
    }
    androidx.activity.compose.BackHandler(enabled = page != null) { onPageChange(null) }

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
                        Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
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
                            ) { onPageChange(entry.name) }
                        }
                    }
                }
            } else {
                val current = page!!
                EssenciaBackHeader(
                    groupLabel = current.label,
                    onBack = { onPageChange(null) },
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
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
                                Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
                                EssenciaDivider()
                                Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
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
                                    description = "Process on-device right after capture. " +
                                        "Off = manual only.",
                                    checked = autoProcess,
                                    onCheckedChange = { enabled ->
                                        autoProcess = enabled
                                        dev.essencia.mobile.capture.AutoProcessQueue
                                            .setEnabled(context, enabled)
                                    },
                                )
                                Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
                                EssenciaDivider()
                                Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
                                SettingsSwitchSection(
                                    title = "Warm engine on capture",
                                    description = "Load the AI models when a capture starts, " +
                                        "so processing is instant. Off = load on app open.",
                                    checked = gesturePrewarm,
                                    onCheckedChange = { enabled ->
                                        gesturePrewarm = enabled
                                        dev.essencia.mobile.capture.GesturePrewarm
                                            .setEnabled(context, enabled)
                                    },
                                )
                                Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
                                EssenciaDivider()
                                Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
                                SettingsSwitchSection(
                                    title = "Keep AI engine always on",
                                    description = "Never unload the models while Essencia " +
                                        "is open. Off = unload after 120s idle.",
                                    checked = engineAlwaysOn,
                                    onCheckedChange = { enabled ->
                                        engineAlwaysOn = enabled
                                        EngineAlwaysOn.setEnabled(context, enabled)
                                        if (enabled) warmEngineNow()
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
                                        "On, single press freed below. What each press " +
                                            "does is configurable in Essential Key presses."
                                    } else if (accessibilityOn) {
                                        "On. Single press stays with Essential Space until " +
                                            "freed below; all press actions are configurable."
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
                                    description = "Double-press: text. Long-press: voice. " +
                                        "Single press still adjusts volume.",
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
                                SettingsCardTitle("Essential Key presses")
                                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                                SettingsCardDescription(
                                    "What each Essential Key press does. Changes apply right away.",
                                )
                                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                                // Single press only reaches Essencia once
                                // Essential Space is freed (card above);
                                // on non-Nothing devices nothing blocks it.
                                val singleFreed = nothingPackages.isEmpty() || singlePressFreed
                                EssentialGestureRow(
                                    label = "Single press",
                                    valueLabel = essentialActionLabel(
                                        essentialActions.getValue(
                                            CaptureAccessibles.GESTURE_SINGLE,
                                        ),
                                    ),
                                    enabled = singleFreed,
                                    onClick = {
                                        essentialPickerGesture =
                                            CaptureAccessibles.GESTURE_SINGLE
                                    },
                                )
                                if (!singleFreed) {
                                    Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                                    Text(
                                        "Stays with Essential Space until freed above.",
                                        color = colors.textMuted,
                                        fontSize = EssenciaTypeSizes.caption,
                                    )
                                }
                                EssenciaDivider()
                                EssentialGestureRow(
                                    label = "Press and hold",
                                    valueLabel = essentialActionLabel(
                                        essentialActions.getValue(
                                            CaptureAccessibles.GESTURE_HOLD,
                                        ),
                                    ),
                                    enabled = true,
                                    onClick = {
                                        essentialPickerGesture =
                                            CaptureAccessibles.GESTURE_HOLD
                                    },
                                )
                                EssenciaDivider()
                                EssentialGestureRow(
                                    label = "Double press",
                                    valueLabel = essentialActionLabel(
                                        essentialActions.getValue(
                                            CaptureAccessibles.GESTURE_DOUBLE,
                                        ),
                                    ),
                                    enabled = true,
                                    onClick = {
                                        essentialPickerGesture =
                                            CaptureAccessibles.GESTURE_DOUBLE
                                    },
                                )
                                EssenciaDivider()
                                EssentialGestureRow(
                                    label = "Triple press",
                                    valueLabel = essentialActionLabel(
                                        essentialActions.getValue(
                                            CaptureAccessibles.GESTURE_TRIPLE,
                                        ),
                                    ),
                                    enabled = true,
                                    onClick = {
                                        essentialPickerGesture =
                                            CaptureAccessibles.GESTURE_TRIPLE
                                    },
                                )
                            }
                            Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
                            EssenciaCard(padding = EssenciaSpacing.lg) {
                                SettingsSwitchSection(
                                    title = "Hold to talk",
                                    description = "Voice started by holding the " +
                                        "Essential Key or power button submits " +
                                        "the moment you let go. Off = tap send. " +
                                        "Text captures are unaffected.",
                                    checked = holdToTalk,
                                    onCheckedChange = { enabled ->
                                        holdToTalk = enabled
                                        CaptureAccessibles.setHoldToTalk(
                                            context, enabled,
                                        )
                                    },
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
                                        CaptureAccessibles.ASSIST_SCREENSHOT_TEXT to "Text",
                                        CaptureAccessibles.ASSIST_SCREENSHOT_VOICE to "Voice",
                                        CaptureAccessibles.ASSIST_OPEN_APP to "Open",
                                    ).forEach { (key, label) ->
                                        EssenciaPill(
                                            label = label,
                                            selected = assistAction == key,
                                            modifier = Modifier.weight(1f),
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
                                    description = "Ongoing text, voice, and open " +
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
                                SettingsCardTitle("Backup")
                                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                                SettingsCardDescription(
                                    "Export every capture, task, and collection to a " +
                                        "folder with Markdown notes and a lossless backup.json. " +
                                        "Import merges a backup.json back in — newer local " +
                                        "changes win, nothing is deleted.",
                                )
                                if (backupExporting || backupImporting) {
                                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                                    EssenciaAiBadge(
                                        if (backupImporting) "IMPORTING" else "EXPORTING",
                                    )
                                }
                                Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
                                EssenciaButton(
                                    label = if (backupExporting) {
                                        "Exporting…"
                                    } else {
                                        "Export backup"
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                    variant = EssenciaButtonVariant.Primary,
                                    enabled = core != null && !backupExporting &&
                                        !backupImporting,
                                    onClick = {
                                        val saved = WorkspaceBackup.savedTreeUri(context)
                                        if (saved != null) {
                                            startBackupExport(saved)
                                        } else {
                                            backupTreeLauncher.launch(null)
                                        }
                                    },
                                )
                                backupResult?.let { outcome ->
                                    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                                    SettingsMonoPanel(
                                        "${outcome.folderName}\n" +
                                            "${outcome.captureCount} captures · " +
                                            "${outcome.taskCount} tasks · " +
                                            "${outcome.collectionCount} collections · " +
                                            "${outcome.eventCount} events",
                                    )
                                }
                                backupError?.let { msg ->
                                    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                                    EssenciaBanner(
                                        message = msg,
                                        tone = EssenciaBannerTone.Error,
                                    )
                                }
                                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                                EssenciaDivider()
                                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                                EssenciaButton(
                                    label = if (backupImporting) {
                                        "Importing…"
                                    } else {
                                        "Import backup"
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                    variant = EssenciaButtonVariant.Secondary,
                                    enabled = core != null && !backupImporting &&
                                        !backupExporting,
                                    onClick = {
                                        backupImportLauncher.launch(
                                            arrayOf("application/json", "text/plain"),
                                        )
                                    },
                                )
                                backupImportResult?.let { result ->
                                    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                                    SettingsMonoPanel(result)
                                }
                                backupImportError?.let { msg ->
                                    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                                    EssenciaBanner(
                                        message = msg,
                                        tone = EssenciaBannerTone.Error,
                                    )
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

    // Essential Key action picker (ADR-0037): one sheet per gesture,
    // check mark on the current action. Single press additionally
    // offers "Follow assistant action" (the pre-configuration default).
    essentialPickerGesture?.let { gesture ->
        val options = if (gesture == CaptureAccessibles.GESTURE_SINGLE) {
            listOf(
                CaptureAccessibles.ACTION_ASSISTANT,
                CaptureAccessibles.ACTION_SCREENSHOT_TEXT,
                CaptureAccessibles.ACTION_SCREENSHOT_VOICE,
                CaptureAccessibles.ACTION_OPEN_APP,
                CaptureAccessibles.ACTION_NONE,
            )
        } else {
            listOf(
                CaptureAccessibles.ACTION_SCREENSHOT_TEXT,
                CaptureAccessibles.ACTION_SCREENSHOT_VOICE,
                CaptureAccessibles.ACTION_OPEN_APP,
                CaptureAccessibles.ACTION_NONE,
            )
        }
        EssenciaModalSheet(onDismiss = { essentialPickerGesture = null }) {
            Text(
                essentialGestureLabel(gesture),
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            options.forEach { action ->
                val selected = essentialActions[gesture] == action
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .clickable {
                            CaptureAccessibles.setEssentialGestureAction(
                                context,
                                gesture,
                                action,
                            )
                            essentialActions = essentialActions + (gesture to action)
                            essentialPickerGesture = null
                        }
                        .semantics {
                            contentDescription = essentialActionLabel(action)
                        },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        essentialActionLabel(action),
                        color = colors.textPrimary,
                        fontSize = EssenciaTypeSizes.body,
                        fontWeight = if (selected) {
                            FontWeight.SemiBold
                        } else {
                            FontWeight.Normal
                        },
                        maxLines = 1,
                        modifier = Modifier.weight(1f),
                    )
                    if (selected) {
                        Icon(
                            painter = painterResource(
                                dev.essencia.mobile.R.drawable.ic_check,
                            ),
                            contentDescription = null,
                            tint = colors.textPrimary,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
            }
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
            // No vertical row padding (ADR-0036): the panel's uniform
            // md card padding is the only inset, so top/bottom panel
            // spacing matches the left/right. Rows stay ≥56dp.
            .heightIn(min = 56.dp)
            .clickable(onClick = onClick)
            .semantics { contentDescription = entry.label },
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

/** Essential Key gesture row (ADR-0037): gesture label left, current
 *  action as a tabular-mono value with chevron trailing; whole row
 *  opens the action picker sheet. Disabled rows (single press while
 *  Essential Space still owns it) mute and do not respond. */
@Composable
private fun EssentialGestureRow(
    label: String,
    valueLabel: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(enabled = enabled, onClick = onClick)
            .semantics { contentDescription = label },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            color = if (enabled) colors.textPrimary else colors.textMuted,
            fontSize = EssenciaTypeSizes.body,
            maxLines = 1,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = valueLabel,
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.small,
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
