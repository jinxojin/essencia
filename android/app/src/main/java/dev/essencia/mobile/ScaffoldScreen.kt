package dev.essencia.mobile

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import android.content.Intent
import androidx.core.content.ContextCompat
import dev.essencia.mobile.capture.MeetingRecorderController
import dev.essencia.mobile.capture.MeetingRecorderService
import dev.essencia.mobile.capture.TapeRecorderSheet
import dev.essencia.mobile.capture.SherpaOnnxSpeakerDiarizer
import dev.essencia.mobile.capture.StreamingWavWriter
import dev.essencia.mobile.components.AdwButton
import dev.essencia.mobile.components.AdwHeaderBar
import dev.essencia.mobile.components.AppToasts
import dev.essencia.mobile.components.EssenciaBanner
import dev.essencia.mobile.components.TabSwipeContainer
import dev.essencia.mobile.components.rememberTabSwipeState
import dev.essencia.mobile.components.EssenciaBottomBar
import dev.essencia.mobile.components.EssenciaDestination
import dev.essencia.mobile.components.SearchModeSwitcher
import dev.essencia.mobile.components.EssenciaBannerTone
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaMotion
import dev.essencia.mobile.home.DiscardedImageStore
import dev.essencia.mobile.home.ForYouScreen
import dev.essencia.mobile.home.ProcessEngineAvailability
import dev.essencia.mobile.home.rememberCaptureProcessor
import dev.essencia.mobile.library.CaptureInspectorSheet
import dev.essencia.mobile.library.LibraryScreen
import dev.essencia.mobile.library.resolvePlayableAudio
import dev.essencia.mobile.library.taskWithClearedDue
import dev.essencia.mobile.library.taskWithManualDue
import dev.essencia.mobile.localapi.LocalApiService
import dev.essencia.mobile.localapi.LocalApiStateHolder
import dev.essencia.mobile.models.ModelCatalog
import dev.essencia.mobile.models.ModelImport
import dev.essencia.mobile.models.ModelsController
import dev.essencia.mobile.onboarding.OnboardingScreen
import dev.essencia.mobile.onboarding.OnboardingStep
import dev.essencia.mobile.onboarding.OnboardingStore
import dev.essencia.mobile.onboarding.shouldShowOnboarding
import dev.essencia.mobile.onboarding.shouldStopUnusedMcpOnExit
import dev.essencia.mobile.pairing.PairingScreen
import dev.essencia.mobile.search.AskIndexerHolder
import dev.essencia.mobile.search.AskVaultController
import dev.essencia.mobile.search.AskVaultPhase
import dev.essencia.mobile.search.AskVaultView
import dev.essencia.mobile.search.CoreAskVaultBackend
import dev.essencia.mobile.search.CoreEmbeddingBackend
import dev.essencia.mobile.search.EmbeddingIndexer
import dev.essencia.mobile.search.SearchScreen
import dev.essencia.mobile.settings.AppIconManager
import dev.essencia.mobile.settings.SettingsScreen
import dev.essencia.mobile.settings.SettingsPage
import dev.essencia.mobile.settings.VaultKeyActions
import dev.essencia.mobile.sync.AutoSync
import dev.essencia.mobile.sync.SyncService
import dev.essencia.mobile.theme.EssenciaIconPack
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.ThemeMode
import dev.essencia.mobile.trash.TrashScreen
import uniffi.essencia_mobile.hasTemporalHint
import uniffi.essencia_mobile.unloadEmbeddingEngine
import java.io.File
import java.time.LocalDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * First-run workspace screen: loads the Keystore-wrapped device
 * identity + vault key + endpoint secret (creating them on first
 * launch), opens the on-disk workspace DB in `essencia-core`, lists/
 * saves notes, and can start a foreground sync session with the first
 * paired device.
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
    /** Meeting autostart (ADR-0111 fast entry): the scaffold consumes it
      *  once the workspace is open, so a gesture/tile/widget tap starts
      *  the session and never re-arms on rotation. */
    meetingAutostartState: MutableState<Boolean>,
    /** Meeting seed WAV path (ADR-0111 fast entry, Android 14+ safe):
      *  consumed once with [meetingAutostartState] and handed to the
      *  meeting sheet, which seeds the service from the foreground. */
    meetingSeedWavState: MutableState<String?>,
    /** Cold-launch capture payload flag (ADR-0108 phase 4), computed once
      *  by EssenciaActivity from the launch intent — the onboarding gate must
      *  never be fooled by the scaffold's later consumption of the
      *  payload states above. */
    launchCapturePayload: Boolean,
    themeMode: ThemeMode,
    extraDark: Boolean,
    onThemeModeChange: (ThemeMode) -> Unit,
    onExtraDarkChange: (Boolean) -> Unit,
    iconPack: EssenciaIconPack,
    onIconPackChange: (EssenciaIconPack) -> Unit,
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
    // shown; it activates on tap/drag-end onto Search and collapses on
    // the dock back arrow / system Back, never merely on query submit.
    var searchQuery by remember { mutableStateOf("") }
    var searchActive by remember { mutableStateOf(false) }
    // Ask Vault dock mode (ADR-0109 §5, phase 5): while true the Search
    // tab renders the grounded Q&A view and the dock holds the Ask
    // field. The floating SearchModeSwitcher owns the mode. Leaving the
    // Search tab preserves the mode only while Ask Vault inference is
    // hot (askModeAfterLeavingSearch, 2026-12-24 handout); the tag click
    // and the Local Models CTA reset it explicitly.
    var askMode by remember { mutableStateOf(false) }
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
    // First-install onboarding (ADR-0108 phase 4): the gate is decided
    // once, right after the workspace opens. Step/revisit live here (not
    // inside the surface) so the Step 3 pairing swap — which unmounts
    // onboarding — lands back on the same step.
    var showOnboarding by remember { mutableStateOf(false) }
    var onboardingRevisit by remember { mutableStateOf(false) }
    var onboardingStep by remember { mutableStateOf(OnboardingStep.MODEL) }
    var onboardingGateDecided by remember { mutableStateOf(false) }
    val mcpStartedInOnboarding = remember { mutableStateOf(false) }
    // Settings drill-down page (ADR-0035): hoisted here so the Trash /
    // Pairing full-screen swaps — which unmount SettingsScreen — return
    // to the detail page the user came from.
    var settingsPageName by remember { mutableStateOf<String?>(null) }
    // Launcher icon (2026-12-24 handout): one-shot alias-state read,
    // then live local state; taps apply through AppIconManager.
    var appIcon by remember {
        mutableStateOf(AppIconManager.currentAppIcon(context))
    }
    var inspectorId by remember { mutableStateOf<String?>(null) }
    // ADR-0113: a pending Ask-citation tape seek — set when a source pill
    // tap opens the inspector, consumed once by the sheet's first audio
    // load so a later open never re-seeks.
    var pendingInspectorSeekMs by remember { mutableStateOf<Long?>(null) }

    LaunchedEffect(Unit) {
        session.openWorkspace()
    }

    // Sync start (ADR-0006 slice 6): verifies at least one paired device
    // exists and starts the foreground SyncService without pinning a
    // single peer so every paired device is attempted in turn. On
    // Android 13+ the notification permission is requested at this
    // user-initiated moment, then sync starts either way.
    val startSyncForPeer: (String) -> Unit = { nodeId ->
        val intent = Intent(context, SyncService::class.java)
            .putExtra(SyncService.EXTRA_PEER_NODE_ID, nodeId)
        ContextCompat.startForegroundService(context, intent)
    }
    val startSyncWithPairedPeers: () -> Unit = {
        val current = handle
        if (current != null) {
            scope.launch {
                try {
                    val hasPairedPeer = withContext(Dispatchers.IO) {
                        current.pairedDevices().any { !it.nodeId.isNullOrBlank() }
                    }
                    if (!hasPairedPeer) {
                        session.startupError =
                            "No paired device yet. Pair one in Settings → Sync."
                    } else {
                        val intent = Intent(context, SyncService::class.java)
                        ContextCompat.startForegroundService(context, intent)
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
        startSyncWithPairedPeers()
    }
    val needsNotifPermission = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) != PackageManager.PERMISSION_GRANTED

    // Meeting mode (ADR-0111 Phase 1 Slice B): the recording sheet's
    // visibility (declared before the processor so its
    // onMeetingRequest lambda can capture it) + the orphaned-draft
    // recovery scan below.
    var showMeetingSheet by remember { mutableStateOf(false) }
    // One-shot autostart flag for the sheet (ADR-0111 fast entry): set
    // when a gesture/tile/widget asked for a fresh session, cleared once
    // the sheet consumes it so a reopen never starts a second session.
    var meetingAutoStart by remember { mutableStateOf(false) }
    // One-shot seed WAV path for that autostart (ADR-0111 fast entry,
    // Android 14+ safe): the composer hands its recorded take to the
    // launched activity, and the sheet seeds the service from it once
    // the mic grant exists. Cleared with the autostart flag; a live
    // session deletes it instead (nothing left to seed).
    var meetingAutoStartSeed by remember { mutableStateOf<String?>(null) }
    var orphanDrafts by remember { mutableStateOf<List<File>>(emptyList()) }

    // Scaffold-owned processing (ADR-0010/0011): survives tab switches.
    val processor = rememberCaptureProcessor(
        handle = handle,
        transport = transport,
        getNotes = { session.notes },
        setNotes = { session.notes = it },
        onTrashed = {
            scope.launch {
                session.refreshDerived()
                // Trash/restore changes live membership, so the
                // Collections row counts move with it.
                session.loadCollectionCounts()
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
                startSyncWithPairedPeers()
            }
        },
        // Meeting entry (ADR-0111 Phase 1 Slice B): the recording
        // notification's content intent reopens the scaffold sheet.
        // Any overlay the user left open closes first (2026-12-30
        // routing handout): pairing, trash, onboarding, and the
        // inspector would otherwise stack on top of the sheet.
        onMeetingRequest = {
            showPairing = false
            showTrash = false
            showOnboarding = false
            pendingInspectorSeekMs = null
            inspectorId = null
            showMeetingSheet = true
        },
        // Local API notification deep-link (2026-12-28 handout): the
        // ongoing LocalApiService notification opens Settings > Local
        // API (MCP & local HTTP) instead of the default tab.
        onLocalApiRequest = {
            destination = EssenciaDestination.Settings
            settingsPageName = SettingsPage.LocalApi.name
        },
    )

    // Scaffold data plumbing (Pass 3): the Local API mutation reloads,
    // the AutoSync inbound refresh, and the inspector resolution/edit
    // handlers live in InspectorState; the scaffold keeps the effect
    // hooks and the UI composition.
    val inspectorState = remember(session, processor) {
        InspectorState(scope, context, session, processor)
    }

    // Meeting autostart (ADR-0111 fast entry): a gesture, tile, or widget
    // tap asks for a fresh session. Consume the flag once the workspace
    // is open, and never while a session already runs — the sheet then
    // just reopens onto the live recording. Before the workspace opens
    // the request stays armed, so the first open still honours it. The
    // seed WAV path rides along (ADR-0111 fast entry, Android 14+ safe):
    // the sheet seeds the service from it in the foreground.
    LaunchedEffect(handle, meetingAutostartState.value) {
        if (!meetingAutostartState.value) return@LaunchedEffect
        if (handle == null) return@LaunchedEffect
        meetingAutostartState.value = false
        val seedPath = meetingSeedWavState.value
        meetingSeedWavState.value = null
        if (MeetingRecorderService.isSessionActive()) {
            // The live session owns the mic: the handed seed is
            // orphaned, so delete it (the sheet reopens onto the
            // live recording).
            if (!seedPath.isNullOrBlank()) {
                withContext(Dispatchers.IO) {
                    runCatching { File(seedPath).delete() }
                }
            }
        } else {
            meetingAutoStart = true
            meetingAutoStartSeed = seedPath
        }
        showMeetingSheet = true
    }

    // Orphaned meeting draft recovery (ADR-0111 Phase 1 Slice B): a
    // killed recording process leaves drafts under filesDir/
    // meeting_drafts; the scan runs once per workspace open (IO hop,
    // live session excluded by the service) and the floating banner
    // offers Save (header repair + sidecar markers) or Discard.
    LaunchedEffect(handle) {
        orphanDrafts = if (handle != null) {
            withContext(Dispatchers.IO) {
                StreamingWavWriter.findOrphanedDrafts(
                    StreamingWavWriter.draftsDir(context.filesDir),
                    MeetingRecorderService.activeSessionId(),
                )
            }
        } else {
            emptyList()
        }
    }

    // Vault-key recovery/rotation (ADR-0110 §6.3): scaffold-owned
    // operations shared by Settings > Sync and the onboarding restore
    // entry. The lambdas read live session state at call time, so a
    // rotation/restore never freezes a stale key or handle.
    val vaultKeyActions = remember(session) {
        VaultKeyActions(
            vaultKeyBase64 = { session.vaultKeyBase64 },
            adoptVault = { newVault, wipe ->
                session.adoptVault(newVault, wipe, processor)
            },
            // Suspending persist: the rotate and merge flows await the
            // identity write so a failed write rolls the re-seal back.
            persistVaultKey = { newVault -> session.persistVaultKeySync(newVault) },
        )
    }

    // Scaffold-owned Local Models controller (ADR-0108 phase 2): lives
    // as long as the scaffold, so in-flight downloads survive tab /
    // settings-page / onboarding swaps instead of dying with the page's
    // composition. The transport getter follows the workspace's null ->
    // opened transition at bench time; a model config change unloads
    // the resident engine before the next capture.
    val modelsTransport by rememberUpdatedState(transport)
    val modelsHandle by rememberUpdatedState(handle)
    // Ask Vault session (ADR-0109 §5, phase 5): scaffold-owned ephemeral
    // controller over the grounded search + generation backend below.
    // The backend retrieves through [EmbeddingIndexer] while the
    // indexer's busy gate reads this controller — the construction cycle
    // is broken by the single-slot holder: both are wired in this frame
    // and retrieval only ever runs on a user action. Declared before the
    // models controller so the embedding-delete hook below can reach it.
    val askIndexerHolder = remember { AskIndexerHolder() }
    val modelsController = remember(context, scope, processor) {
        ModelsController(
            context = context,
            scope = scope,
            transport = { modelsTransport },
            core = { modelsHandle },
            onActiveConfigChange = { processor.unloadEngine() },
            // Invariant: a deleted embedding model must not keep
            // serving cached query vectors — clear the indexer's LRU
            // when the delete lands (ADR-0109 §3). A semantic switch
            // or delete also stops the in-flight backfill burst: the
            // old model's vectors must never keep landing after the
            // switch (2026-12-24 audit).
            onEmbeddingDeleted = {
                askIndexerHolder.indexer?.let { indexer ->
                    indexer.queryCache.clear()
                    indexer.cancelBackfill()
                }
            },
        )
    }

    val askHandle by rememberUpdatedState(handle)
    val askBackend = remember(context, processor) {
        CoreAskVaultBackend(
            context = context,
            getHandle = { askHandle },
            processor = processor,
            indexer = { askIndexerHolder.indexer },
            getTrashedCaptureIds = { session.trashedCaptureIds },
        )
    }
    val askVaultController = remember(scope, askBackend) {
        AskVaultController(
            scope = scope,
            backend = askBackend,
            // FFI-backed temporal detector: the Rust word-boundary
            // mirror (pure on every build), not the Kotlin fallback.
            temporalHint = { question -> hasTemporalHint(question) },
        )
    }
    // Search-mode handlers live here (2026-12-24 handout), below the
    // controller they read: the live Generating phase decides whether
    // leaving the Search tab preserves the mode.
    val isAskHot: () -> Boolean = {
        askVaultController.state.value.phase == AskVaultPhase.Generating
    }
    // Collapse the typing dock without touching the mode: the back
    // arrow / system Back hide the keyboard and keep the user in the
    // current mode, so a streaming or completed answer stays readable.
    // The switcher and the second BackHandler switch modes.
    val closeSearchDock: () -> Unit = {
        searchActive = false
        searchQuery = ""
    }
    // Shared tab-select semantics (dock tap and content swipe): leaving
    // the Search tab collapses the dock and preserves the mode only
    // while Ask Vault inference is hot. The check fires only on the
    // Search -> other-tab hop, so browsing other tabs never wipes a
    // preserved mode. Arriving on Search by swipe does not activate
    // the dock input — that stays tap-driven, no keyboard surprise.
    val selectDestination: (EssenciaDestination) -> Unit = { tab ->
        val leavingSearch =
            destination == EssenciaDestination.Search && tab != EssenciaDestination.Search
        destination = tab
        if (leavingSearch) {
            closeSearchDock()
            askMode = askModeAfterLeavingSearch(
                currentAskMode = askMode,
                askGenerating = isAskHot(),
            )
        }
    }
    // Finger-tracking tab transition + dock commit animation state lives
    // in TabSwipeContainer.kt.
    val tabSwipe = rememberTabSwipeState(
        destination = destination,
        selectDestination = selectDestination,
    )
    // Narrow streaming isolation (2026-12-23 smoothness handout): the
    // dock and the inspector need only the Generating flag, so the
    // scaffold collects a derived boolean — Ask Vault token streaming
    // recomposes AskVaultTab alone (which collects the full state
    // locally), never the dock, the swipe container, or the banners.
    val askGenerating by remember(askVaultController) {
        askVaultController.state
            .map { it.phase == AskVaultPhase.Generating }
            .distinctUntilChanged()
    }.collectAsState(initial = false)
    // New-chat pill gate (2026-12-30 Pass 1.6): a second narrow derived
    // boolean so token streaming never recomposes the dock or switcher;
    // membership changes only when a session becomes non-empty or resets.
    val askHasChat by remember(askVaultController) {
        askVaultController.state
            .map { it.turns.isNotEmpty() || it.answer.isNotBlank() || it.error != null }
            .distinctUntilChanged()
    }.collectAsState(initial = false)

    // Inspector Stop targets (2026-12-27): queue membership only — the
    // active-run flag is `processor.processingNoteId` (Compose state read
    // at the inspector). Collected here so the sheet's Stop button and
    // the revealed actions flip the moment Stop is tapped.
    val inspectorQueuedIds by processor.queuedIds.collectAsState()
    // Live processing stage for the inspector (ADR-0111 Phase 1):
    // collected here so the sheet's stage row flips with the poll.
    val inspectorProcessingStage by processor.processingStage.collectAsState()

    // Ask-mode submit (ADR-0109 §5): carries the dock field into the
    // session and clears it for the follow-up question. Never clears
    // (the controller ignores a second ask while generating, so the
    // typed question must survive that) — the guard mirrors the
    // controller's one-session-at-a-time rule.
    val submitSearchAsAsk: () -> Unit = {
        val question = searchQuery.trim()
        if (question.isNotEmpty() &&
            askVaultController.state.value.phase != AskVaultPhase.Generating
        ) {
            askVaultController.ask(question)
            searchQuery = ""
        }
    }

    // Embedding indexer (ADR-0109 phase 3): scaffold-owned. Backfill
    // only runs while foreground and idle (capture processing,
    // recording, an Ask session, and engine RAM are mutually exclusive —
    // the indexer releases the resident engines before its burst, and
    // CaptureProcessor drops the embedder before inference). Hybrid
    // search feeds the Search tab below.
    val scaffoldLifecycleOwner = LocalLifecycleOwner.current
    val appForeground = remember(scaffoldLifecycleOwner) {
        // Seed from the real lifecycle state: a background cold start
        // must never look foreground to the indexer gate.
        mutableStateOf(
            scaffoldLifecycleOwner.lifecycle.currentState
                .isAtLeast(Lifecycle.State.RESUMED),
        )
    }
    // Quiet workspace refresh on foreground resume (2026-12-23
    // smoothness handout): peer sync moves collections and trash
    // while the app is backgrounded; resume is the one place that
    // catches up — never a tab swipe.
    val currentHandleForResume by rememberUpdatedState(handle)
    val embeddingIndexer = remember(scope) {
        EmbeddingIndexer(
            scope = scope,
            backend = CoreEmbeddingBackend(
                handleProvider = { modelsHandle },
                // Active semantic model file (2026-12-23): resolves the
                // registry slot, so a custom embedding GGUF import serves
                // through the same indexer.
                modelPathProvider = { modelsController.resolvedEmbeddingModelPath() },
                profileProvider = {
                    ModelImport.embeddingProfileFor(
                        modelsController.state.value.activeEmbeddingRef
                            ?: ModelCatalog.EMBEDDING_MODEL.fileName,
                    )
                },
                // `finalize_embedding` takes the first `target_dims`
                // entries: the built-in pins 384, a custom model passes
                // a cap above every native width (512/768/1024) so its
                // exact vector survives untouched.
                targetDimsProvider = {
                    val ref = modelsController.state.value.activeEmbeddingRef
                    if (ref == null || ref == ModelCatalog.EMBEDDING_MODEL.id) {
                        ModelCatalog.EMBEDDING_DIMS.toUInt()
                    } else {
                        4096u
                    }
                },
            ),
            isModelInstalled = { modelsController.state.value.embeddingInstalled },
            isForeground = { appForeground.value },
            isProcessing = { processor.processingNoteId != null },
            isRecording = { processor.recording || MeetingRecorderService.isSessionActive() },
            // A generating Ask session holds the generation engine (the
            // embedder is unloaded for its RAM handoff): backfill and
            // hybrid query embedding stay out of the way (ADR-0109 §4).
            isAskBusy = {
                processor.askActive ||
                    askVaultController.state.value.phase == AskVaultPhase.Generating
            },
            releaseCompetingEngine = { processor.unloadEngineBlocking() },
            unloadEmbeddingEngine = { unloadEmbeddingEngine() },
            onIndexUpdated = { modelsController.refreshInstalledModels() },
            activeModelId = {
                modelsController.state.value.activeEmbeddingRef
                    ?: ModelCatalog.EMBEDDING_MODEL.id
            },
        )
    }
    askIndexerHolder.indexer = embeddingIndexer

    // Onboarding exit (ADR-0108 phase 4): safety — a Local API this tour
    // started with no authenticated client never survives a Skip/Close/Back
    // exit; Finish keeps it running for the owner (they started it on
    // purpose on Step 4). [mcpStartedInOnboarding] resets on every exit
    // and every entry, so a stale flag can never stop a server a later
    // session wants running.
    fun finishOnboarding(markCompleted: Boolean, finishPreservesServer: Boolean) {
        val apiStatus = LocalApiStateHolder.status.value
        if (shouldStopUnusedMcpOnExit(
                startedInOnboarding = mcpStartedInOnboarding.value,
                clientConnected = apiStatus.lastConnectedClient != null,
                runningOrStarting = apiStatus.running || apiStatus.starting,
                finishPreservesServer = finishPreservesServer,
            )
        ) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, LocalApiService::class.java)
                    .setAction(LocalApiService.ACTION_STOP),
            )
        }
        mcpStartedInOnboarding.value = false
        if (markCompleted) OnboardingStore.markCompleted(context)
        showOnboarding = false
    }

    // Workspace-mutating action refresh (backup import, onboarding
    // restore): shared by the Settings actions and the onboarding step 3.
    val onDataChanged: () -> Unit = {
        AutoSync.schedule(context)
        if (handle != null) {
            scope.launch {
                processor.refreshNotes()
                session.loadCollections()
                session.refreshDerived()
            }
        }
    }

    // Embedding backfill triggers (ADR-0109 phase 3): foreground resume,
    // workspace open, capture saves / enrichment completion / sync-driven
    // refreshes (all land as notes updates), and the embedding model
    // install itself. The indexer re-checks its own gate on every
    // trigger, so competing work simply defers the burst.
    DisposableEffect(scaffoldLifecycleOwner, embeddingIndexer) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    appForeground.value = true
                    embeddingIndexer.maybeBackfill()
                    val current = currentHandleForResume
                    if (current != null) {
                        scope.launch {
                            try {
                                session.loadCollections()
                                processor.refreshTrashedNotes()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                processor.error = e.message
                                    ?: "could not refresh workspace"
                            }
                        }
                    }
                }
                Lifecycle.Event.ON_PAUSE -> appForeground.value = false
                else -> Unit
            }
        }
        scaffoldLifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            scaffoldLifecycleOwner.lifecycle.removeObserver(observer)
            embeddingIndexer.dispose()
        }
    }
    LaunchedEffect(handle, embeddingIndexer, modelsController) {
        if (handle != null) {
            // Probe installed models on cold start so hybrid search and
            // background backfill know about an installed embedder
            // without waiting for the user to open Settings > Local Models.
            modelsController.refreshInstalledModels()
            embeddingIndexer.maybeBackfill()
        }
    }
    LaunchedEffect(processor.processingNoteId, embeddingIndexer) {
        // Enrichment finished (queue drained) — or first composition:
        // catch the index up on anything just written/processed.
        if (processor.processingNoteId == null) embeddingIndexer.maybeBackfill()
    }
    LaunchedEffect(session.notes, embeddingIndexer) {
        // Capture save, inbound sync, backup import, local-API writes.
        embeddingIndexer.maybeBackfill()
    }
    LaunchedEffect(embeddingIndexer) {
        // Install or semantic-model switch (2026-12-23): the collector
        // watches the (installed, active ref) pair — importing or
        // selecting a custom semantic GGUF re-arms the burst under the
        // new modelId. Collecting inside the effect keeps download-tick
        // emissions from recomposing the scaffold; the gate still
        // decides when the burst may run.
        var lastKey: Pair<Boolean, String?>? = null
        modelsController.state.collect { state ->
            val key = state.embeddingInstalled to state.activeEmbeddingRef
            if (state.embeddingInstalled && key != lastKey) {
                embeddingIndexer.maybeBackfill()
            }
            lastKey = key
        }
    }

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
    // Trash rides the same open (2026-12-23 smoothness handout): the
    // Library tab mount no longer re-queries SQLite on every swipe.
    LaunchedEffect(handle) {
        val current = handle ?: return@LaunchedEffect
        try {
            processor.captureKindCounts = withContext(Dispatchers.IO) {
                current.captureKindCounts()
            }.associate { it.kind to it.count.toInt() }
            session.loadCollections()
            processor.refreshTrashedNotes()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            processor.error = e.message ?: "could not load capture counts"
        }
    }

    // Onboarding gate (ADR-0108 phase 4): decided once, right after the
    // workspace opens — the completed marker, the existing-install probe,
    // and the cold-launch capture payload all vote via
    // [shouldShowOnboarding]. Revisit mode bypasses the gate entirely
    // (explicit Settings > About request).
    LaunchedEffect(handle) {
        val current = handle ?: return@LaunchedEffect
        if (onboardingGateDecided) return@LaunchedEffect
        val existing = OnboardingStore.detectExistingInstall(context, current)
        showOnboarding = shouldShowOnboarding(
            markedCompleted = OnboardingStore.isCompleted(context),
            hasExistingUserData = existing,
            hasLaunchCapturePayload = launchCapturePayload,
        )
        onboardingGateDecided = true
        if (showOnboarding) {
            onboardingStep = OnboardingStep.MODEL
            onboardingRevisit = false
            // Fresh entry: never carry a previous session's started flag.
            mcpStartedInOnboarding.value = false
        }
    }

    // Inbound auto-sync refresh + Local API mutation fan-out (ADR-0106):
    // both handler bodies live in InspectorState (Pass 3); the listener
    // reads the latest handle via rememberUpdatedState and is
    // unregistered on dispose.
    val currentHandleForSync by rememberUpdatedState(handle)
    DisposableEffect(inspectorState) {
        inspectorState.registerInboundListener { currentHandleForSync }
        onDispose {
            inspectorState.unregisterInboundListener()
        }
    }
    LaunchedEffect(inspectorState) {
        inspectorState.collectMutations()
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

    // Onboarding surface (ADR-0108 phase 4): full-screen swap while
    // active. It renders BELOW the pairing block above, so Step 3's
    // "Pair with desktop or phone" opens PairingScreen over it and Back
    // lands here again on the same (hoisted) step.
    if (showOnboarding) {
        val current = handle
        if (current != null) {
            OnboardingScreen(
                revisit = onboardingRevisit,
                step = onboardingStep,
                onStepChange = { onboardingStep = it },
                onExit = ::finishOnboarding,
                mcpStarted = mcpStartedInOnboarding,
                modelsController = modelsController,
                core = current,
                notesCount = notes.size,
                onOpenPairing = { showPairing = true },
                onDataChanged = onDataChanged,
                vaultActions = vaultKeyActions,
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
            Column(modifier = Modifier.fillMaxSize()) {
                AdwHeaderBar(
                    title = "Trash",
                    onBack = { showTrash = false },
                    horizontalPadding = EssenciaSpacing.md,
                )
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(
                            start = EssenciaSpacing.md,
                            end = EssenciaSpacing.md,
                            top = EssenciaSpacing.md,
                        ),
                ) {
                    EssenciaBanner(
                        message = startupError ?: "Opening workspace…",
                        tone = if (startupError != null) {
                            EssenciaBannerTone.Error
                        } else {
                            EssenciaBannerTone.Neutral
                        },
                        copyText = startupError,
                    )
                }
            }
        }
        return
    }

    // Identity recovery (2026-12-22 security): the stored vault key will
    // not decrypt. This blocking panel replaces the workspace instead of
    // an empty Library — an empty list would read as "no captures", while
    // the encrypted files are still on this phone. Essencia never mints a
    // replacement key over them.
    if (session.identityBlocked) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(EssenciaSpacing.md),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            EssenciaBanner(
                message = "Essencia cannot read the vault key on this phone. " +
                    "Your captures stay encrypted and untouched.",
                tone = EssenciaBannerTone.Error,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
            AdwButton(
                label = "Try again",
                variant = EssenciaButtonVariant.Secondary,
                onClick = {
                    scope.launch { session.openWorkspace() }
                },
            )
        }
        return
    }

    Box(modifier = Modifier.fillMaxSize()) {
        // Content carries the side margins + IME padding (fields stay
        // above the keyboard). The floating dock stack overlays this box
        // pinned to the bottom on top of the content (see
        // EssenciaBottomBar) — except in Search-input mode (ADR-0016),
        // where the dock stack Column carries imePadding and rises with
        // the keyboard.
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
        // banners and recording chrome follow when active (the toast,
        // recording chrome, clipboard card, and LiteRT fallback banner
        // live in ScaffoldBanners.kt).
        ScaffoldNoticeToast(session = session, processor = processor)
        ScaffoldRecordChrome(processor = processor)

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
                        onToggleTask = { task, beatMs ->
                            session.toggleTask(task, processor, beatDelayMs = beatMs)
                        },
                        onOpenCapture = { captureId ->
                            // May name a capture beyond the loaded
                            // Library pages; the inspector resolves it
                            // by id below (ADR-0076).
                            pendingInspectorSeekMs = null
                            inspectorId = captureId
                        },
                        // Standalone task management (2026-12-23
                        // handout): due edits and deletes persist
                        // through the session helpers; the For You
                        // list re-derives from session.tasks.
                        onSetTaskDue = { task, date, time ->
                            session.saveTask(
                                taskWithManualDue(task, date, time, LocalDateTime.now()),
                                processor,
                            )
                        },
                        onClearTaskDue = { task ->
                            session.saveTask(
                                taskWithClearedDue(task),
                                processor,
                            )
                        },
                        onDeleteTask = { task ->
                            session.deleteTask(task, processor)
                        },
                    )
                }
                EssenciaDestination.Library -> {
                    LibraryScreen(
                        notes = notes,
                        processor = processor,
                        onOpenNote = {
                            pendingInspectorSeekMs = null
                            inspectorId = it.id
                        },
                        collections = session.collections,
                        smartMembers = session.smartCollectionMembers,
                        collectionCounts = session.collectionCounts,
                        onCreateCollection = { name ->
                            session.createCollection(name, processor)
                        },
                        onRenameCollection = { collection, name ->
                            session.renameCollection(collection, name, processor)
                        },
                        onDeleteCollection = { collection ->
                            session.deleteCollection(collection, processor)
                        },
                        // Collection Markdown share (2026-12-21): the
                        // sheet's preview producer hops to Dispatchers.IO
                        // around this core render, mirroring the capture
                        // share sheet's `shareMarkdown` wiring.
                        onShareCollectionMarkdown = { collection ->
                            handle?.let { current ->
                                runCatching {
                                    current.renderCollectionMarkdown(collection.id)
                                }.getOrNull()
                            }
                        },
                        // Meeting entry (ADR-0111 Phase 1 Slice B,
                        // 2026-12-28 on-device handout): the Library's
                        // floating button starts the session instantly —
                        // the sheet's one-shot autostart runs the
                        // permission-gated start the moment it opens (a
                        // live session is left untouched, so the
                        // Open-meeting reopen never double-starts).
                        onOpenMeeting = {
                            meetingAutoStart = true
                            showMeetingSheet = true
                        },
                    )
                }
                EssenciaDestination.Search -> {
                    // System Back (2026-12-24 handout): with the typing
                    // dock open, Back collapses it in one step in both
                    // modes and keeps the current mode (the dock's back
                    // arrow does the same); with the 4-tab bar showing,
                    // Back returns to Search from Ask Vault before
                    // exiting the app. While the keyboard is up the IME
                    // consumes the first back press itself, so these
                    // catch the next one.
                    BackHandler(enabled = searchActive) { closeSearchDock() }
                    BackHandler(enabled = !searchActive && askMode) { askMode = false }
                    if (askMode) {
                        // Grounded Ask Vault session (ADR-0109 §5): the
                        // ephemeral conversation replaces the Find
                        // results while the dock holds the Ask field.
                        AskVaultTab(
                            controller = askVaultController,
                            onExampleQuestion = { question ->
                                askVaultController.ask(question)
                            },
                            onOpenSourceCapture = { capture, seekMs ->
                                pendingInspectorSeekMs = seekMs
                                inspectorId = capture.id
                            },
                            onOpenSourceTask = { task ->
                                // Tasks have no inspector of their own:
                                // open the capture the task came from
                                // (no tape seek rides a task citation).
                                pendingInspectorSeekMs = null
                                task.captureId?.let { inspectorId = it }
                            },
                            onOpenLocalModels = {
                                // Settings > Local Models (ADR-0109 §5
                                // no-model CTA): leaving Search resets
                                // the mode explicitly (2026-12-24
                                // handout — an explicit reset, never a
                                // hot-inference preserve).
                                closeSearchDock()
                                askMode = false
                                destination = EssenciaDestination.Settings
                                settingsPageName = SettingsPage.LocalModels.name
                            },
                        )
                    } else {
                        SearchScreen(
                            notes = notes,
                            onOpenNote = {
                                pendingInspectorSeekMs = null
                                inspectorId = it.id
                            },
                            query = searchQuery,
                            // Hybrid search (ADR-0109 phase 3): semantic RRF
                            // fusion when the embedding model is installed
                            // and idle, clean expanded-FTS5 fallback
                            // otherwise. Debounced 150 ms inside the screen.
                            onSearchFts = { q ->
                                embeddingIndexer.searchHybridOrFts(q, 100u)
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
                            onToggleTask = { task, beatMs ->
                                session.toggleTask(task, processor, beatDelayMs = beatMs)
                            },
                            onOpenCaptureId = {
                                pendingInspectorSeekMs = null
                                inspectorId = it
                            },
                        )
                    }
                }
                EssenciaDestination.Settings -> {
                    SettingsScreen(
                        core = handle,
                        deviceId = deviceId,
                        transport = transport,
                        modelsController = modelsController,
                        trashCount = session.trashCount,
                        onSyncNow = {
                            if (needsNotifPermission) {
                                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else {
                                startSyncWithPairedPeers()
                            }
                        },
                        onOpenPairing = { showPairing = true },
                        onOpenTrash = { showTrash = true },
                        onDataChanged = onDataChanged,
                        vaultActions = vaultKeyActions,
                        // Setup guide (ADR-0108 phase 4): reopen the
                        // tour in revisit mode from Settings > About —
                        // every step skippable, Back exits cleanly, the
                        // persisted completion flag is never touched.
                        onOpenSetupGuide = {
                            onboardingRevisit = true
                            onboardingStep = OnboardingStep.MODEL
                            // Fresh revisit entry: a stale started flag
                            // from a previous tour must never stop a
                            // server this revisit did not start.
                            mcpStartedInOnboarding.value = false
                            showOnboarding = true
                        },
                        themeMode = themeMode,
                        extraDark = extraDark,
                        onThemeModeChange = onThemeModeChange,
                        onExtraDarkChange = onExtraDarkChange,
                        iconPack = iconPack,
                        onIconPackChange = onIconPackChange,
                        appIcon = appIcon,
                        onAppIconChange = { icon ->
                            AppIconManager.applyAppIcon(context, icon)
                            appIcon = icon
                        },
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
                        onProbeCustomEndpoint = { callback ->
                            processor.probeCustomEndpoint(callback)
                        },
                        onLiteRtFallbackToStable = {
                            processor.fallbackToStableEngine()
                        },
                        onReleaseLiteRtDriver = { processor.releaseLiteRtDriver() },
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
        // Inspector resolution (ADR-0076) + parity context (ADR-0086):
        // the fetch/edit bodies live in InspectorState (Pass 3); these
        // effects are the composition hooks.
        LaunchedEffect(inspectorId, notes, handle, inspectorState) {
            inspectorState.resolveNote(inspectorId, notes, handle)
            if (inspectorState.fetchedNote?.takeIf { it.id == inspectorId } == null) {
                pendingInspectorSeekMs = null
            }
        }
        LaunchedEffect(inspectorId, handle, inspectorState) {
            inspectorState.loadInspectorContext(inspectorId, handle)
        }
        val inspectorNote = inspectorState.fetchedNote?.takeIf { it.id == inspectorId }
        val speakerModelsKey by remember(modelsController) {
            modelsController.state
                .map {
                    Triple(
                        it.diarizationInstalled,
                        it.customSpeakerEmbedding?.storedFileName,
                        it.customSpeakerEmbeddingPresent,
                    )
                }
                .distinctUntilChanged()
        }.collectAsState(initial = null)
        val engineAvailabilityKey by remember(modelsController) {
            modelsController.state
                .map { state ->
                    listOf(
                        state.activeTextModelReady,
                        state.activeTextModelKey,
                        state.litertBuiltinInstalled,
                        state.litertImports.map { it.fileName },
                        state.customEndpoint,
                        state.customEndpointHasApiKey,
                    )
                }
                .distinctUntilChanged()
        }.collectAsState(initial = null)
        var engineAvailability by remember { mutableStateOf(ProcessEngineAvailability()) }
        LaunchedEffect(inspectorId, engineAvailabilityKey, processor) {
            if (inspectorId != null) {
                engineAvailability = processor.probeEngineAvailability()
            }
        }
        if (inspectorNote != null) {
            CaptureInspectorSheet(
                note = inspectorNote,
                speakerModelsKey = speakerModelsKey,
                engineAvailability = engineAvailability,
                processing = processor.processingNoteId == inspectorNote.id,
                // Queue membership (2026-12-27): a capture waiting in the
                // auto-process queue is a Stop target too, before any
                // engine run starts.
                queued = inspectorQueuedIds.contains(inspectorNote.id),
                stopProcessing = { processor.cancelProcessing(inspectorNote.id) },
                // Live stage row (ADR-0111 Phase 1): only this
                // capture's run renders; other captures' progress
                // never leaks into the sheet.
                processingStage = inspectorProcessingStage?.takeIf {
                    it.captureId == inspectorNote.id
                },
                processEnabled = transport != null &&
                    processor.processingNoteId == null &&
                    // A generating Ask turn holds the engine
                    // (ADR-0109 §4): manual Process waits too.
                    !askGenerating,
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
                onProcess = {
                    processor.processNote(inspectorNote) {
                        scope.launch {
                            inspectorState.refreshOpenInspector(inspectorNote.id)
                        }
                    }
                },
                onProcessWithOverride = { override ->
                    processor.processNote(inspectorNote, override) {
                        scope.launch {
                            inspectorState.refreshOpenInspector(inspectorNote.id)
                        }
                    }
                },
                onTrash = {
                    // Trash with one-tap undo (2026-12-23 Bucket 2):
                    // the pill floats above the dock for 5 s; Undo
                    // restores the capture through the same processor
                    // path the Trash screen uses.
                    val trashedNote = inspectorNote
                    processor.trashNote(trashedNote)
                    pendingInspectorSeekMs = null
                    inspectorId = null
                    AppToasts.notify(
                        context = context,
                        text = "Moved to Trash.",
                        showCopy = false,
                        actionLabel = "Undo",
                        onAction = {
                            processor.restoreNote(trashedNote)
                            AppToasts.notify(
                                context = context,
                                text = "Restored from Trash.",
                                showCopy = false,
                            )
                        },
                        durationMs = 5_000L,
                    )
                },
                onRestore = {
                    processor.restoreNote(inspectorNote)
                    pendingInspectorSeekMs = null
                    inspectorId = null
                    AppToasts.notify(
                        context = context,
                        text = "Restored from Trash.",
                        showCopy = false,
                    )
                },
                onDeleteForever = {
                    processor.deleteCaptureForever(inspectorNote)
                    pendingInspectorSeekMs = null
                    inspectorId = null
                },
                onClose = {
                    pendingInspectorSeekMs = null
                    inspectorId = null
                },
                shareMarkdown = {
                    handle?.let { current ->
                        runCatching {
                            current.renderCaptureMarkdown(inspectorNote.id)
                        }.getOrNull()
                    }
                },
                // Tape speaker chips (ADR-0112 Slice 3): the inspector
                // owns rename/remember/merge over the same handle and the
                // shared sherpa extractor for "Remember this voice".
                tapeSpeakerCore = handle,
                tapeSpeakerDiarizer = remember { SherpaOnnxSpeakerDiarizer() },
                onTapeTranscriptUpdated = { updated ->
                    inspectorState.onTranscriptUpdated(inspectorNote.id, updated)
                },
                // ADR-0113: an Ask-citation tap seeks the player once on
                // audio load; the sheet hands the offset back so reopening
                // from Library/Search never re-seeks.
                initialSeekMs = pendingInspectorSeekMs,
                onInitialSeekConsumed = { pendingInspectorSeekMs = null },
                tapeAskBackend = askBackend,
                // Ask Vault handoff (2026-12-30 Pass 1.3): seed the
                // vault session with the tape's carried conversation
                // (turns, seek anchor, draft); the inspector closes
                // first (never auto-submit).
                onOpenInAskVault = { handoff ->
                    askVaultController.seedFromTapeConversation(handoff)
                    pendingInspectorSeekMs = null
                    inspectorId = null
                    searchQuery = handoff.draftQuestion.trim()
                    destination = EssenciaDestination.Search
                    askMode = true
                    searchActive = true
                },
                onOpenLocalModels = {
                    // Settings > Local Models (same CTA as the vault's
                    // no-model state, ADR-0109 §5); close the sheet first.
                    pendingInspectorSeekMs = null
                    inspectorId = null
                    destination = EssenciaDestination.Settings
                    settingsPageName = SettingsPage.LocalModels.name
                },
                collections = session.collections,
                onToggleCollection = { collection, member ->
                    val ids = inspectorNote.collectionIds.toMutableList()
                    if (member) {
                        ids.remove(collection.id)
                    } else {
                        ids.add(collection.id)
                    }
                    // Toggle changes live membership — refresh the
                    // Collections row counts once the write lands.
                    processor.setCaptureCollections(inspectorNote, ids) {
                        session.loadCollectionCounts()
                    }
                },
                tasks = inspectorState.inspectorContext?.tasks ?: emptyList(),
                smartCollections = session.collections.filter { it.kind == "smart" },
                smartCounts = inspectorState.inspectorContext?.smartCounts?.associate {
                    it.collectionId to it.count.toInt()
                } ?: emptyMap(),
                smartMembershipIds = inspectorState.inspectorContext?.smartCollectionIds?.toSet()
                    ?: emptySet(),
                onToggleTask = { task ->
                    // Named onUpdated (2026-12-24 audit): the trailing
                    // lambda now binds to beatDelayMs, so the reload
                    // callback must stay named.
                    session.toggleTask(task, processor, onUpdated = {
                        inspectorState.reloadInspectorContext(inspectorNote.id)
                    })
                },
                onDeleteTask = { task ->
                    session.deleteTask(task, processor) {
                        inspectorState.reloadInspectorContext(inspectorNote.id)
                    }
                },
                onSetTaskDue = { task, date, time ->
                    session.saveTask(
                        taskWithManualDue(task, date, time, LocalDateTime.now()),
                        processor,
                    ) {
                        inspectorState.reloadInspectorContext(inspectorNote.id)
                    }
                },
                onClearTaskDue = { task ->
                    session.saveTask(
                        taskWithClearedDue(task),
                        processor,
                    ) {
                        inspectorState.reloadInspectorContext(inspectorNote.id)
                    }
                },
                onOpenCapture = {
                    pendingInspectorSeekMs = null
                    inspectorId = it
                },
                onSaveEdit = { title, body ->
                    inspectorState.saveEdit(inspectorNote, title, body, handle)
                },
                onTagClick = { tag ->
                    pendingInspectorSeekMs = null
                    inspectorId = null
                    searchQuery = tag
                    destination = EssenciaDestination.Search
                    searchActive = true
                    // A tag is a Find query: never carry an Ask-mode
                    // dock session into it.
                    askMode = false
                },
            )
        }
        }
        }
        // Meeting recording sheet (ADR-0111 Phase 1 Slice B): Save
        // hands the saved id here and opens the inspector; Discard
        // deletes draft + sidecar through the service.
        if (showMeetingSheet) {
            TapeRecorderSheet(
                scope = scope,
                handle = handle,
                processor = processor,
                autoStart = meetingAutoStart,
                autoStartSeedPath = meetingAutoStartSeed,
                onAutoStartConsumed = {
                    meetingAutoStart = false
                    meetingAutoStartSeed = null
                },
                onDismiss = { showMeetingSheet = false },
                onSaved = { savedId ->
                    showMeetingSheet = false
                    pendingInspectorSeekMs = null
                    inspectorId = savedId
                },
            )
        }
        // Floating dock stack (2026-12-24 switcher handout): the
        // Search | Ask Vault switcher floats above the dock on the
        // Search tab. Both sit in one bottom-aligned Column, so the
        // dock's existing `sm` top padding floats the capsule cleanly
        // above it and a single `imePadding` on the Column rises the
        // switcher + dock together as one locked unit when the typing
        // dock opens (search mode only, ADR-0016).
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .then(
                    if (searchActive && destination == EssenciaDestination.Search) {
                        Modifier.imePadding()
                    } else {
                        Modifier
                    },
                ),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // The capsule slides up above the dock when the Search tab
            // opens and slides back down when it closes (2026-12-24
            // micro-interactions handout).
            AnimatedVisibility(
                visible = destination == EssenciaDestination.Search,
                enter = fadeIn(tween(170, easing = EssenciaMotion.EaseOut)) +
                    slideInVertically(
                        animationSpec = tween(EssenciaMotion.ENTER_MS, easing = EssenciaMotion.EaseOut),
                    ) { it / 2 },
                exit = fadeOut(tween(120)) +
                    slideOutVertically(animationSpec = tween(EssenciaMotion.EXIT_MS)) { it / 2 },
            ) {
                SearchModeSwitcher(
                    askMode = askMode,
                    // Pure mode switch (2026-12-24 handout): the typed
                    // query survives the switch, never auto-submitted.
                    onSelectAskMode = { targetAsk -> askMode = targetAsk },
                    // Floating [New] pill (2026-12-30 Pass 1.6): only while
                    // Ask Vault holds a chat; wipes the dock field and the
                    // ephemeral session.
                    showNewChat = askMode && askHasChat,
                    onNewChat = {
                        searchQuery = ""
                        askVaultController.reset()
                    },
                )
            }
            EssenciaBottomBar(
                destination = destination,
                onSelect = { tabSwipe.selectDestinationAnimated(it) },
                // Highlight anticipates the swipe target (2026-12-15):
                // moves at the deadzone, settles when the gesture ends.
                highlightDestination = tabSwipe.highlightDestination,
                searchActive = searchActive && destination == EssenciaDestination.Search,
                searchQuery = searchQuery,
                onSearchQueryChange = { searchQuery = it },
                // The back arrow collapses the typing dock in both
                // modes and keeps the current mode (2026-12-24
                // handout): mode switching belongs to the switcher
                // above the dock.
                onCloseSearch = closeSearchDock,
                // Never clobbers askMode (2026-12-24 handout): the dock
                // opens in whichever mode the capsule shows — preserved
                // Ask Vault when inference was hot, Search otherwise.
                onActivateSearch = { searchActive = true },
                searchFocusRequester = searchFocusRequester,
                askMode = askMode,
                askGenerating = askGenerating,
                onSubmitAsk = submitSearchAsAsk,
                onStopAsk = { askVaultController.stop() },
            )
        }
        // Floating bottom overlay (2026-12-15): clipboard card +
        // global toast stacked just above the dock — every banner/
        // toast in the app floats here, never inline in content.
        // Search tab (2026-12-24 handout): extra clearance inside
        // ScaffoldFloatingBanners keeps the banners above the
        // Search | Ask Vault switcher, and the Column's imePadding
        // rides them above the keyboard while the typing dock is open.
        ScaffoldFloatingBanners(
            processor = processor,
            isSearchTab = destination == EssenciaDestination.Search,
            // Orphaned meeting drafts (ADR-0111 Phase 1 Slice B):
            // Save repairs + saves every draft and opens the last
            // saved capture; Discard deletes them all; × defers.
            orphanDraftCount = orphanDrafts.size,
            onSaveOrphanDrafts = {
                orphanDrafts.forEach { draft ->
                    MeetingRecorderController.saveOrphanDraft(
                        scope = scope,
                        context = context,
                        handle = handle,
                        processor = processor,
                        draft = draft,
                        onSaved = { savedId ->
                            pendingInspectorSeekMs = null
                            inspectorId = savedId
                        },
                    )
                }
                orphanDrafts = emptyList()
            },
            onDiscardOrphanDrafts = {
                orphanDrafts.forEach { draft ->
                    MeetingRecorderController.discardOrphanDraft(draft)
                }
                orphanDrafts = emptyList()
            },
            onDismissOrphanDrafts = { orphanDrafts = emptyList() },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .then(
                    if (searchActive && destination == EssenciaDestination.Search) {
                        Modifier.imePadding()
                    } else {
                        Modifier
                    },
                ),
        )
    }
}
