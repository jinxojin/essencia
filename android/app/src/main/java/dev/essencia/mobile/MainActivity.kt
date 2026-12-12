package dev.essencia.mobile

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.net.Uri
import android.os.Bundle
import androidx.core.content.IntentCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import android.content.Intent
import androidx.core.content.ContextCompat
import dev.essencia.mobile.components.EssenciaBanner
import dev.essencia.mobile.components.EssenciaBottomBar
import dev.essencia.mobile.components.EssenciaDestination
import dev.essencia.mobile.components.EssenciaBannerTone
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaEmptyState
import dev.essencia.mobile.components.EssenciaSectionLabel
import dev.essencia.mobile.components.EssenciaStatusChip
import dev.essencia.mobile.components.EssenciaTextField
import dev.essencia.mobile.identity.DeviceIdentityStore
import dev.essencia.mobile.identity.StoredIdentity
import dev.essencia.mobile.pairing.PairingScreen
import dev.essencia.mobile.sync.SyncService
import dev.essencia.mobile.sync.SyncStateHolder
import dev.essencia.mobile.theme.EssenciaPalette
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.essencia_core.CaptureFfi
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_core.TaskFfi
import uniffi.essencia_core.generateDeviceIdentity
import uniffi.essencia_core.generateVaultKey
import uniffi.essencia_mobile.TransportHandle
import uniffi.essencia_mobile.generateEndpointSecret
import uniffi.essencia_mobile.newTransportHandle

/** Everything the first-launch open produced, kept as UI state. */
private data class OpenWorkspace(
    val core: CoreHandle,
    val deviceId: String,
    val transport: TransportHandle,
    val secretKeyBase64: String,
    val vaultKeyBase64: String,
    val endpointSecretBase64: String,
)

class MainActivity : ComponentActivity() {

    companion object {
        /** Capture-entry mode extra understood by the scaffold (ADR-0012). */
        const val EXTRA_MODE = "dev.essencia.mobile.extra.MODE"

        /** Open Essencia only (no capture). */
        const val MODE_NOTE = "note"

        /** Standalone voice note (assistant fallback / legacy entries). */
        const val MODE_VOICE = "voice"
    }

    /** Pending share-sheet text (ACTION_SEND), consumed by the scaffold
     *  screen once the workspace is open. Survives onNewIntent because
     *  launchMode is singleTop. */
    private val sharedTextState = mutableStateOf<String?>(null)

    /** Pending capture mode from hotkey/notification/assistant entry. */
    private val captureModeState = mutableStateOf<String?>(null)

    /** Pending shared image URIs (ACTION_SEND / SEND_MULTIPLE, image types). */
    private val pendingImageUris = mutableStateOf<List<Uri>>(emptyList())

    /** Theme preference (Settings > Appearance): system/light/dark + extra dark. */
    private val themeModeState = mutableStateOf("system")
    private val extraDarkState = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Edge-to-edge + explicit insets (essencia-mobile-ui §1.8): the
        // scaffold pads for system bars. IME padding is applied to the
        // content column only (fields/lists stay above the keyboard);
        // the floating bottom dock overlays the scaffold pinned to the
        // bottom and deliberately does not rise with the keyboard.
        enableEdgeToEdge()
        val themePrefs = getSharedPreferences("essencia_theme", MODE_PRIVATE)
        themeModeState.value = themePrefs.getString("theme_mode", "system") ?: "system"
        extraDarkState.value = themePrefs.getBoolean("extra_dark", false)
        sharedTextState.value = extractSharedText(intent)
        captureModeState.value = extractMode(intent)
        pendingImageUris.value = extractImageUris(intent)
        if (dev.essencia.mobile.essentialkey.CaptureAccessibles
                .notificationEnabled(this)
        ) {
            dev.essencia.mobile.capture.CaptureNotification.show(this)
        }
        setContent {
            val systemDark = isSystemInDarkTheme()
            val palette = when (themeModeState.value) {
                "light" -> EssenciaPalette.Light
                "dark" -> if (extraDarkState.value) {
                    EssenciaPalette.ExtraDark
                } else {
                    EssenciaPalette.Dark
                }
                else -> if (systemDark) {
                    if (extraDarkState.value) {
                        EssenciaPalette.ExtraDark
                    } else {
                        EssenciaPalette.Dark
                    }
                } else {
                    EssenciaPalette.Light
                }
            }
            EssenciaTheme(palette) {
                val colors = EssenciaTheme.colors
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(colors.background)
                        .windowInsetsPadding(WindowInsets.systemBars)
                        .clipToBounds(),
                ) {
                    EssenciaScaffoldScreen(
                        sharedTextState,
                        captureModeState,
                        pendingImageUris,
                        themeMode = themeModeState.value,
                        extraDark = extraDarkState.value,
                        onThemeModeChange = { mode ->
                            themeModeState.value = mode
                            themePrefs.edit().putString("theme_mode", mode).commit()
                        },
                        onExtraDarkChange = { enabled ->
                            extraDarkState.value = enabled
                            themePrefs.edit().putBoolean("extra_dark", enabled).commit()
                        },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        sharedTextState.value = extractSharedText(intent)
        captureModeState.value = extractMode(intent)
        pendingImageUris.value = extractImageUris(intent)
    }

    private fun extractSharedText(intent: Intent?): String? {
        if (intent?.action != Intent.ACTION_SEND) return null
        return intent.getStringExtra(Intent.EXTRA_TEXT)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    /** Capture mode from tile/notification/hotkey extras, or the
     *  configured assistant action for a bare ACTION_ASSIST
     *  (ADR-0012/0038). Screenshot combos take the screenshot through
     *  the accessibility service, which re-opens this activity at the
     *  input mode carrying the saved capture id. */
    private fun extractMode(intent: Intent?): String? {
        intent?.getStringExtra(EXTRA_MODE)?.let { return it }
        if (intent?.action != Intent.ACTION_ASSIST) return null
        val service = dev.essencia.mobile.essentialkey.EssentialKeyService.instance
        return when (dev.essencia.mobile.essentialkey.CaptureAccessibles
            .assistAction(this)
        ) {
            dev.essencia.mobile.essentialkey.CaptureAccessibles.ASSIST_SCREENSHOT_TEXT -> {
                if (service != null) {
                    service.captureScreen(
                        400,
                        dev.essencia.mobile.capture.CaptureComposerActivity.MODE_TEXT,
                    )
                    null
                } else {
                    MODE_NOTE
                }
            }
            dev.essencia.mobile.essentialkey.CaptureAccessibles.ASSIST_SCREENSHOT_VOICE -> {
                if (service != null) {
                    service.captureScreen(
                        400,
                        dev.essencia.mobile.capture.CaptureComposerActivity.MODE_VOICE,
                        // Assistant gesture = power still held:
                        // hold-to-talk armed (ADR-0065).
                        holdToTalk = true,
                        pushToTalkSource =
                            dev.essencia.mobile.capture.PushToTalkSource
                                .POWER_BUTTON,
                    )
                    null
                } else {
                    MODE_NOTE
                }
            }
            else -> MODE_NOTE
        }
    }

    /** Shared image URIs from SEND / SEND_MULTIPLE image intents. */
    private fun extractImageUris(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        val type = intent.type ?: return emptyList()
        if (!type.startsWith("image/")) return emptyList()
        return when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(
                IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java),
            )
            Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(
                intent,
                Intent.EXTRA_STREAM,
                Uri::class.java,
            ) ?: emptyList()
            else -> emptyList()
        }
    }
}

/**
 * First-run workspace screen: loads the Keystore-wrapped device
 * identity + vault key + endpoint secret (creating them on first
 * launch), opens the on-disk workspace DB in `essencia-core`, lists/
 * saves notes, and can start a foreground sync session with the first
 * paired device. QR pairing UI is a later M3 step (see TASKS.md).
 *
 * There is no in-app capture control anywhere in the shell (ADR-0017):
 * capturing happens only through the shortcut/hotkey accessibles
 * (ADR-0012), whose intake the scaffold-owned processor hosts. All
 * colors/spacing come from EssenciaTheme tokens.
 */
@Composable
private fun EssenciaScaffoldScreen(
    sharedTextState: MutableState<String?>,
    captureModeState: MutableState<String?>,
    pendingImageUrisState: MutableState<List<Uri>>,
    themeMode: String,
    extraDark: Boolean,
    onThemeModeChange: (String) -> Unit,
    onExtraDarkChange: (Boolean) -> Unit,
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    var handle by remember { mutableStateOf<CoreHandle?>(null) }
    var transport by remember { mutableStateOf<TransportHandle?>(null) }
    var deviceId by remember { mutableStateOf<String?>(null) }
    var secretKeyBase64 by remember { mutableStateOf<String?>(null) }
    var vaultKeyBase64 by remember { mutableStateOf<String?>(null) }
    var endpointSecretBase64 by remember { mutableStateOf<String?>(null) }
    var showPairing by remember { mutableStateOf(false) }
    var destination by remember { mutableStateOf(EssenciaDestination.ForYou) }
    // Search state is scaffold-owned (ADR-0016): the query feeds both the
    // dock's search-input mode and SearchScreen's results — one field,
    // one state. `searchActive` is true only while that dock input is
    // shown; it activates on tap/drag-end onto Search and concludes when
    // the user leaves the Search tab or dismisses search (dock back
    // arrow / system back), never merely on query submit.
    var searchQuery by remember { mutableStateOf("") }
    var searchActive by remember { mutableStateOf(false) }
    val concludeSearch: () -> Unit = {
        searchActive = false
        searchQuery = ""
    }
    // Focus lives with the scaffold (real window): when search activates,
    // the dock input composes and this requests focus after apply. The
    // dock itself never requests focus (keeps host renders input-free).
    val searchFocusRequester = remember { androidx.compose.ui.focus.FocusRequester() }
    LaunchedEffect(searchActive && destination == EssenciaDestination.Search) {
        if (searchActive && destination == EssenciaDestination.Search) {
            try {
                searchFocusRequester.requestFocus()
            } catch (_: Exception) {
                // Field not attached yet this frame; tapping it focuses.
            }
        }
    }
    var trashCount by remember { mutableStateOf(0) }
    var showTrash by remember { mutableStateOf(false) }
    // Settings drill-down page (ADR-0035): hoisted here so the Trash /
    // Pairing full-screen swaps — which unmount SettingsScreen — return
    // to the detail page the user came from.
    var settingsPageName by remember { mutableStateOf<String?>(null) }
    var inspectorId by remember { mutableStateOf<String?>(null) }
    var notes by remember { mutableStateOf<List<CaptureFfi>>(emptyList()) }
    // For You home data (ADR-0017): tasks reload whenever the
    // capture list refreshes (startup, processing, resume), so counts
    // and lists always derive from the workspace store, never hardcode.
    var tasks by remember { mutableStateOf<List<TaskFfi>>(emptyList()) }
    var startupError by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        try {
            val result = withContext(Dispatchers.IO) {
                val store = DeviceIdentityStore(context)
                val loaded = store.load() ?: run {
                    val generated = generateDeviceIdentity()
                    val fresh = StoredIdentity(
                        deviceId = generated.deviceId,
                        secretKeyBase64 = generated.secretKeyBase64,
                        vaultKeyBase64 = generateVaultKey(),
                    )
                    store.save(fresh)
                    fresh
                }
                // Pre-slice-6 installs have no endpoint secret yet:
                // mint and persist one without touching the vault.
                val identity = if (loaded.endpointSecretBase64.isEmpty()) {
                    loaded.copy(endpointSecretBase64 = generateEndpointSecret())
                        .also { store.save(it) }
                } else {
                    loaded
                }
                val dbPath = java.io.File(context.filesDir, "essencia.db").absolutePath
                val opened = CoreHandle.open(dbPath, identity.deviceId, identity.vaultKeyBase64)
                val transportHandle = newTransportHandle(opened, identity.endpointSecretBase64)
                SyncStateHolder.core = opened
                SyncStateHolder.transport = transportHandle
                OpenWorkspace(
                    core = opened,
                    deviceId = identity.deviceId,
                    transport = transportHandle,
                    secretKeyBase64 = identity.secretKeyBase64,
                    vaultKeyBase64 = identity.vaultKeyBase64,
                    endpointSecretBase64 = identity.endpointSecretBase64,
                )
            }
            handle = result.core
            deviceId = result.deviceId
            transport = result.transport
            secretKeyBase64 = result.secretKeyBase64
            vaultKeyBase64 = result.vaultKeyBase64
            endpointSecretBase64 = result.endpointSecretBase64
            notes = withContext(Dispatchers.IO) {
                result.core.listCaptures(
                    dev.essencia.mobile.home.CAPTURE_PAGE_SIZE.toUInt(),
                )
            }
            // 30-day trash retention sweep at workspace open (ADR-0075),
            // before the count is read. Best-effort: a failed sweep
            // surfaces on the next Trash open instead of blocking launch.
            withContext(Dispatchers.IO) {
                runCatching {
                    result.core.purgeExpiredTrash(
                        dev.essencia.mobile.trash.localTimestampNow(),
                    )
                }
            }
            trashCount = withContext(Dispatchers.IO) {
                result.core.listTrashedCaptures(50u).size
            }
        } catch (e: Exception) {
            startupError = e.message ?: "core failed to open"
        }
    }

    // Sync start (ADR-0006 slice 6): resolves the first paired device
    // with a node id and starts the foreground SyncService. On
    // Android 13+ the notification permission is requested at this
    // user-initiated moment, then sync starts either way.
    val startSyncWithFirstPaired: () -> Unit = {
        val current = handle
        if (current != null) {
            scope.launch {
                try {
                    val peer = withContext(Dispatchers.IO) {
                        current.pairedDevices().firstOrNull { it.nodeId != null }
                    }
                    val nodeId = peer?.nodeId
                    if (nodeId == null) {
                        startupError = "No paired device yet — QR pairing arrives in a later step."
                    } else {
                        val intent = Intent(context, SyncService::class.java)
                            .putExtra(SyncService.EXTRA_PEER_NODE_ID, nodeId)
                        ContextCompat.startForegroundService(context, intent)
                    }
                } catch (e: Exception) {
                    startupError = e.message ?: "sync failed to start"
                }
            }
        }
    }
    val notifPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        startSyncWithFirstPaired()
    }
    val needsNotifPermission = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) != PackageManager.PERMISSION_GRANTED

    // Scaffold-owned processing (ADR-0010/0011): survives tab switches.
    val processor = dev.essencia.mobile.home.rememberCaptureProcessor(
        handle = handle,
        transport = transport,
        getNotes = { notes },
        setNotes = { notes = it },
        onTrashed = { trashCount += 1 },
        sharedTextState = sharedTextState,
        captureModeState = captureModeState,
        pendingImageUrisState = pendingImageUrisState,
    )

    // Workspace kind totals for the Library pills (ADR-0076): loaded
    // once per workspace open; refreshNotes keeps them current after.
    LaunchedEffect(handle) {
        val current = handle ?: return@LaunchedEffect
        try {
            processor.captureKindCounts = withContext(Dispatchers.IO) {
                current.captureKindCounts()
            }.associate { it.kind to it.count.toInt() }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            processor.error = e.message ?: "could not load capture counts"
        }
    }

    // Reload For You tasks whenever captures refresh (startup,
    // processing — which extracts tasks — resume, share intake).
    LaunchedEffect(notes, handle) {
        val current = handle ?: return@LaunchedEffect
        try {
            tasks = withContext(Dispatchers.IO) {
                current.listTasks(100u)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            processor.error = e.message ?: "could not load tasks"
        }
    }

    // For You checkbox: complete an open task / reopen a completed one
    // through the core, keeping the local list in sync.
    val toggleTask: (TaskFfi) -> Unit = { task ->
        val current = handle
        if (current != null) {
        scope.launch {
            try {
                val updated = withContext(Dispatchers.IO) {
                    current.setTaskStatus(
                        task.id,
                        if (task.status == "completed") "upcoming" else "completed",
                    )
                }
                tasks = tasks.map { if (it.id == updated.id) updated else it }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                processor.error = e.message ?: "could not update task"
            }
        }
        }
    }

    // Pairing flow (M3): full-screen swap while active. System Back
    // returns to Settings (ADR-0035) instead of exiting the app; the
    // scanner activity and confirm dialog consume Back first while
    // they are up.
    if (showPairing) {
        BackHandler { showPairing = false }
        val currentHandle = handle
        val currentSecret = secretKeyBase64
        val currentVault = vaultKeyBase64
        val currentEndpointSecret = endpointSecretBase64
        val currentDeviceId = deviceId
        if (
            currentHandle != null && currentSecret != null && currentVault != null &&
            currentEndpointSecret != null && currentDeviceId != null
        ) {
            PairingScreen(
                core = currentHandle,
                deviceId = currentDeviceId,
                secretKeyBase64 = currentSecret,
                vaultKeyBase64 = currentVault,
                endpointSecretBase64 = currentEndpointSecret,
                onVaultAdopted = { newVault ->
                    scope.launch {
                        try {
                            val reopened = withContext(Dispatchers.IO) {
                                val store = DeviceIdentityStore(context)
                                val current = store.load()
                                    ?: error("identity missing")
                                store.save(current.copy(vaultKeyBase64 = newVault))
                                SyncStateHolder.transport?.shutdown()
                                val dbPath = java.io.File(
                                    context.filesDir,
                                    "essencia.db",
                                ).absolutePath
                                val newCore = CoreHandle.open(
                                    dbPath,
                                    current.deviceId,
                                    newVault,
                                )
                                val newTransport = newTransportHandle(
                                    newCore,
                                    current.endpointSecretBase64,
                                )
                                SyncStateHolder.core = newCore
                                SyncStateHolder.transport = newTransport
                                currentHandle.close()
                                newCore to newTransport
                            }
                            handle = reopened.first
                            transport = reopened.second
                            vaultKeyBase64 = newVault
                            processor.refreshNotes()
                        } catch (e: Exception) {
                            startupError = e.message ?: "vault adoption failed"
                        }
                    }
                },
                onBack = { showPairing = false },
            )
            return
        }
    }

    if (showTrash) {
        // System Back returns to Settings (ADR-0035), not app exit.
        BackHandler { showTrash = false }
        val current = handle
        if (current != null) {
            dev.essencia.mobile.trash.TrashScreen(
                core = current,
                onBack = { showTrash = false },
                onChanged = {
                    scope.launch {
                        processor.refreshNotes()
                        trashCount = withContext(Dispatchers.IO) {
                            current.listTrashedCaptures(50u).size
                        }
                    }
                },
            )
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(EssenciaSpacing.lg),
            ) {
                dev.essencia.mobile.components.EssenciaBackHeader(
                    groupLabel = "Storage",
                    onBack = { showTrash = false },
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.xl))
                EssenciaBanner(
                    message = startupError ?: "Opening workspace…",
                    tone = if (startupError != null) {
                        EssenciaBannerTone.Error
                    } else {
                        EssenciaBannerTone.Neutral
                    },
                )
            }
        }
        return
    }

    Box(modifier = Modifier.fillMaxSize()) {
        // Content carries the side margins + IME padding (fields stay
        // above the keyboard). The floating dock overlays this box pinned
        // to the bottom on top of the content (see EssenciaBottomBar) —
        // except in Search-input mode (ADR-0016), where the dock itself
        // carries imePadding and rises with the keyboard.
        Column(
            modifier = Modifier
                .fillMaxSize()
                .imePadding()
                .padding(
                    start = EssenciaSpacing.md,
                    end = EssenciaSpacing.md,
                    top = EssenciaSpacing.md,
                ),
        ) {
        // No app/device header (ADR-0018): content starts at the top;
        // banners and recording chrome follow when active.
        processor.error?.let { msg ->
            EssenciaBanner(
                message = msg,
                tone = EssenciaBannerTone.Error,
                onDismiss = { processor.error = null },
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        } ?: processor.notice?.let { msg ->
            EssenciaBanner(
                message = msg,
                onDismiss = { processor.notice = null },
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        }

        // Hotkey voice recording chrome (ADR-0012/0017): recording is
        // scaffold-owned, so its dot + timer + Stop render on every tab
        // while active — there is no in-app capture UI to host them.
        if (processor.recording) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                // Signal Red dot: reserved for live recording (design §0.2).
                Box(
                    modifier = Modifier
                        .padding(horizontal = EssenciaSpacing.sm)
                        .size(EssenciaSpacing.sm)
                        .clip(CircleShape)
                        .background(colors.error),
                )
                Text(
                    text = dev.essencia.mobile.home.formatElapsed(
                        processor.recordingElapsedMs,
                    ),
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.body,
                    fontFamily = FontFamily.Monospace,
                    style = TextStyle(fontFeatureSettings = "tnum"),
                )
                EssenciaButton(
                    label = "Stop",
                    modifier = Modifier.padding(start = EssenciaSpacing.sm),
                    variant = EssenciaButtonVariant.Primary,
                    onClick = { processor.stopRecording() },
                )
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        }

        Box(modifier = Modifier.weight(1f)) {
        when (destination) {
            EssenciaDestination.ForYou -> {
                dev.essencia.mobile.home.ForYouScreen(
                    tasks = tasks,
                    onToggleTask = toggleTask,
                    onOpenCapture = { captureId ->
                        // May name a capture beyond the loaded
                        // Library pages; the inspector resolves it
                        // by id below (ADR-0076).
                        inspectorId = captureId
                    },
                )
            }
            EssenciaDestination.Library -> {
                dev.essencia.mobile.library.LibraryScreen(
                    notes = notes,
                    processor = processor,
                    onOpenNote = { inspectorId = it.id },
                )
            }
            EssenciaDestination.Search -> {
                // System back dismisses search first (tabs restored,
                // query cleared) instead of exiting the app (ADR-0016);
                // while the keyboard is up the IME consumes the first
                // back press itself, so this catches the next one.
                BackHandler(enabled = searchActive) { concludeSearch() }
                dev.essencia.mobile.search.SearchScreen(
                    notes = notes,
                    onOpenNote = { inspectorId = it.id },
                    query = searchQuery,
                    onSearchFts = { q ->
                        val current = handle
                        if (current == null) {
                            emptyList()
                        } else {
                            withContext(Dispatchers.IO) {
                                current.searchCaptures(q, 100u)
                            }
                        }
                    },
                )
            }
            EssenciaDestination.Settings -> {
                dev.essencia.mobile.setup.SettingsScreen(
                    core = handle,
                    deviceId = deviceId,
                    transport = transport,
                    trashCount = trashCount,
                    onSyncNow = {
                        if (needsNotifPermission) {
                            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        } else {
                            startSyncWithFirstPaired()
                        }
                    },
                    onOpenPairing = { showPairing = true },
                    onOpenTrash = { showTrash = true },
                    onDataChanged = {
                        val current = handle
                        if (current != null) {
                            scope.launch {
                                processor.refreshNotes()
                                trashCount = withContext(Dispatchers.IO) {
                                    current.listTrashedCaptures(50u).size
                                }
                            }
                        }
                    },
                    themeMode = themeMode,
                    extraDark = extraDark,
                    onThemeModeChange = onThemeModeChange,
                    onExtraDarkChange = onExtraDarkChange,
                    pageName = settingsPageName,
                    onPageChange = { settingsPageName = it },
                )
            }
        }
        // Inspector resolution (ADR-0076): loaded pages first, then
        // a by-id fetch — For You task sources and FTS search
        // results can name captures beyond the loaded pages.
        var fetchedInspectorNote by remember { mutableStateOf<CaptureFfi?>(null) }
        LaunchedEffect(inspectorId, notes, handle) {
            val id = inspectorId ?: run {
                fetchedInspectorNote = null
                return@LaunchedEffect
            }
            val loaded = notes.firstOrNull { it.id == id }
            if (loaded != null) {
                fetchedInspectorNote = loaded
            } else if (fetchedInspectorNote?.id != id) {
                val current = handle ?: return@LaunchedEffect
                fetchedInspectorNote = withContext(Dispatchers.IO) {
                    current.getCapture(id)
                }
            }
        }
        val inspectorNote = fetchedInspectorNote?.takeIf { it.id == inspectorId }
        if (inspectorNote != null) {
            dev.essencia.mobile.library.CaptureInspectorSheet(
                note = inspectorNote,
                processing = processor.processingNoteId == inspectorNote.id,
                processEnabled = transport != null &&
                    processor.processingNoteId == null,
                imageFile = inspectorNote.imageAsset?.let {
                    java.io.File(context.filesDir, "blobs/$it")
                },
                audioFile = dev.essencia.mobile.library.resolvePlayableAudio(
                    inspectorNote.audioPath,
                    inspectorNote.audioAsset,
                    java.io.File(context.filesDir, "blobs"),
                ),
                onProcess = { processor.processNote(inspectorNote) },
                onTrash = {
                    processor.trashNote(inspectorNote)
                    inspectorId = null
                },
                onClose = { inspectorId = null },
            )
        }
        }
        }
        EssenciaBottomBar(
            destination = destination,
            onSelect = { tab ->
                destination = tab
                // Leaving the Search tab concludes search (ADR-0016):
                // the dock-input mode ends and the query resets, matching
                // the previous per-visit reset when SearchScreen left
                // composition. Arriving on Search does not activate the
                // input by itself — activation is tap/drag-end driven
                // (see onActivateSearch) so drag-scrubbing through the
                // Search quarter never transforms the dock mid-gesture.
                if (tab != EssenciaDestination.Search) concludeSearch()
            },
            // Search-input mode only (ADR-0016): the dock carries
            // imePadding and rises with the keyboard; in tab mode the
            // modifier has no IME padding at all — pinned at the bottom
            // and covered while typing, unchanged from ADR-0015.
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .then(
                    if (searchActive && destination == EssenciaDestination.Search) {
                        Modifier.imePadding()
                    } else {
                        Modifier
                    },
                ),
            searchActive = searchActive && destination == EssenciaDestination.Search,
            searchQuery = searchQuery,
            onSearchQueryChange = { searchQuery = it },
            onCloseSearch = concludeSearch,
            onActivateSearch = { searchActive = true },
            searchFocusRequester = searchFocusRequester,
        )
    }
}
