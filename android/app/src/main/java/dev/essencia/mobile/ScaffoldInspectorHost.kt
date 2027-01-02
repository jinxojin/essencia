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


@Composable
internal fun ScaffoldInspectorHost(
    inspectorId: String?,
    onInspectorIdChange: (String?) -> Unit,
    notes: List<uniffi.essencia_core.CaptureFfi>,
    handle: uniffi.essencia_core.CoreHandle?,
    transport: uniffi.essencia_mobile.TransportHandle?,
    inspectorState: InspectorState,
    modelsController: ModelsController,
    processor: dev.essencia.mobile.home.CaptureProcessor,
    session: WorkspaceSession,
    askBackend: CoreAskVaultBackend,
    askVaultController: AskVaultController,
    askGenerating: Boolean,
    inspectorQueuedIds: Set<String>,
    inspectorProcessingStage: dev.essencia.mobile.home.ProcessingStage?,
    pendingInspectorSeekMs: Long?,
    onPendingInspectorSeekMsChange: (Long?) -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onDestinationChange: (EssenciaDestination) -> Unit,
    onAskModeChange: (Boolean) -> Unit,
    onSearchActiveChange: (Boolean) -> Unit,
    onSettingsPageNameChange: (String?) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
        // Inspector resolution (ADR-0076) + parity context (ADR-0086):
    // the fetch/edit bodies live in InspectorState (Pass 3); these
    // effects are the composition hooks.
    LaunchedEffect(inspectorId, notes, handle, inspectorState) {
        inspectorState.resolveNote(inspectorId, notes, handle)
        if (inspectorState.fetchedNote?.takeIf { it.id == inspectorId } == null) {
            onPendingInspectorSeekMsChange(null)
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
                onPendingInspectorSeekMsChange(null)
                onInspectorIdChange(null)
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
                onPendingInspectorSeekMsChange(null)
                onInspectorIdChange(null)
                AppToasts.notify(
                    context = context,
                    text = "Restored from Trash.",
                    showCopy = false,
                )
            },
            onDeleteForever = {
                processor.deleteCaptureForever(inspectorNote)
                onPendingInspectorSeekMsChange(null)
                onInspectorIdChange(null)
            },
            onClose = {
                onPendingInspectorSeekMsChange(null)
                onInspectorIdChange(null)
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
            onInitialSeekConsumed = { onPendingInspectorSeekMsChange(null) },
            tapeAskBackend = askBackend,
            // Ask Vault handoff (2026-12-30 Pass 1.3): seed the
            // vault session with the tape's carried conversation
            // (turns, seek anchor, draft); the inspector closes
            // first (never auto-submit).
            onOpenInAskVault = { handoff ->
                askVaultController.seedFromTapeConversation(handoff)
                onPendingInspectorSeekMsChange(null)
                onInspectorIdChange(null)
                onSearchQueryChange(handoff.draftQuestion.trim())
                onDestinationChange(EssenciaDestination.Search)
                onAskModeChange(true)
                onSearchActiveChange(true)
            },
            onOpenLocalModels = {
                // Settings > Local Models (same CTA as the vault's
                // no-model state, ADR-0109 §5); close the sheet first.
                onPendingInspectorSeekMsChange(null)
                onInspectorIdChange(null)
                onDestinationChange(EssenciaDestination.Settings)
                onSettingsPageNameChange(SettingsPage.LocalModels.name)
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
                onPendingInspectorSeekMsChange(null)
                onInspectorIdChange(it)
            },
            onSaveEdit = { title, body ->
                inspectorState.saveEdit(inspectorNote, title, body, handle)
            },
            onTagClick = { tag ->
                onPendingInspectorSeekMsChange(null)
                onInspectorIdChange(null)
                onSearchQueryChange(tag)
                onDestinationChange(EssenciaDestination.Search)
                onSearchActiveChange(true)
                // A tag is a Find query: never carry an Ask-mode
                // dock session into it.
                onAskModeChange(false)
            },
        )
    }
}
