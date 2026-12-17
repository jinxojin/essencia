package dev.essencia.mobile.setup

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.view.accessibility.AccessibilityManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.setValue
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
import dev.essencia.mobile.components.EssenciaBackHeader
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.EssenciaModalSheet
import dev.essencia.mobile.capture.CaptureNotification
import dev.essencia.mobile.capture.EngineAlwaysOn
import dev.essencia.mobile.models.ModelRegistry
import dev.essencia.mobile.models.ModelTask
import dev.essencia.mobile.models.NativeCpuGate
import dev.essencia.mobile.components.EssenciaSectionLabel
import dev.essencia.mobile.components.EssenciaTextField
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
import uniffi.essencia_core.BackupMediaSummaryFfi
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_core.PairedDeviceFfi
import uniffi.essencia_core.SyncFailureFfi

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
    // Clipboard suggestion toggle changes (ADR-0089): the scaffold
    // owns probe/clear since the processor hosts intake there.
    onClipboardSuggestChange: (Boolean) -> Unit = {},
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
    // Open-app picker (2026-12-14): choosing OPEN_CUSTOM_APP in the
    // gesture picker opens this installed-apps sheet on top.
    var appPickerGesture by remember { mutableStateOf<String?>(null) }
    var appSearchDraft by remember { mutableStateOf("") }

    var captureNotif by remember {
        mutableStateOf(CaptureAccessibles.notificationEnabled(context))
    }
    var holdToTalk by remember {
        mutableStateOf(CaptureAccessibles.holdToTalk(context))
    }
    var clipboardSuggest by remember {
        mutableStateOf(CaptureAccessibles.clipboardSuggestEnabled(context))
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
            val visionPath = registry.resolvedModelPath(ModelTask.VISION) ?: ""
            if (textPath.isEmpty() && speechPath.isEmpty()) return@launch
            withContext(Dispatchers.IO) {
                runCatching {
                    currentTransport.warmProcessingEngine(
                        textPath,
                        registry.benchThreads.toUInt(),
                        speechPath,
                        visionPath,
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
    // Include-media switch (2026-12-14): persisted, default on.
    // The summary is the size preview under the switch; refreshed
    // on open and after each export/import (backfill/import change
    // what exists under blobs/).
    var backupIncludeMedia by remember {
        mutableStateOf(WorkspaceBackup.includeMedia(context))
    }
    var backupMediaSummary by remember {
        mutableStateOf<BackupMediaSummaryFfi?>(null)
    }
    var backupMediaTick by remember { mutableIntStateOf(0) }

    var startBackupImport: (Uri) -> Unit = {}

    // Folder pick (2026-12-14): a backup's media/ files are only
    // reachable through a tree grant — a single-file pick of
    // backup.json cannot read its sibling media folder.
    val backupImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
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
                    val run = withContext(Dispatchers.IO) {
                        WorkspaceBackup.importBackup(context, currentCore, uri)
                    }
                    val counts = run.counts
                    val total = counts.captures + counts.trashedCaptures +
                        counts.tasks + counts.collections + counts.events
                    backupImportResult = buildString {
                        if (total == 0u) {
                            append("Already up to date — nothing new to import")
                        } else {
                            append("Imported: ${counts.captures} captures")
                            if (counts.trashedCaptures > 0u) {
                                append(" · ${counts.trashedCaptures} trashed")
                            }
                            append(" · ${counts.tasks} tasks")
                            append(" · ${counts.collections} collections")
                            append(" · ${counts.events} events")
                        }
                        val media = run.media
                        if (!media.folderFound) {
                            append("\nNo media folder — records only.")
                        } else {
                            append("\nMedia: ${media.imported} files imported")
                            if (media.alreadyPresent > 0) {
                                append(" · ${media.alreadyPresent} already present")
                            }
                            if (media.failed > 0) {
                                append(" · ${media.failed} failed verification")
                            }
                            if (media.skipped > 0) {
                                append(" · ${media.skipped} skipped")
                            }
                        }
                    }
                    backupMediaTick++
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
                        WorkspaceBackup.export(
                            context,
                            currentCore,
                            treeUri,
                            backupIncludeMedia,
                        )
                    }
                    backupResult = outcome
                    backupMediaTick++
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

    // Vault-synced media-sync toggles (default on): loaded from the
    // core singleton so both devices show the converged values.
    var syncImagesPref by remember { mutableStateOf(true) }
    var syncAudioPref by remember { mutableStateOf(true) }
    // Opt-in iroh relay for VPN / 5G sync (default OFF, synced):
    // flips rebind dials immediately and restart the foreground
    // listener when one is running.
    var allowRelayPref by remember { mutableStateOf(false) }
    // Honest sync-settings status (audit fix): save/load failures
    // surface instead of swallowing, plus the remembered
    // failed-sync-event list for Settings > Sync.
    var syncPrefsError by remember { mutableStateOf<String?>(null) }
    var syncFailures by remember { mutableStateOf<List<SyncFailureFfi>>(emptyList()) }

    // Opt-in periodic background Wi-Fi sync (default OFF): persisted
    // locally (device choice, not synced) and re-scheduled on every
    // Settings open so a reboot cannot silently drop the opt-in.
    var backgroundSync by remember {
        mutableStateOf(
            dev.essencia.mobile.sync.BackgroundSyncScheduler.isEnabled(context),
        )
    }
    LaunchedEffect(Unit) {
        if (backgroundSync) {
            dev.essencia.mobile.sync.BackgroundSyncScheduler.schedule(context)
        }
    }

    fun setSyncPrefs(syncImages: Boolean, syncAudio: Boolean, allowRelay: Boolean) {
        val currentCore = core ?: return
        val previousImages = syncImagesPref
        val previousAudio = syncAudioPref
        val previousRelay = allowRelayPref
        syncImagesPref = syncImages
        syncAudioPref = syncAudio
        allowRelayPref = allowRelay
        settingsScope.launch {
            syncPrefsError = null
            try {
                withContext(Dispatchers.IO) {
                    currentCore.setSyncPrefs(syncImages, syncAudio, allowRelay)
                    if (allowRelay != previousRelay) {
                        // Rebind with the new preset right away: the
                        // foreground listener (when running) restarts
                        // in place; the next dial reads the prefs too.
                        // A restart failure must not lie about the
                        // toggle: the setting DID save, so keep it on
                        // and say the listener picks it up next start.
                        runCatching {
                            transport?.restartLanListenerIfRunning(
                                File(context.filesDir, "blobs").absolutePath,
                            )
                        }.exceptionOrNull()?.let { restartError ->
                            syncPrefsError = "Relay setting saved, but " +
                                "the listener could not restart with it " +
                                "(${restartError.message ?: "error"}). It " +
                                "applies the next time the listener starts."
                        }
                    }
                }
                // A prefs write is a user write: the scaffold's
                // data-changed hook schedules the silent auto-sync,
                // and the post-batch blob phase applies the new
                // filter in that same session.
                onDataChanged()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                syncImagesPref = previousImages
                syncAudioPref = previousAudio
                allowRelayPref = previousRelay
                syncPrefsError = "Sync settings could not be saved " +
                    "(${e.message ?: "error"}). Showing the previous values."
            }
        }
    }

    fun clearSyncFailures() {
        val currentCore = core ?: return
        settingsScope.launch {
            try {
                withContext(Dispatchers.IO) { currentCore.clearSyncFailures() }
                syncFailures = emptyList()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                syncPrefsError = "Could not clear the sync problems " +
                    "list (${e.message ?: "error"})."
            }
        }
    }

    LaunchedEffect(core) {
        if (core != null) {
            peers = withContext(Dispatchers.IO) {
                runCatching { core.pairedDevices() }.getOrDefault(emptyList())
            }
            try {
                val prefs = withContext(Dispatchers.IO) { core.getSyncPrefs() }
                syncImagesPref = prefs.syncImages
                syncAudioPref = prefs.syncAudio
                allowRelayPref = prefs.allowRelay
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                syncPrefsError = "Sync settings could not be loaded " +
                    "(${e.message ?: "error"}) — showing defaults."
            }
            syncFailures = withContext(Dispatchers.IO) {
                runCatching { core.syncFailures() }.getOrDefault(emptyList())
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

    // Media size preview under the backup switch; refreshed when
    // the core opens and after each export/import above.
    LaunchedEffect(core, backupMediaTick) {
        val currentCore = core ?: return@LaunchedEffect
        backupMediaSummary = withContext(Dispatchers.IO) {
            runCatching {
                WorkspaceBackup.mediaSummary(context, currentCore)
            }.getOrNull()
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
                    SetupPage.About to dev.essencia.mobile.BuildConfig.VERSION_NAME,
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
                        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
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
                val current = checkNotNull(page) { "detail page requires a page" }
                EssenciaBackHeader(
                    groupLabel = current.label,
                    onBack = { onPageChange(null) },
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                when (current) {
                    SetupPage.Appearance -> SettingsAppearancePage(
                        themeMode = themeMode,
                        onThemeModeChange = onThemeModeChange,
                        extraDark = extraDark,
                        onExtraDarkChange = onExtraDarkChange,
                    )
                    SetupPage.LocalAi -> SettingsLocalAiPage(
                        autoProcess = autoProcess,
                        onAutoProcessChange = { autoProcess = it },
                        gesturePrewarm = gesturePrewarm,
                        onGesturePrewarmChange = { gesturePrewarm = it },
                        engineAlwaysOn = engineAlwaysOn,
                        onEngineAlwaysOnChange = { engineAlwaysOn = it },
                        onWarmEngine = { warmEngineNow() },
                        transport = transport,
                    )
                    SetupPage.Capture -> SettingsCapturePage(
                        accessibilityOn = accessibilityOn,
                        singlePressFreed = singlePressFreed,
                        nothingPackages = nothingPackages,
                        volumeShortcut = volumeShortcut,
                        onVolumeShortcutChange = { volumeShortcut = it },
                        holdToTalk = holdToTalk,
                        onHoldToTalkChange = { holdToTalk = it },
                        clipboardSuggest = clipboardSuggest,
                        onClipboardSuggestChange = { enabled ->
                            clipboardSuggest = enabled
                            onClipboardSuggestChange(enabled)
                        },
                        captureNotif = captureNotif,
                        notifPermissionNeeded = notifPermissionNeeded,
                        onCaptureNotifChange = { setCaptureNotif(it) },
                        onRequestCaptureNotifPermission = {
                            notifPermissionLauncher.launch(
                                Manifest.permission.POST_NOTIFICATIONS,
                            )
                        },
                        essentialActions = essentialActions,
                        onEssentialPickerGesture = { essentialPickerGesture = it },
                        assistAction = assistAction,
                        onAssistActionChange = { assistAction = it },
                    )
                    SetupPage.Storage -> SettingsStoragePage(
                        storage = storage,
                        backupExporting = backupExporting,
                        backupImporting = backupImporting,
                        backupResult = backupResult,
                        backupError = backupError,
                        backupImportResult = backupImportResult,
                        backupImportError = backupImportError,
                        coreAvailable = core != null,
                        trashCount = trashCount,
                        onOpenTrash = onOpenTrash,
                        onExportBackup = { uri -> startBackupExport(uri) },
                        onPickBackupFolder = { backupTreeLauncher.launch(null) },
                        onImportBackup = {
                            backupImportLauncher.launch(null)
                        },
                        backupIncludeMedia = backupIncludeMedia,
                        onBackupIncludeMediaChange = { enabled ->
                            backupIncludeMedia = enabled
                            WorkspaceBackup.setIncludeMedia(context, enabled)
                        },
                        backupMediaSummaryText = backupMediaSummary?.let { summary ->
                            if (summary.fileCount == 0u && summary.missingCount == 0u) {
                                "No media files on this device yet."
                            } else {
                                buildString {
                                    append(
                                        "${summary.fileCount} files · " +
                                            "${formatBytes(summary.totalBytes.toLong())}.",
                                    )
                                    if (summary.missingCount > 0u) {
                                        append(
                                            " ${summary.missingCount} referenced " +
                                                "files are missing on this device.",
                                        )
                                    }
                                }
                            }
                        } ?: "Measuring media…",
                        onBackupErrorDismiss = { backupError = null },
                        onBackupImportErrorDismiss = { backupImportError = null },
                    )
                    SetupPage.Sync -> SettingsSyncPage(
                        deviceId = deviceId,
                        peers = peers,
                        transportReady = transportReady,
                        onSyncNow = onSyncNow,
                        onOpenPairing = onOpenPairing,
                        syncImages = syncImagesPref,
                        syncAudio = syncAudioPref,
                        onSyncImagesChange = { setSyncPrefs(it, syncAudioPref, allowRelayPref) },
                        onSyncAudioChange = { setSyncPrefs(syncImagesPref, it, allowRelayPref) },
                        allowRelay = allowRelayPref,
                        onAllowRelayChange = { setSyncPrefs(syncImagesPref, syncAudioPref, it) },
                        backgroundSync = backgroundSync,
                        onBackgroundSyncChange = { enabled ->
                            backgroundSync = enabled
                            dev.essencia.mobile.sync.BackgroundSyncScheduler
                                .setEnabled(context, enabled)
                        },
                        syncPrefsError = syncPrefsError,
                        syncFailures = syncFailures,
                        onClearSyncFailures = { clearSyncFailures() },
                        onSyncPrefsErrorDismiss = { syncPrefsError = null },
                    )
                    SetupPage.About -> SettingsAboutPage()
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
                CaptureAccessibles.ACTION_CAMERA,
                CaptureAccessibles.ACTION_FLASHLIGHT,
                CaptureAccessibles.ACTION_SOUND_MODE,
                CaptureAccessibles.ACTION_DND,
                CaptureAccessibles.ACTION_OPEN_CUSTOM_APP,
                CaptureAccessibles.ACTION_NONE,
            )
        } else {
            listOf(
                CaptureAccessibles.ACTION_SCREENSHOT_TEXT,
                CaptureAccessibles.ACTION_SCREENSHOT_VOICE,
                CaptureAccessibles.ACTION_OPEN_APP,
                CaptureAccessibles.ACTION_CAMERA,
                CaptureAccessibles.ACTION_FLASHLIGHT,
                CaptureAccessibles.ACTION_SOUND_MODE,
                CaptureAccessibles.ACTION_DND,
                CaptureAccessibles.ACTION_OPEN_CUSTOM_APP,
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
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            options.forEach { action ->
                val selected = essentialActions[gesture] == action
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .clickable {
                            if (action == CaptureAccessibles.ACTION_OPEN_CUSTOM_APP) {
                                appPickerGesture = gesture
                            } else {
                                CaptureAccessibles.setEssentialGestureAction(
                                    context,
                                    gesture,
                                    action,
                                )
                                essentialActions = essentialActions + (gesture to action)
                                essentialPickerGesture = null
                            }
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

    // Open-app picker (2026-12-14): installed launchable apps for
    // one gesture's OPEN_CUSTOM_APP action, opened on top of the
    // gesture picker. Essencia itself is excluded (plain Open).
    appPickerGesture?.let { gesture ->
        val apps = remember {
            val pm = context.packageManager
            val launchIntent = Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
            pm.queryIntentActivities(launchIntent, 0)
                .mapNotNull { resolve ->
                    val pkg = resolve.activityInfo.packageName
                    if (pkg == context.packageName) {
                        null
                    } else {
                        resolve.loadLabel(pm).toString() to pkg
                    }
                }
                .distinctBy { it.second }
                .sortedBy { it.first.lowercase() }
        }
        val filteredApps = if (appSearchDraft.isBlank()) {
            apps
        } else {
            apps.filter { (label, pkg) ->
                label.contains(appSearchDraft, ignoreCase = true) ||
                    pkg.contains(appSearchDraft, ignoreCase = true)
            }
        }
        EssenciaModalSheet(onDismiss = { appPickerGesture = null }) {
            Text(
                "Open app",
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Text(
                "Choose the app this press opens.",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaTextField(
                value = appSearchDraft,
                onValueChange = { appSearchDraft = it },
                placeholder = "Search apps",
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp),
            ) {
                LazyColumn {
                    items(filteredApps, key = { it.second }) { (label, pkg) ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    CaptureAccessibles.setEssentialGestureAction(
                                        context,
                                        gesture,
                                        CaptureAccessibles.ACTION_OPEN_CUSTOM_APP,
                                    )
                                    CaptureAccessibles.setOpenAppPackage(
                                        context,
                                        gesture,
                                        pkg,
                                    )
                                    essentialActions = essentialActions + (
                                        gesture to CaptureAccessibles.ACTION_OPEN_CUSTOM_APP
                                        )
                                    appPickerGesture = null
                                    essentialPickerGesture = null
                                    appSearchDraft = ""
                                }
                                .padding(vertical = EssenciaSpacing.sm),
                        ) {
                            Text(
                                label,
                                color = colors.textPrimary,
                                fontSize = EssenciaTypeSizes.body,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                pkg,
                                color = colors.textSecondary,
                                fontSize = EssenciaTypeSizes.caption,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        }
    }

}
