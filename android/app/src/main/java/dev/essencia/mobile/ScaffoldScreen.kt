package dev.essencia.mobile

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import android.content.Intent
import androidx.core.content.ContextCompat
import dev.essencia.mobile.components.AppToasts
import dev.essencia.mobile.components.AppToastHost
import dev.essencia.mobile.components.EssenciaBackHeader
import dev.essencia.mobile.components.EssenciaBanner
import dev.essencia.mobile.components.TabSwipeContainer
import dev.essencia.mobile.components.rememberTabSwipeState
import dev.essencia.mobile.components.EssenciaBottomBar
import dev.essencia.mobile.components.EssenciaDestination
import dev.essencia.mobile.components.EssenciaBannerTone
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaSectionLabel
import dev.essencia.mobile.capture.ClipboardKind
import dev.essencia.mobile.capture.clipboardPreviewDisplay
import dev.essencia.mobile.home.DiscardedImageStore
import dev.essencia.mobile.home.ForYouScreen
import dev.essencia.mobile.home.formatElapsed
import dev.essencia.mobile.home.rememberCaptureProcessor
import dev.essencia.mobile.library.CaptureInspectorSheet
import dev.essencia.mobile.library.LibraryScreen
import dev.essencia.mobile.library.resolvePlayableAudio
import dev.essencia.mobile.localapi.LocalApiStateHolder
import dev.essencia.mobile.pairing.PairingScreen
import dev.essencia.mobile.search.SearchScreen
import dev.essencia.mobile.setup.SettingsScreen
import dev.essencia.mobile.sync.AutoSync
import dev.essencia.mobile.sync.SyncService
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import dev.essencia.mobile.trash.TrashScreen
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.essencia_core.CaptureFfi
import uniffi.essencia_core.InspectorContextFfi
import uniffi.essencia_mobile.LocalApiMutationKindFfi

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
    val scope = rememberCoroutineScope()
    val session = remember(context, scope) { WorkspaceSession(context, scope) }
    val handle = session.handle
    val transport = session.transport
    val deviceId = session.deviceId
    val secretKeyBase64 = session.secretKeyBase64
    val vaultKeyBase64 = session.vaultKeyBase64
    val endpointSecretBase64 = session.endpointSecretBase64
    val notes = session.notes
    val startupError = session.startupError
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
    val searchFocusRequester = remember { FocusRequester() }
    LaunchedEffect(searchActive && destination == EssenciaDestination.Search) {
        if (searchActive && destination == EssenciaDestination.Search) {
            try {
                searchFocusRequester.requestFocus()
            } catch (_: Exception) {
                // Field not attached yet this frame; tapping it focuses.
            }
        }
    }
    var showTrash by remember { mutableStateOf(false) }
    // Settings drill-down page (ADR-0035): hoisted here so the Trash /
    // Pairing full-screen swaps — which unmount SettingsScreen — return
    // to the detail page the user came from.
    var settingsPageName by remember { mutableStateOf<String?>(null) }
    var inspectorId by remember { mutableStateOf<String?>(null) }

    // Finger-tracking tab transition + dock commit animation state lives
    // in TabSwipeContainer.kt.
    val tabSwipe = rememberTabSwipeState(
        destination = destination,
        selectDestination = selectDestination,
    )

    LaunchedEffect(Unit) {
        session.openWorkspace()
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
                        session.startupError =
                            "No paired device yet — pair one in Settings → Sync."
                    } else {
                        startSyncForPeer(nodeId)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    session.startupError = e.message ?: "sync failed to start"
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
    val processor = rememberCaptureProcessor(
        handle = handle,
        transport = transport,
        getNotes = { session.notes },
        setNotes = { session.notes = it },
        onTrashed = {
            scope.launch { session.refreshDerived() }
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

    // Foreground LAN listener: the first resume can precede the
    // workspace open, so (re)start it once the handle exists while
    // foreground. AutoSync tears it down on the 1 -> 0 transition.
    LaunchedEffect(handle) {
        if (handle != null) {
            AutoSync.startLanListenerIfForeground(context)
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
            session.loadCollections()
        } catch (e: CancellationException) {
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
                session.loadCollections()
            } catch (e: CancellationException) {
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
        AutoSync.setInboundUpdateListener {
            if (currentHandleForSync == null) return@setInboundUpdateListener
            scope.launch {
                try {
                    processor.refreshNotes()
                    session.loadCollections()
                    session.loadTasks()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    processor.error =
                        e.message ?: "could not refresh after sync"
                }
            }
        }
        onDispose {
            AutoSync.setInboundUpdateListener(null)
        }
    }

    // Local API mutations (ADR-0106): the foreground service debounces
    // the Rust observer events into one batch per ~250ms window and
    // records one notification per distinct family. Reload exactly
    // what each family can change — Capture -> notes + tasks +
    // collections, Task -> tasks, Collection -> collections + notes
    // (smart memberships).
    LaunchedEffect(Unit) {
        LocalApiStateHolder.mutations.collect { kind ->
            try {
                when (kind) {
                    LocalApiMutationKindFfi.CAPTURE -> {
                        processor.refreshNotes()
                        session.loadTasks()
                        session.loadCollections()
                    }
                    LocalApiMutationKindFfi.TASK -> session.loadTasks()
                    LocalApiMutationKindFfi.COLLECTION -> {
                        session.loadCollections()
                        processor.refreshNotes()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                processor.error =
                    e.message ?: "could not refresh after local API write"
            }
        }
    }

    // Reload For You tasks whenever captures refresh (startup,
    // processing — which extracts tasks — resume, share intake).
    LaunchedEffect(session.notes, session.handle) {
        try {
            session.loadTasks()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            processor.error = e.message ?: "could not load tasks"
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
            PairingScreen(
                core = currentHandle,
                deviceId = currentDeviceId,
                secretKeyBase64 = currentSecret,
                vaultKeyBase64 = currentVault,
                endpointSecretBase64 = currentEndpointSecret,
                onVaultAdopted = { newVault ->
                    session.adoptVault(newVault, false, processor)
                },
                onVaultEraseAdopted = { newVault ->
                    session.adoptVault(newVault, true, processor)
                },
                onVaultMerged = { newVault ->
                    // In-place re-seal already switched the live
                    // engine (same handle); persist the vault key
                    // for next launch and refresh the QR state.
                    session.persistVaultKey(newVault)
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
            TrashScreen(
                core = current,
                onBack = { showTrash = false },
                onChanged = {
                    AutoSync.schedule(context)
                    scope.launch {
                        processor.refreshNotes()
                        session.refreshDerived()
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
                EssenciaBackHeader(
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
        val scaffoldToast = session.startupError ?: processor.error ?: processor.notice
        LaunchedEffect(scaffoldToast) {
            if (scaffoldToast != null) {
                AppToasts.show(scaffoldToast) {
                    session.startupError = null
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
                    text = formatElapsed(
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

        // Experimental LiteRT-LM failure (2026-12-19): the notice +
        // one-tap fallback back to llama.cpp (Stable) render right
        // where the failure surfaced — no trip through Settings.
        processor.engineFallbackNotice?.let { fallbackNotice ->
            EssenciaBanner(
                message = fallbackNotice,
                tone = EssenciaBannerTone.Error,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaButton(
                label = "Use llama.cpp (Stable)",
                variant = EssenciaButtonVariant.Primary,
                onClick = { processor.fallbackToStableEngine() },
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        }

        // Clipboard suggestion (ADR-0089): the foreground probe
        // found copied content on opening Essencia. Scaffold-level
        // (like the recording chrome), so it offers capture on
        // whichever tab the user lands on; Capture/Dismiss own
        // the handled-state dedup in the processor.
        // One tab's content (extracted so the finger-tracking
        // transition below can mount the outgoing and incoming
        // tabs side by side). The inspector sheet below stays
        // outside the transition entirely.
        @Composable
        fun tabContent(tab: EssenciaDestination) {
            when (tab) {
                EssenciaDestination.ForYou -> {
                    ForYouScreen(
                        tasks = session.tasks,
                        trashedCaptureIds = session.trashedCaptureIds,
                        onToggleTask = { task ->
                            session.toggleTask(task, processor)
                        },
                        onOpenCapture = { captureId ->
                            // May name a capture beyond the loaded
                            // Library pages; the inspector resolves it
                            // by id below (ADR-0076).
                            inspectorId = captureId
                        },
                    )
                }
                EssenciaDestination.Library -> {
                    LibraryScreen(
                        notes = notes,
                        processor = processor,
                        onOpenNote = { inspectorId = it.id },
                        collections = session.collections,
                        smartMembers = session.smartCollectionMembers,
                        onCreateCollection = { name ->
                            session.createCollection(name, processor)
                        },
                        onRenameCollection = { collection, name ->
                            session.renameCollection(collection, name, processor)
                        },
                        onDeleteCollection = { collection ->
                            session.deleteCollection(collection, processor)
                        },
                    )
                }
                EssenciaDestination.Search -> {
                    // System back dismisses search first (tabs restored,
                    // query cleared) instead of exiting the app (ADR-0016);
                    // while the keyboard is up the IME consumes the first
                    // back press itself, so this catches the next one.
                    BackHandler(enabled = searchActive) { concludeSearch() }
                    SearchScreen(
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
                        trashedCaptureIds = session.trashedCaptureIds,
                        taskRefreshKey = session.tasks,
                        onSearchTasks = { q ->
                            handle?.let { current ->
                                withContext(Dispatchers.IO) {
                                    current.searchTasks(q, 100u)
                                }
                            } ?: emptyList()
                        },
                        onToggleTask = { session.toggleTask(it, processor) },
                        onOpenCaptureId = { inspectorId = it },
                    )
                }
                EssenciaDestination.Settings -> {
                    SettingsScreen(
                        core = handle,
                        deviceId = deviceId,
                        transport = transport,
                        trashCount = session.trashCount,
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
                            AutoSync.schedule(context)
                            if (handle != null) {
                                scope.launch {
                                    processor.refreshNotes()
                                    session.loadCollections()
                                    session.refreshDerived()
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
                        // Experimental engine (2026-12-19): the
                        // scaffold-owned processor hosts the single
                        // LiteRT-LM driver — Settings' Test engine
                        // probe and the one-tap Stable switch both go
                        // through it (one driver, one RAM budget).
                        onProbeLiteRtEngine = { callback ->
                            processor.probeLiteRtEngine(callback)
                        },
                        onLiteRtFallbackToStable = {
                            processor.fallbackToStableEngine()
                        },
                        liteRtFallbackNotice = processor.engineFallbackNotice,
                    )
                }
            }
        }

        TabSwipeContainer(
            state = tabSwipe,
            destination = destination,
            swipeEnabled = inspectorId == null && !showPairing && !showTrash,
            modifier = Modifier.weight(1f),
            tabContent = { tab -> tabContent(tab) },
        ) {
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
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                inspectorContext = null
                processor.error = e.message ?: "could not load capture details"
            }
        }
        val inspectorNote = fetchedInspectorNote?.takeIf { it.id == inspectorId }
        if (inspectorNote != null) {
            CaptureInspectorSheet(
                note = inspectorNote,
                processing = processor.processingNoteId == inspectorNote.id,
                processEnabled = transport != null &&
                    processor.processingNoteId == null,
                imageFile = inspectorNote.imageAsset?.let {
                    File(context.filesDir, "blobs/$it")
                },
                // Non-destructive auto-discard (2026-12-18): the
                // preserved blob of a hidden screenshot, when the
                // local store still names one that exists on disk.
                discardedImageFile = DiscardedImageStore
                    .savedHash(context, inspectorNote.id)
                    ?.let { File(context.filesDir, "blobs/$it") }
                    ?.takeIf { it.isFile },
                onRestoreDiscardedImage = {
                    processor.restoreDiscardedImage(inspectorNote)
                },
                audioFile = resolvePlayableAudio(
                    inspectorNote.audioPath,
                    inspectorNote.audioAsset,
                    File(context.filesDir, "blobs"),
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
                collections = session.collections,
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
                smartCollections = session.collections.filter { it.kind == "smart" },
                smartCounts = inspectorContext?.smartCounts?.associate {
                    it.collectionId to it.count.toInt()
                } ?: emptyMap(),
                smartMembershipIds = inspectorContext?.smartCollectionIds?.toSet()
                    ?: emptySet(),
                onToggleTask = { task ->
                    session.toggleTask(task, processor) {
                        val current = session.handle
                        if (current != null) {
                            inspectorContext = withContext(Dispatchers.IO) {
                                current.inspectorContext(inspectorNote.id)
                            }
                        }
                    }
                },
                onDeleteTask = { task ->
                    session.deleteTask(task, processor) {
                        val current = session.handle
                        if (current != null) {
                            inspectorContext = withContext(Dispatchers.IO) {
                                current.inspectorContext(inspectorNote.id)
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
                                AutoSync.schedule(context)
                                inspectorContext = withContext(Dispatchers.IO) {
                                    current.inspectorContext(inspectorNote.id)
                                }
                            } catch (e: CancellationException) {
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
            onSelect = { tabSwipe.selectDestinationAnimated(it) },
            // Highlight anticipates the swipe target (2026-12-15):
            // moves at the deadzone, settles when the gesture ends.
            highlightDestination = tabSwipe.highlightDestination,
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
            AnimatedVisibility(
                visible = suggestion != null,
                enter = fadeIn() +
                    slideInVertically { it / 2 },
                exit = fadeOut() +
                    slideOutVertically { it / 2 },
            ) {
                suggestion?.let { suggestion ->
                    // Clipboard card (ADR-0089): no section label
                    // (2026-12-15); Capture & Process is the one
                    // documented unequal-pair exception — Execute
                    // yellow at 1.5 weight, Dismiss ghost smaller.
                    EssenciaCard(padding = EssenciaSpacing.md) {
                        SelectionContainer {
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
