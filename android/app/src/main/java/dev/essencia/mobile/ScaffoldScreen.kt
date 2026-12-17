package dev.essencia.mobile

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.withFrameMillis
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import android.content.Intent
import androidx.core.content.ContextCompat
import dev.essencia.mobile.components.EssenciaBanner
import dev.essencia.mobile.components.EssenciaBottomBar
import dev.essencia.mobile.components.EssenciaDestination
import dev.essencia.mobile.components.AppToastHost
import dev.essencia.mobile.components.EssenciaBannerTone
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaSectionLabel
import dev.essencia.mobile.capture.ClipboardKind
import dev.essencia.mobile.capture.clipboardPreviewDisplay
import dev.essencia.mobile.identity.DeviceIdentityStore
import dev.essencia.mobile.identity.StoredIdentity
import dev.essencia.mobile.pairing.PairingScreen
import dev.essencia.mobile.sync.SyncService
import dev.essencia.mobile.sync.SyncStateHolder
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import dev.essencia.mobile.trash.TRASH_LIST_LIMIT
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.essencia_core.CaptureFfi
import uniffi.essencia_core.CollectionFfi
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_core.InspectorContextFfi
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
internal fun EssenciaScaffoldScreen(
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
    // Shared tab-select semantics (dock tap and content swipe):
    // leaving the Search tab concludes search (ADR-0016).
    // Arriving on Search by swipe does not activate the dock
    // input — that stays tap-driven, so no keyboard surprise.
    val selectDestination: (EssenciaDestination) -> Unit = { tab ->
        destination = tab
        if (tab != EssenciaDestination.Search) concludeSearch()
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
    // Collections (ADR-0079): loaded per workspace open and after
    // create/delete/import; consumed by Library filters and the
    // inspector membership pills.
    var collections by remember { mutableStateOf<List<CollectionFfi>>(emptyList()) }
    // Derived smart-collection memberships over the whole workspace
    // (core `smart_collection_members`), keyed by collection id:
    // Library's Collections sub-tab filters smart collections by
    // these, since captures carry only manual collection_ids.
    var smartCollectionMembers by remember {
        mutableStateOf<Map<String, Set<String>>>(emptyMap())
    }
    // For You home data (ADR-0017): tasks reload whenever the
    // capture list refreshes (startup, processing, resume), so counts
    // and lists always derive from the workspace store, never hardcode.
    var tasks by remember { mutableStateOf<List<TaskFfi>>(emptyList()) }
    // Captures currently in Trash: their linked tasks are hidden
    // from For You/counts/widgets/reminders until restored
    // (desktop visible_tasks parity, ADR-0099-era fix 2026-12-15).
    var trashedCaptureIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var startupError by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    // Finger-tracking tab transition (2026-12-14 rework): during a
    // content swipe the outgoing tab follows the finger 1:1 and
    // the incoming tab slides in tied to the same offset, so the
    // user sees the switch happening instead of a post-release
    // surprise. On release past 30% of the width the transition
    // settles to completion; short of that it snaps back. Dock
    // selects commit instantly with a single-layer slide-in (see
    // commitDockSelect below). One offset variable drives both
    // finger-track layers: outgoing at x, incoming at x + dir*width.
    var dragTarget by remember { mutableStateOf<EssenciaDestination?>(null) }
    var dragPx by remember { mutableFloatStateOf(0f) }
    var settling by remember { mutableStateOf(false) }
    var transitionWidthPx by remember { mutableFloatStateOf(0f) }
    // Gutter between tabs mid-transition (see rendering below).
    val tabGapPx = with(LocalDensity.current) { 12.dp.toPx() }
    val settleAnim = remember { androidx.compose.animation.core.Animatable(0f) }
    // Rapid-switch handling (2026-12-14 perf pass, reworked same
    // day per maintainer feedback — the first cut debounced
    // selects by 110ms, which read as clunky lag):
    // - Dock selects commit IMMEDIATELY (the pill follows the
    //   finger with zero added delay) and mount ONE screen; the
    //   slide-in is a single-layer offset animation, so no second
    //   heavy tab is composed during dock switches.
    // - Selects coalesce per frame (withFrameMillis): bursts
    //   within one frame mount only the latest tab (<=16ms,
    //   imperceptible — no timed delay anywhere).
    // - Selects arriving during a finger-track settle collapse
    //   to the latest pending tab, chained via the dock commit.
    var pendingTab by remember { mutableStateOf<EssenciaDestination?>(null) }
    var dockPendingTab by remember { mutableStateOf<EssenciaDestination?>(null) }
    var dockCommitScheduled by remember { mutableStateOf(false) }
    var dockSlideActive by remember { mutableStateOf(false) }
    val dockSlideAnim = remember { androidx.compose.animation.core.Animatable(0f) }
    val commitDockSelect: (EssenciaDestination) -> Unit = { tab ->
        if (tab != destination) {
            val dir = if (tab.ordinal > destination.ordinal) 1f else -1f
            selectDestination(tab)
            dockSlideActive = true
            scope.launch {
                dockSlideAnim.snapTo(dir * (transitionWidthPx + tabGapPx))
                dockSlideAnim.animateTo(
                    0f,
                    tween(170, easing = CubicBezierEasing(0.23f, 1f, 0.32f, 1f)),
                )
                dockSlideActive = false
            }
        }
    }
    var settleTransition: (Boolean) -> Unit = {}
    settleTransition = { complete ->
        val target = dragTarget
        settling = true
        scope.launch {
            val dir =
                if (target != null && target.ordinal > destination.ordinal) {
                    1f
                } else {
                    -1f
                }
            settleAnim.snapTo(dragPx)
            val destX =
                if (complete && target != null && transitionWidthPx > 0f) {
                    // Land the incoming tab exactly at 0 despite
                    // the gutter, so the commit frame does not jump.
                    -dir * (transitionWidthPx + tabGapPx)
                } else {
                    0f
                }
            settleAnim.animateTo(
                destX,
                tween(170, easing = CubicBezierEasing(0.23f, 1f, 0.32f, 1f)),
            )
            if (complete && target != null) selectDestination(target)
            dragTarget = null
            dragPx = 0f
            settling = false
            settleAnim.snapTo(0f)
            // Chain the latest coalesced request, if any, via the
            // instant dock commit.
            val next = pendingTab
            if (complete && next != null && next != destination) {
                pendingTab = null
                commitDockSelect(next)
            }
        }
    }
    // Dock tap/scrub entry: instant commit (frame-coalesced only),
    // never a timed delay.
    val selectDestinationAnimated: (EssenciaDestination) -> Unit = { tab ->
        when {
            settling || dragTarget != null -> pendingTab = tab
            tab == destination && dockPendingTab == null -> Unit
            else -> {
                dockPendingTab = tab
                if (!dockCommitScheduled) {
                    dockCommitScheduled = true
                    scope.launch {
                        withFrameMillis { }
                        dockCommitScheduled = false
                        val target = dockPendingTab
                        dockPendingTab = null
                        if (target != null && target != destination) {
                            if (dragTarget == null && !settling) {
                                commitDockSelect(target)
                            } else {
                                pendingTab = target
                            }
                        }
                    }
                }
            }
        }
    }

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
                // Voice backfill (idempotent): recordings saved
                // before audio_asset hashing hash into blobs/ now,
                // so they can sync as blobs from this session on.
                runCatching {
                    opened.backfillAudioBlobs(
                        java.io.File(context.filesDir, "blobs").absolutePath,
                    )
                }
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
                result.core.listTrashedCaptures(TRASH_LIST_LIMIT).size
            }
        } catch (e: Exception) {
            startupError = e.message ?: "core failed to open"
        }
    }

    // Sync start (ADR-0006 slice 6): resolves the first paired device
    // with a node id and starts the foreground SyncService. On
    // Android 13+ the notification permission is requested at this
    // user-initiated moment, then sync starts either way.
    val startSyncForPeer: (String) -> Unit = { nodeId ->
        val intent = Intent(context, SyncService::class.java)
            .putExtra(SyncService.EXTRA_PEER_NODE_ID, nodeId)
        ContextCompat.startForegroundService(context, intent)
    }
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
                        startSyncForPeer(nodeId)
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
        onTrashed = {
            val current = handle
            if (current != null) {
                scope.launch {
                    trashCount = withContext(Dispatchers.IO) {
                        current.listTrashedCaptures(TRASH_LIST_LIMIT).size
                    }
                }
            }
        },
        sharedTextState = sharedTextState,
        captureModeState = captureModeState,
        pendingImageUrisState = pendingImageUrisState,
        // App-shortcut Sync now (ADR-0097): same permission-gated
        // start as Settings → Sync's Sync now button.
        onSyncRequest = {
            if (needsNotifPermission) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                startSyncWithFirstPaired()
            }
        },
    )

    suspend fun loadCollections(current: CoreHandle) {
        collections = withContext(Dispatchers.IO) {
            current.listCollections(200u)
        }
        smartCollectionMembers = withContext(Dispatchers.IO) {
            current.smartCollectionMembers()
        }.associate { it.collectionId to it.captureIds.toSet() }
    }

    // Foreground LAN listener: the first resume can precede the
    // workspace open, so (re)start it once the handle exists while
    // foreground. AutoSync tears it down on the 1 -> 0 transition.
    LaunchedEffect(handle) {
        if (handle != null) {
            dev.essencia.mobile.sync.AutoSync.startLanListenerIfForeground(context)
        }
    }

    // Workspace kind totals for the Library pills (ADR-0076): loaded
    // once per workspace open; refreshNotes keeps them current after.
    LaunchedEffect(handle) {
        val current = handle ?: return@LaunchedEffect
        try {
            processor.captureKindCounts = withContext(Dispatchers.IO) {
                current.captureKindCounts()
            }.associate { it.kind to it.count.toInt() }
            loadCollections(current)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            processor.error = e.message ?: "could not load capture counts"
        }
    }

    // Refresh collections (and derived smart memberships) whenever
    // the Library tab becomes active (2026-12-14): the workspace-open
    // load is the only other trigger besides our own create/rename/
    // delete and inbound sync, so a collection created on a peer
    // between foreground sessions could otherwise stay invisible
    // in the Collections sub-tab until restart.
    LaunchedEffect(destination) {
        val current = handle ?: return@LaunchedEffect
        if (destination == EssenciaDestination.Library) {
            try {
                loadCollections(current)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                processor.error = e.message ?: "could not load collections"
            }
        }
    }

    // Inbound auto-sync refresh: when a silent AutoSync session
    // applies Desktop writes (applied/blobs > 0, dispatched on the
    // main thread by AutoSync), reload captures, tasks, collections
    // and the trash count so the UI updates without a manual restart.
    // The listener reads the latest handle via rememberUpdatedState
    // and is unregistered on dispose.
    val currentHandleForSync by rememberUpdatedState(handle)
    DisposableEffect(Unit) {
        dev.essencia.mobile.sync.AutoSync.setInboundUpdateListener {
            val current = currentHandleForSync
                ?: return@setInboundUpdateListener
            scope.launch {
                try {
                    processor.refreshNotes()
                    loadCollections(current)
                    tasks = withContext(Dispatchers.IO) {
                        current.listTasks(100u)
                    }
                    trashCount = withContext(Dispatchers.IO) {
                        current.listTrashedCaptures(TRASH_LIST_LIMIT).size
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    processor.error =
                        e.message ?: "could not refresh after sync"
                }
            }
        }
        onDispose {
            dev.essencia.mobile.sync.AutoSync.setInboundUpdateListener(null)
        }
    }

    // Reload For You tasks whenever captures refresh (startup,
    // processing — which extracts tasks — resume, share intake).
    LaunchedEffect(notes, handle) {
        val current = handle ?: return@LaunchedEffect
        try {
            val loaded = withContext(Dispatchers.IO) {
                val loadedTasks = current.listTasks(100u)
                val hidden = current.listTrashedCaptures(TRASH_LIST_LIMIT).map { it.id }.toSet()
                loadedTasks to hidden
            }
            tasks = loaded.first
            trashedCaptureIds = loaded.second
            // Keep the homescreen next-task widget current whenever
            // the task list reloads (ADR-0097; no-op when unplaced).
            dev.essencia.mobile.widget.NextTaskWidgetRefresher.refresh(context)
            // Same reload re-arms the due-task reminder chain
            // (ADR-0099; no-op when reminders are opted out).
            dev.essencia.mobile.home.TaskReminderScheduler.rescheduleAsync(context)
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
                dev.essencia.mobile.sync.AutoSync.schedule(context)
                dev.essencia.mobile.widget.NextTaskWidgetRefresher.refresh(context)
                dev.essencia.mobile.home.TaskReminderScheduler.rescheduleAsync(context)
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
        val currentTransport = transport
        if (
            currentHandle != null && currentSecret != null && currentVault != null &&
            currentEndpointSecret != null && currentDeviceId != null
        ) {
            // Shared vault-adoption reopen (ADR-0090): plain adopt
            // keeps the DB file (empty phone); erase closes the
            // handle first, deletes DB+WAL, then reopens fresh
            // under the peer vault.
            val adoptVault: (String, Boolean) -> Unit = { newVault, wipe ->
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
                            if (wipe) {
                                currentHandle.close()
                                listOf(dbPath, "$dbPath-wal", "$dbPath-shm").forEach { path ->
                                    java.io.File(path).delete()
                                }
                            }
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
                            runCatching {
                                newCore.backfillAudioBlobs(
                                    java.io.File(context.filesDir, "blobs").absolutePath,
                                )
                            }
                            if (!wipe) currentHandle.close()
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
            }
            PairingScreen(
                core = currentHandle,
                deviceId = currentDeviceId,
                secretKeyBase64 = currentSecret,
                vaultKeyBase64 = currentVault,
                endpointSecretBase64 = currentEndpointSecret,
                onVaultAdopted = { newVault -> adoptVault(newVault, false) },
                onVaultEraseAdopted = { newVault -> adoptVault(newVault, true) },
                onVaultMerged = { newVault ->
                    // In-place re-seal already switched the live
                    // engine (same handle); persist the vault key
                    // for next launch and refresh the QR state.
                    vaultKeyBase64 = newVault
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            val store = DeviceIdentityStore(context)
                            val current = store.load() ?: return@withContext
                            store.save(current.copy(vaultKeyBase64 = newVault))
                        }
                    }
                },
                // Live mutual pairing: the screen sends the
                // vault-authenticated pair request after QR confirm
                // and calls onSyncNow with the peer node id the
                // moment the peer accepts.
                transport = currentTransport,
                onSyncNow = { nodeId -> startSyncForPeer(nodeId) },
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
                    dev.essencia.mobile.sync.AutoSync.schedule(context)
                    scope.launch {
                        processor.refreshNotes()
                        trashCount = withContext(Dispatchers.IO) {
                            current.listTrashedCaptures(TRASH_LIST_LIMIT).size
                        }
                    }
                },
            )
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(
                        start = EssenciaSpacing.md,
                        end = EssenciaSpacing.md,
                        top = EssenciaSpacing.md,
                    ),
            ) {
                dev.essencia.mobile.components.EssenciaBackHeader(
                    groupLabel = "Storage",
                    onBack = { showTrash = false },
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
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
                // No top padding (maintainer, 2026-12-14): content
                // hugs the status-bar inset — the old md top gap
                // made the Library/For You pill bar read thick.
                .padding(
                    start = EssenciaSpacing.md,
                    end = EssenciaSpacing.md,
                ),
        ) {
        // No app/device header (ADR-0018): content starts at the top;
        // banners and recording chrome follow when active.
        // Scaffold errors/notices float as the global toast
        // (2026-12-15, ADR-0068 semantics preserved): pinned until
        // dismissed, Dismiss clears the underlying state. Error
        // keeps precedence over notice, as the inline banner did.
        val scaffoldToast = processor.error ?: processor.notice
        LaunchedEffect(scaffoldToast) {
            if (scaffoldToast != null) {
                dev.essencia.mobile.components.AppToasts.show(scaffoldToast) {
                    processor.error = null
                    processor.notice = null
                }
            }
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

        // Clipboard suggestion (ADR-0089): the foreground probe
        // found copied content on opening Essencia. Scaffold-level
        // (like the recording chrome), so it offers capture on
        // whichever tab the user lands on; Capture/Dismiss own
        // the handled-state dedup in the processor.
        Box(
            modifier = Modifier
                .weight(1f)
                // Swipe left/right on the content switches tabs in
                // that direction, tracking the finger (2026-12-14):
                // the dock's own drag-scrub is untouched (this wraps
                // the content slot only), horizontal child scrollers
                // (pill rows) keep priority in the main pass, and
                // the gesture is disabled while a sheet/full-screen
                // swap or a settle owns the surface.
                .pointerInput(
                    destination,
                    inspectorId,
                    showPairing,
                    showTrash,
                    settling,
                ) {
                    if (inspectorId != null || showPairing || showTrash ||
                        settling
                    ) {
                        return@pointerInput
                    }
                    var accumulated = 0f
                    // Incoming tab mounts at 27dp of drag (was 40dp;
                    // sensitivity +50% per maintainer 2026-12-15 —
                    // the 40dp deadzone read as effortful. Earlier
                    // mounts paid a second full screen composition
                    // for drags that snap back; accepted.)
                    val deadzonePx = 27.dp.toPx()
                    detectHorizontalDragGestures(
                        onHorizontalDrag = { _, dragAmount ->
                            accumulated += dragAmount
                            val tabs = EssenciaDestination.entries
                            val index = tabs.indexOf(destination)
                            val towardNext =
                                accumulated < 0f && index < tabs.lastIndex
                            val towardPrev =
                                accumulated > 0f && index > 0
                            val candidate =
                                when {
                                    accumulated < -deadzonePx && towardNext ->
                                        tabs[index + 1]
                                    accumulated > deadzonePx && towardPrev ->
                                        tabs[index - 1]
                                    else -> dragTarget
                                }
                            dragTarget = candidate
                            // Full follow whenever a tab exists in
                            // the drag direction (no jump when the
                            // candidate mounts at the deadzone);
                            // resisted only at the ends, so the
                            // snap-back reads as elasticity.
                            dragPx =
                                if (towardNext || towardPrev ||
                                    candidate != null
                                ) {
                                    accumulated
                                } else {
                                    accumulated * 0.35f
                                }
                        },
                        onDragEnd = {
                            val width = transitionWidthPx
                            // Commit at 20% of width (was 30%):
                            // sensitivity +50% (maintainer
                            // 2026-12-15) — shorter drags complete
                            // instead of snapping back.
                            val complete =
                                dragTarget != null && width > 0f &&
                                    kotlin.math.abs(dragPx) > width * 0.20f
                            if (dragTarget != null || dragPx != 0f) {
                                settleTransition(complete)
                            }
                            accumulated = 0f
                        },
                        onDragCancel = {
                            settleTransition(false)
                            accumulated = 0f
                        },
                    )
                },
        ) {
        // One tab's content (extracted so the finger-tracking
        // transition below can mount the outgoing and incoming
        // tabs side by side). The inspector sheet below stays
        // outside the transition entirely.
        @Composable
        fun tabContent(tab: EssenciaDestination) {
            when (tab) {
                EssenciaDestination.ForYou -> {
                    dev.essencia.mobile.home.ForYouScreen(
                        tasks = tasks,
                        trashedCaptureIds = trashedCaptureIds,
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
                        collections = collections,
                        smartMembers = smartCollectionMembers,
                        onCreateCollection = { name ->
                            val current = handle
                            if (current != null) {
                                scope.launch {
                                    try {
                                        withContext(Dispatchers.IO) {
                                            current.saveCollection(
                                                CollectionFfi(
                                                    id = "",
                                                    sourceId = "local",
                                                    name = name,
                                                    kind = "manual",
                                                    rule = null,
                                                    hlc = "",
                                                    originDevice = "",
                                                    deleted = false,
                                                ),
                                            )
                                        }
                                        loadCollections(current)
                                        dev.essencia.mobile.sync.AutoSync.schedule(context)
                                        processor.notice = "Collection created."
                                    } catch (e: kotlinx.coroutines.CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        processor.error =
                                            e.message ?: "could not create collection"
                                    }
                                }
                            }
                        },
                        onRenameCollection = { collection, name ->
                            val current = handle
                            if (current != null) {
                                scope.launch {
                                    try {
                                        withContext(Dispatchers.IO) {
                                            current.renameCollection(collection.id, name)
                                        }
                                        loadCollections(current)
                                        dev.essencia.mobile.sync.AutoSync.schedule(context)
                                        processor.notice = "Collection renamed."
                                    } catch (e: kotlinx.coroutines.CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        processor.error =
                                            e.message ?: "could not rename collection"
                                    }
                                }
                            }
                        },
                        onDeleteCollection = { collection ->
                            val current = handle
                            if (current != null) {
                                scope.launch {
                                    try {
                                        withContext(Dispatchers.IO) {
                                            current.deleteCollection(collection.id)
                                        }
                                        loadCollections(current)
                                        processor.refreshNotes()
                                        dev.essencia.mobile.sync.AutoSync.schedule(context)
                                        processor.notice = "Collection deleted."
                                    } catch (e: kotlinx.coroutines.CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        processor.error =
                                            e.message ?: "could not delete collection"
                                    }
                                }
                            }
                        },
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
                            dev.essencia.mobile.sync.AutoSync.schedule(context)
                            val current = handle
                            if (current != null) {
                                scope.launch {
                                    processor.refreshNotes()
                                    loadCollections(current)
                                    trashCount = withContext(Dispatchers.IO) {
                                        current.listTrashedCaptures(TRASH_LIST_LIMIT).size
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
                        onClipboardSuggestChange = { enabled ->
                            if (enabled) {
                                processor.probeClipboard()
                            } else {
                                processor.clearClipboardSuggestion()
                            }
                        },
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .onSizeChanged { size ->
                    transitionWidthPx = size.width.toFloat()
                },
        ) {
            val incomingTab = dragTarget
            if (incomingTab != null) {
                val dir =
                    if (incomingTab.ordinal > destination.ordinal) 1f else -1f
                // Small gutter between the two tabs mid-transition
                // (maintainer feedback, 2026-12-14): edge-to-edge
                // reads as one glued strip; tabGapPx of canvas
                // shows between the outgoing and incoming edges.
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .offset {
                            val x =
                                if (settling) settleAnim.value else dragPx
                            IntOffset(
                                (x + dir * (transitionWidthPx + tabGapPx))
                                    .roundToInt(),
                                0,
                            )
                        },
                ) {
                    tabContent(incomingTab)
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .offset {
                        val x = when {
                            settling -> settleAnim.value
                            dragTarget != null -> dragPx
                            dockSlideActive -> dockSlideAnim.value
                            else -> dragPx
                        }
                        IntOffset(x.roundToInt(), 0)
                    },
            ) {
                tabContent(destination)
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
        // Inspector parity context (ADR-0086): linked tasks and
        // derived smart-collection state,
        // resolved over the whole workspace in the core.
        var inspectorContext by remember { mutableStateOf<InspectorContextFfi?>(null) }
        LaunchedEffect(inspectorId, handle) {
            val id = inspectorId
            val current = handle
            if (id == null || current == null) {
                inspectorContext = null
                return@LaunchedEffect
            }
            try {
                inspectorContext = withContext(Dispatchers.IO) {
                    current.inspectorContext(id)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                inspectorContext = null
                processor.error = e.message ?: "could not load capture details"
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
                onRestore = {
                    processor.restoreNote(inspectorNote)
                    inspectorId = null
                },
                onDeleteForever = {
                    processor.deleteCaptureForever(inspectorNote)
                    inspectorId = null
                },
                onClose = { inspectorId = null },
                shareMarkdown = {
                    handle?.let { current ->
                        runCatching {
                            current.renderCaptureMarkdown(inspectorNote.id)
                        }.getOrNull()
                    }
                },
                collections = collections,
                onToggleCollection = { collection, member ->
                    val ids = inspectorNote.collectionIds.toMutableList()
                    if (member) {
                        ids.remove(collection.id)
                    } else {
                        ids.add(collection.id)
                    }
                    processor.setCaptureCollections(inspectorNote, ids)
                },
                tasks = inspectorContext?.tasks ?: emptyList(),
                smartCollections = collections.filter { it.kind == "smart" },
                smartCounts = inspectorContext?.smartCounts?.associate {
                    it.collectionId to it.count.toInt()
                } ?: emptyMap(),
                smartMembershipIds = inspectorContext?.smartCollectionIds?.toSet()
                    ?: emptySet(),
                onToggleTask = { task ->
                    val current = handle
                    if (current != null) {
                        scope.launch {
                            try {
                                val updated = withContext(Dispatchers.IO) {
                                    current.setTaskStatus(
                                        task.id,
                                        if (task.status == "completed") {
                                            "upcoming"
                                        } else {
                                            "completed"
                                        },
                                    )
                                }
                                tasks = tasks.map {
                                    if (it.id == updated.id) updated else it
                                }
                                inspectorContext = withContext(Dispatchers.IO) {
                                    current.inspectorContext(inspectorNote.id)
                                }
                                dev.essencia.mobile.sync.AutoSync.schedule(context)
                                dev.essencia.mobile.widget.NextTaskWidgetRefresher.refresh(context)
                                dev.essencia.mobile.home.TaskReminderScheduler.rescheduleAsync(context)
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                processor.error = e.message ?: "could not update task"
                            }
                        }
                    }
                },
                onDeleteTask = { task ->
                    val current = handle
                    if (current != null) {
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    current.deleteTask(task.id)
                                }
                                tasks = tasks.filter { it.id != task.id }
                                inspectorContext = withContext(Dispatchers.IO) {
                                    current.inspectorContext(inspectorNote.id)
                                }
                                processor.refreshNotes()
                                dev.essencia.mobile.sync.AutoSync.schedule(context)
                                dev.essencia.mobile.widget.NextTaskWidgetRefresher.refresh(context)
                                dev.essencia.mobile.home.TaskReminderScheduler.rescheduleAsync(context)
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                processor.error = e.message ?: "could not delete task"
                            }
                        }
                    }
                },
                onOpenCapture = { inspectorId = it },
                onSaveEdit = { title, body ->
                    val current = handle
                    if (current != null) {
                        scope.launch {
                            try {
                                val updated = withContext(Dispatchers.IO) {
                                    current.setCaptureText(
                                        inspectorNote.id,
                                        title,
                                        body,
                                    )
                                }
                                fetchedInspectorNote = updated
                                processor.refreshNotes()
                                dev.essencia.mobile.sync.AutoSync.schedule(context)
                                inspectorContext = withContext(Dispatchers.IO) {
                                    current.inspectorContext(inspectorNote.id)
                                }
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                processor.error = e.message ?: "could not save capture"
                            }
                        }
                    }
                },
                onTagClick = { tag ->
                    inspectorId = null
                    searchQuery = tag
                    destination = EssenciaDestination.Search
                    searchActive = true
                },
            )
        }
        }
        }
        EssenciaBottomBar(
            destination = destination,
            onSelect = selectDestinationAnimated,
            // Highlight anticipates the swipe target (2026-12-15):
            // moves at the deadzone, settles when the gesture ends.
            highlightDestination = dragTarget ?: destination,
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
        // Floating bottom overlay (2026-12-15): clipboard card +
        // global toast stacked just above the dock — every banner/
        // toast in the app floats here, never inline in content.
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(
                    start = EssenciaSpacing.md,
                    end = EssenciaSpacing.md,
                    bottom = EssenciaSpacing.xxxl + EssenciaSpacing.md,
                ),
            verticalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
        ) {
            val suggestion = processor.clipboardSuggestion
            androidx.compose.animation.AnimatedVisibility(
                visible = suggestion != null,
                enter = androidx.compose.animation.fadeIn() +
                    androidx.compose.animation.slideInVertically { it / 2 },
                exit = androidx.compose.animation.fadeOut() +
                    androidx.compose.animation.slideOutVertically { it / 2 },
            ) {
                suggestion?.let { suggestion ->
                    // Clipboard card (ADR-0089): no section label
                    // (2026-12-15); Capture & Process is the one
                    // documented unequal-pair exception — Execute
                    // yellow at 1.5 weight, Dismiss ghost smaller.
                    EssenciaCard(padding = EssenciaSpacing.md) {
                        androidx.compose.foundation.text.selection.SelectionContainer {
                            Text(
                                text = when (suggestion.kind) {
                                    ClipboardKind.TEXT ->
                                        clipboardPreviewDisplay(suggestion.text.orEmpty())
                                    ClipboardKind.IMAGE -> "Copied image"
                                },
                                color = colors.textPrimary,
                                fontSize = EssenciaTypeSizes.small,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
                        ) {
                            EssenciaButton(
                                label = "Capture & Process",
                                modifier = Modifier.weight(1.5f),
                                variant = EssenciaButtonVariant.Execute,
                                onClick = { processor.captureClipboardSuggestion() },
                            )
                            EssenciaButton(
                                label = "Dismiss",
                                modifier = Modifier.weight(1f),
                                variant = EssenciaButtonVariant.Ghost,
                                onClick = { processor.dismissClipboardSuggestion() },
                            )
                        }
                    }
                }
            }
            AppToastHost()
        }
    }
}
