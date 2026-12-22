package dev.essencia.mobile

import android.Manifest
import android.content.Context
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
import androidx.compose.runtime.collectAsState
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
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
import dev.essencia.mobile.home.CaptureProcessor
import dev.essencia.mobile.home.DiscardedImageStore
import dev.essencia.mobile.home.ForYouScreen
import dev.essencia.mobile.home.LiteRtDriverHolder
import dev.essencia.mobile.home.formatElapsed
import dev.essencia.mobile.home.rememberCaptureProcessor
import dev.essencia.mobile.library.CaptureInspectorSheet
import dev.essencia.mobile.library.LibraryScreen
import dev.essencia.mobile.library.resolvePlayableAudio
import dev.essencia.mobile.library.taskWithClearedDue
import dev.essencia.mobile.library.taskWithManualDue
import dev.essencia.mobile.localapi.LocalApiService
import dev.essencia.mobile.localapi.LocalApiStateHolder
import dev.essencia.mobile.models.EngineConfig
import dev.essencia.mobile.models.EngineConfigStore
import dev.essencia.mobile.models.InferenceEngine
import dev.essencia.mobile.models.LiteRtImport
import dev.essencia.mobile.models.ModelCatalog
import dev.essencia.mobile.models.ModelRegistry
import dev.essencia.mobile.models.ModelTask
import dev.essencia.mobile.models.ModelsController
import dev.essencia.mobile.models.NativeCpuGate
import dev.essencia.mobile.onboarding.OnboardingScreen
import dev.essencia.mobile.onboarding.OnboardingStep
import dev.essencia.mobile.onboarding.OnboardingStore
import dev.essencia.mobile.onboarding.shouldShowOnboarding
import dev.essencia.mobile.onboarding.shouldStopUnusedMcpOnExit
import dev.essencia.mobile.pairing.PairingScreen
import dev.essencia.mobile.search.AskVaultBackend
import dev.essencia.mobile.search.AskVaultController
import dev.essencia.mobile.search.AskVaultPhase
import dev.essencia.mobile.search.AskVaultView
import dev.essencia.mobile.search.AskTurn
import dev.essencia.mobile.search.askCaptureContextText
import dev.essencia.mobile.search.askTaskDueText
import dev.essencia.mobile.search.CoreEmbeddingBackend
import dev.essencia.mobile.search.EmbeddingIndexer
import dev.essencia.mobile.search.SearchScreen
import dev.essencia.mobile.setup.SettingsScreen
import dev.essencia.mobile.setup.SetupPage
import dev.essencia.mobile.sync.AutoSync
import dev.essencia.mobile.sync.SyncService
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import dev.essencia.mobile.trash.TrashScreen
import uniffi.essencia_core.CaptureFfi
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_core.TaskFfi
import uniffi.essencia_mobile.AskCaptureContextFfi
import uniffi.essencia_mobile.AskRuntimeConfigFfi
import uniffi.essencia_mobile.AskTaskContextFfi
import uniffi.essencia_mobile.AskTokenCallback
import uniffi.essencia_mobile.AskTurnFfi
import uniffi.essencia_mobile.buildAskPrompt
import uniffi.essencia_mobile.hasTemporalHint
import uniffi.essencia_mobile.streamAskLlama
import uniffi.essencia_mobile.unloadEmbeddingEngine
import java.io.File
import java.time.LocalDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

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
    /** Cold-launch capture payload flag (ADR-0108 phase 4), computed once
      *  by MainActivity from the launch intent — the onboarding gate must
      *  never be fooled by the scaffold's later consumption of the
      *  payload states above. */
    launchCapturePayload: Boolean,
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
    // Ask Vault dock mode (ADR-0109 §5, phase 5): while true the Search
    // tab renders the grounded Q&A view and the dock holds the Ask
    // field; reset by concludeSearch (leaving the tab / closing search).
    var askMode by remember { mutableStateOf(false) }
    val concludeSearch: () -> Unit = {
        searchActive = false
        searchQuery = ""
        askMode = false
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
                startSyncWithFirstPaired()
            }
        },
    )

    // Scaffold data plumbing (Pass 3): the Local API mutation reloads,
    // the AutoSync inbound refresh, and the inspector resolution/edit
    // handlers live in InspectorState; the scaffold keeps the effect
    // hooks and the UI composition.
    val inspectorState = remember(session, processor) {
        InspectorState(scope, context, session, processor)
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
            // Review nit 8: a deleted embedding model must not keep
            // serving cached query vectors — clear the indexer's LRU
            // when the delete lands (ADR-0109 §3).
            onEmbeddingDeleted = {
                askIndexerHolder.indexer?.let { indexer -> indexer.queryCache.clear() }
            },
        )
    }

    val askHandle by rememberUpdatedState(handle)
    val askVaultController = remember(scope) {
        AskVaultController(
            scope = scope,
            backend = CoreAskVaultBackend(
                context = context,
                getHandle = { askHandle },
                processor = processor,
                indexer = { askIndexerHolder.indexer },
                getTrashedCaptureIds = { session.trashedCaptureIds },
            ),
            // FFI-backed temporal detector: the Rust word-boundary
            // mirror (pure on every build), not the Kotlin fallback.
            temporalHint = { question -> hasTemporalHint(question) },
        )
    }
    val askState by askVaultController.state.collectAsState()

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
    val embeddingIndexer = remember(scope) {
        EmbeddingIndexer(
            scope = scope,
            backend = CoreEmbeddingBackend(
                handleProvider = { modelsHandle },
                modelPathProvider = {
                    File(context.filesDir, "models")
                        .resolve(ModelCatalog.EMBEDDING_MODEL.fileName)
                        .absolutePath
                },
            ),
            isModelInstalled = { modelsController.state.value.embeddingInstalled },
            isForeground = { appForeground.value },
            isProcessing = { processor.processingNoteId != null },
            isRecording = { processor.recording },
            // A generating Ask session holds the generation engine (the
            // embedder is unloaded for its RAM handoff): backfill and
            // hybrid query embedding stay out of the way (ADR-0109 §4).
            isAskBusy = {
                askVaultController.state.value.phase == AskVaultPhase.Generating
            },
            releaseCompetingEngine = { processor.unloadEngine() },
            unloadEmbeddingEngine = { unloadEmbeddingEngine() },
            onIndexUpdated = { modelsController.refreshInstalledModels() },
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
        // Fresh install transition (false -> true) re-arms the index;
        // collecting inside the effect keeps download-tick emissions
        // from recomposing the scaffold. The gate still decides when
        // the burst may run.
        var wasInstalled = false
        modelsController.state.collect { state ->
            if (state.embeddingInstalled && !wasInstalled) {
                embeddingIndexer.maybeBackfill()
            }
            wasInstalled = state.embeddingInstalled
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
            EssenciaButton(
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
        // one-tap fallback back to llama.cpp (Stable) float in the
        // bottom overlay above the dock (2026-12-22 maintainer
        // request) — dismissible, with the fallback button inside
        // the same banner, never inline in content.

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
                    )
                }
                EssenciaDestination.Search -> {
                    // System back: in Ask mode it returns to Find first
                    // (the dock's Ask field/session stay untouched); the
                    // next back concludes search (tabs restored, query
                    // cleared) instead of exiting the app (ADR-0016).
                    // While the keyboard is up the IME consumes the first
                    // back press itself, so these catch the next one.
                    BackHandler(enabled = searchActive && !askMode) { concludeSearch() }
                    BackHandler(enabled = searchActive && askMode) { askMode = false }
                    if (askMode) {
                        // Grounded Ask Vault session (ADR-0109 §5): the
                        // ephemeral conversation replaces the Find
                        // results while the dock holds the Ask field.
                        AskVaultView(
                            state = askState,
                            onExampleQuestion = { question ->
                                askVaultController.ask(question)
                            },
                            onNewQuestion = { askVaultController.reset() },
                            onBackToFind = { askMode = false },
                            onOpenSourceCapture = { capture ->
                                inspectorId = capture.id
                            },
                            onOpenSourceTask = { task ->
                                // Tasks have no inspector of their own:
                                // open the capture the task came from.
                                task.captureId?.let { inspectorId = it }
                            },
                            onOpenLocalModels = {
                                // Settings > Local Models (ADR-0109 §5
                                // no-model CTA): leaving Search concludes
                                // it (askMode/query reset with it).
                                concludeSearch()
                                destination = EssenciaDestination.Settings
                                settingsPageName = SetupPage.LocalAi.name
                            },
                        )
                    } else {
                        SearchScreen(
                            notes = notes,
                            onOpenNote = { inspectorId = it.id },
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
                            onToggleTask = { session.toggleTask(it, processor) },
                            onOpenCaptureId = { inspectorId = it },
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
                                startSyncWithFirstPaired()
                            }
                        },
                        onOpenPairing = { showPairing = true },
                        onOpenTrash = { showTrash = true },
                        onDataChanged = onDataChanged,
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
        }
        LaunchedEffect(inspectorId, handle, inspectorState) {
            inspectorState.loadInspectorContext(inspectorId, handle)
        }
        val inspectorNote = inspectorState.fetchedNote?.takeIf { it.id == inspectorId }
        if (inspectorNote != null) {
            CaptureInspectorSheet(
                note = inspectorNote,
                processing = processor.processingNoteId == inspectorNote.id,
                processEnabled = transport != null &&
                    processor.processingNoteId == null &&
                    // A generating Ask turn holds the engine
                    // (ADR-0109 §4): manual Process waits too.
                    askState.phase != AskVaultPhase.Generating,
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
                    session.toggleTask(task, processor) {
                        inspectorState.reloadInspectorContext(inspectorNote.id)
                    }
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
                onOpenCapture = { inspectorId = it },
                onSaveEdit = { title, body ->
                    inspectorState.saveEdit(inspectorNote, title, body, handle)
                },
                onTagClick = { tag ->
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
            // Ask mode: the dock back arrow returns to Find (the query
            // survives for follow-up); Find mode concludes search
            // (ADR-0016) and clears it.
            onCloseSearch = {
                if (askMode) askMode = false else concludeSearch()
            },
            onActivateSearch = { searchActive = true },
            searchFocusRequester = searchFocusRequester,
            // Ask Vault dock mode (ADR-0109 §5): toggling with a
            // non-empty query carries it straight into the session and
            // clears the field for the follow-up. `askState` is the
            // collectAsState read (composition-safe StateFlow access).
            askMode = askMode,
            askGenerating = askState.phase == AskVaultPhase.Generating,
            onToggleAskMode = {
                askMode = true
                submitSearchAsAsk()
            },
            onSubmitAsk = submitSearchAsAsk,
            onStopAsk = { askVaultController.stop() },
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
                                label = "Close",
                                modifier = Modifier.weight(1f),
                                variant = EssenciaButtonVariant.Ghost,
                                onClick = { processor.dismissClipboardSuggestion() },
                            )
                        }
                    }
                }
            }
            processor.engineFallbackNotice?.let { fallbackNotice ->
                // Side-by-side text actions (2026-12-22 maintainer
                // spec): llama.cpp wider (weight 1.5), the close
                // action thinner (1.0) — the documented unequal-pair
                // exception, mirroring the clipboard card. The
                // banner's × is replaced by the text button.
                EssenciaBanner(
                    message = fallbackNotice,
                    tone = EssenciaBannerTone.Error,
                    action = {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
                        ) {
                            EssenciaButton(
                                label = "Use llama.cpp (Stable)",
                                modifier = Modifier.weight(1.5f),
                                variant = EssenciaButtonVariant.Primary,
                                onClick = { processor.fallbackToStableEngine() },
                            )
                            EssenciaButton(
                                label = "Close",
                                modifier = Modifier.weight(1f),
                                variant = EssenciaButtonVariant.Ghost,
                                onClick = { processor.engineFallbackNotice = null },
                            )
                        }
                    },
                )
            }
            AppToastHost()
        }
    }
}

/** Single-slot holder breaking the scaffold's Ask controller ↔ indexer
 *  construction cycle: the indexer's busy gate reads the controller
 *  (created first), the Ask backend's retrieval reads the indexer
 *  (wired immediately after). Retrieval only ever runs on a user
 *  action, long after both are set. */
private class AskIndexerHolder {
    @Volatile
    var indexer: EmbeddingIndexer? = null
}

/** Prompt-budget mirror of the Rust `essencia_inference::ask`
 *  `ASK_CONTEXT_CHARS_LITE` / `ASK_CONTEXT_CHARS_STANDARD` (3,600 /
 *  6,400 chars ≈ the 900 / 1,600 context-token budgets of ADR-0109 §5)
 *  — change both together. */
private const val ASK_CONTEXT_CHARS_LITE = 3_600
private const val ASK_CONTEXT_CHARS_STANDARD = 6_400

/** Review bug 4 (ADR-0109 §4): bounded honest wait behind in-flight
 *  capture processing — 60 s ceiling, 250 ms poll. */
private const val ASK_PROCESSING_WAIT_NANOS = 60_000_000_000L
private const val ASK_PROCESSING_WAIT_POLL_MS = 250L

/** Production [AskVaultBackend] (ADR-0109 §5, phase 5): hybrid/FTS
 *  retrieval through [EmbeddingIndexer] plus core task search, the pure
 *  Rust prompt budgeter ([buildAskPrompt]), calibrated llama.cpp
 *  streaming ([streamAskLlama] with bench-derived [AskRuntimeConfigFfi]
 *  threads), and the process-scoped LiteRT-LM driver
 *  ([CaptureProcessor.streamAskTurn]) for the experimental engine. Every
 *  method is blocking and runs on the controller's IO dispatcher;
 *  failures propagate honestly (never a fabricated answer) into the
 *  controller's Failed phase. */
class CoreAskVaultBackend(
    private val context: Context,
    private val getHandle: () -> CoreHandle?,
    private val processor: CaptureProcessor,
    private val indexer: () -> EmbeddingIndexer?,
    /** Trashed capture ids (review bug 3): tasks whose source capture
      *  is in Trash never surface in Ask retrieval — the same rule as
      *  the Search TASKS list. Read from the backend's IO worker (the
      *  scaffold wires the live session set; snapshot reads are
      *  thread-safe, like the indexer's busy gates). */
    private val getTrashedCaptureIds: () -> Set<String>,
) : AskVaultBackend {

    private val modelsDir: File get() = File(context.filesDir, "models")

    /** True when a text model is installed for grounded generation: the
     *  active LiteRT bundle on disk for the experimental engine, else a
     *  resolved (CPU-gate-accepted) GGUF text model — the same
     *  resolution rules [CaptureProcessor.resolveSelection] applies. */
    override val hasModel: Boolean
        get() {
            val engineConfig = EngineConfigStore.load(context)
            return if (engineConfig.engine == InferenceEngine.LITERT_EXPERIMENTAL) {
                LiteRtImport.activeModelFile(
                    modelsDir,
                    engineConfig.activeLiteRtPresetId,
                ) != null
            } else {
                ModelRegistry(context).resolvedModelPath(ModelTask.TEXT) != null &&
                    NativeCpuGate.deviceSupported()
            }
        }

    /** Hybrid retrieval with the indexer's own idle/busy gating: the
     *  embedder never competes with the generation engine this same turn
     *  is about to load (ADR-0109 §4 RAM handoff). */
    override fun searchCaptures(question: String, limit: Int): List<CaptureFfi> {
        val indexer = indexer() ?: error("ask indexer is not wired")
        // The controller invokes backends on its IO dispatcher; bridging
        // the suspend search here blocks only that worker (the indexer's
        // blocking legs hop to the shared IO pool on their own).
        // `allowDuringAsk = true`: retrieval runs BEFORE generation and
        // `unloadEmbeddingEngine()`, so the controller's Generating phase
        // must not downgrade its own hybrid search to plain FTS5.
        return runBlocking {
            indexer.searchHybridOrFts(question, limit.toUInt(), allowDuringAsk = true)
        }
    }

    override fun searchTasks(question: String, limit: Int): List<TaskFfi> {
        val trashed = getTrashedCaptureIds()
        return requireNotNull(getHandle()) { "workspace is not open" }
            .searchTasks(question, limit.toUInt())
            // Review bug 3: a task whose source capture is trashed is
            // hidden everywhere else — Ask retrieval hides it too.
            .filter { it.captureId == null || it.captureId !in trashed }
    }

    override fun listUpcomingTasks(limit: Int): List<TaskFfi> {
        val trashed = getTrashedCaptureIds()
        return requireNotNull(getHandle()) { "workspace is not open" }
            .listTasks((limit * 10).coerceAtLeast(50).toUInt())
            .filter { it.status != "completed" }
            .filter { it.captureId == null || it.captureId !in trashed }
            .sortedWith(
                compareBy<TaskFfi>(
                    { it.dueAt == null },
                    { it.dueAt ?: "" },
                ),
            )
            .take(limit)
    }

    /** RAM handoff (ADR-0011/0109 §4): drop the resident embedder before
     *  the generation engine loads. Never fails (no-op in pure builds). */
    override fun unloadEmbeddingEngine() {
        // Fully qualified: the unqualified name would resolve to this
        // very member (infinite recursion).
        uniffi.essencia_mobile.unloadEmbeddingEngine()
    }

    override fun generateStream(
        question: String,
        captures: List<CaptureFfi>,
        tasks: List<TaskFfi>,
        turns: List<AskTurn>,
        cancelFlag: () -> Boolean,
        onToken: (String) -> Boolean,
        onBusyWait: (Boolean) -> Unit,
    ): String {
        val registry = ModelRegistry(context)
        val engineConfig = EngineConfigStore.load(context)
        val prompt = buildAskPrompt(
            question = question,
            captures = captures.map { capture ->
                AskCaptureContextFfi(
                    title = capture.title,
                    // Created-at stamp, date only — the block's
                    // "(date)" parenthetical (ADR-0109 §5).
                    date = capture.createdAt?.take(10),
                    // Full distinct summary/body/transcript/caption text
                    // (Rust caps each block inside build_ask_prompt) so
                    // dates/times/details aren't dropped behind summary.
                    text = askCaptureContextText(capture),
                )
            },
            tasks = tasks.map { task ->
                AskTaskContextFfi(
                    title = task.title,
                    // Review bug 3: the full due stamp (date + time for
                    // timed dues, date-only for all-day) — the date-only
                    // `dueAt?.take(10)` dropped the time of day.
                    due = askTaskDueText(task).ifEmpty { null },
                )
            },
            turns = turns.map { turn ->
                AskTurnFfi(question = turn.question, answer = turn.answer)
            },
            maxContextChars = askContextBudget(engineConfig, registry).toUInt(),
        )
        // One engine at a time (ADR-0109 §4, review bug 4): a capture
        // process owns the llama.cpp engines while it runs — wait it out
        // honestly (bounded + cancellable; the turn card shows the busy
        // line) instead of stacking a second context on the same
        // RAM/CPU.
        if (!awaitCaptureProcessingIdle(cancelFlag, onBusyWait)) return ""
        // From here the turn holds the generation engine: the
        // auto-process queue waits behind it and the 120 s idle unload
        // never drops a streaming engine.
        processor.beginAskTurn()
        try {
            return if (engineConfig.engine == InferenceEngine.LITERT_EXPERIMENTAL) {
                // Experimental engine: the process-scoped LiteRT-LM driver
                // (self-contained RAM handoff inside the processor).
                processor.streamAskTurn(
                    systemPrompt = prompt.systemPrompt,
                    userText = prompt.userPrompt,
                    maxTokens = engineConfig.maxTokens,
                    temperature = engineConfig.temperature,
                    // llama.cpp's default sampling top-k: the driver enables
                    // sampling only when topK > 1 (extraction stays greedy).
                    topK = 40,
                    cancelFlag = cancelFlag,
                    onToken = onToken,
                )
            } else {
                val textModelPath = registry.resolvedModelPath(ModelTask.TEXT)
                    ?: error("text model file is missing")
                // RAM honesty (ADR-0011/0109 §4): drop the experimental
                // engine synchronously on this IO worker before the
                // llama.cpp context loads — guarantees Gemma 4 E2B (~2 GB)
                // is freed before llama.cpp allocates (idempotent no-op
                // when nothing is resident).
                LiteRtDriverHolder.releaseNow()
                // Renamed local: inside the callback object an unqualified
                // `onToken(piece)` would resolve to the member itself
                // (members shadow the enclosing parameter) and recurse.
                val pushToken: (String) -> Boolean = onToken
                streamAskLlama(
                    modelPath = textModelPath,
                    systemPrompt = prompt.systemPrompt,
                    userPrompt = prompt.userPrompt,
                    config = AskRuntimeConfigFfi(
                        // Bench-calibrated thread counts (0 falls back to
                        // the engine defaults inside Rust).
                        threads = registry.benchThreads.toUInt(),
                        threadsBatch = ModelRegistry.effectiveThreadsBatch(
                            registry.benchThreads,
                            registry.benchThreadsBatch,
                        ).toUInt(),
                        nCtx = engineConfig.contextTokens.toUInt(),
                        maxTokens = engineConfig.maxTokens.toUInt(),
                        temperature = engineConfig.temperature,
                    ),
                    callback = object : AskTokenCallback {
                        // Engine thread → the controller's lock-guarded
                        // accumulator; never block inside.
                        override fun onToken(piece: String): Boolean = pushToken(piece)
                    },
                )
            }
        } finally {
            // Review bug 4 (c): re-arm the 120 s idle unload after the
            // turn and hand the auto-process queue its drain back.
            processor.endAskTurn()
        }
    }

    /** Bounded honest wait behind in-flight capture processing
      *  (ADR-0109 §4, review bug 4): polls the processor's gate every
      *  [ASK_PROCESSING_WAIT_POLL_MS] up to [ASK_PROCESSING_WAIT_NANOS],
      *  reporting the busy state through [onBusyWait] and honouring
      *  [cancelFlag]; an exhausted wait throws an honest error instead
      *  of stacking a second engine on the same RAM/CPU.
      *  [CaptureProcessor.processingNoteId] is Compose state — read from
      *  this worker exactly like the indexer's busy gates (snapshot
      *  reads are thread-safe). */
    private fun awaitCaptureProcessingIdle(
        cancelFlag: () -> Boolean,
        onBusyWait: (Boolean) -> Unit,
    ): Boolean {
        val deadline = System.nanoTime() + ASK_PROCESSING_WAIT_NANOS
        var waiting = false
        try {
            while (processor.processingNoteId != null) {
                if (cancelFlag()) return false
                if (!waiting) {
                    waiting = true
                    onBusyWait(true)
                }
                if (System.nanoTime() >= deadline) {
                    throw IllegalStateException(
                        "Capture processing is still running — ask again once it finishes.",
                    )
                }
                Thread.sleep(ASK_PROCESSING_WAIT_POLL_MS)
            }
            // A stop that landed during the wait must not load an engine
            // for an answer that is already cancelled.
            return !cancelFlag()
        } finally {
            if (waiting) onBusyWait(false)
        }
    }

    /** ADR-0109 §5 budget: the Lite pack gets the Lite budget;
     *  Standard and the experimental Gemma bundle get the Standard one.
     *  The Lite gate rides [ModelRegistry.isReasoningAllowed] — the
     *  architecture rule forbids direct Lite-pack checks outside the
     *  registry. */
    private fun askContextBudget(
        engineConfig: EngineConfig,
        registry: ModelRegistry,
    ): Int = when {
        engineConfig.engine == InferenceEngine.LITERT_EXPERIMENTAL ->
            ASK_CONTEXT_CHARS_STANDARD
        !registry.isReasoningAllowed() -> ASK_CONTEXT_CHARS_LITE
        else -> ASK_CONTEXT_CHARS_STANDARD
    }
}
