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

import androidx.compose.foundation.layout.BoxScope

@Composable
internal fun BoxScope.ScaffoldBottomDock(
    destination: EssenciaDestination,
    tabSwipe: dev.essencia.mobile.components.TabSwipeState,
    searchActive: Boolean,
    onSearchActiveChange: (Boolean) -> Unit,
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
    closeSearchDock: () -> Unit,
    searchFocusRequester: FocusRequester,
    askMode: Boolean,
    onAskModeChange: (Boolean) -> Unit,
    askHasChat: Boolean,
    askGenerating: Boolean,
    askVaultController: AskVaultController,
    submitSearchAsAsk: () -> Unit,
    processor: dev.essencia.mobile.home.CaptureProcessor,
    handle: uniffi.essencia_core.CoreHandle?,
    orphanDrafts: List<File>,
    onClearOrphanDrafts: () -> Unit,
    onInspectorIdChange: (String?) -> Unit,
    onPendingInspectorSeekMsChange: (Long?) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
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
                onSelectAskMode = onAskModeChange,
                // Floating [New] pill (2026-12-30 Pass 1.6): only while
                // Ask Vault holds a chat; wipes the dock field and the
                // ephemeral session.
                showNewChat = askMode && askHasChat,
                onNewChat = {
                    onSearchQueryChange("")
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
            onSearchQueryChange = onSearchQueryChange,
            // The back arrow collapses the typing dock in both
            // modes and keeps the current mode (2026-12-24
            // handout): mode switching belongs to the switcher
            // above the dock.
            onCloseSearch = closeSearchDock,
            // Never clobbers askMode (2026-12-24 handout): the dock
            // opens in whichever mode the capsule shows — preserved
            // Ask Vault when inference was hot, Search otherwise.
            onActivateSearch = { onSearchActiveChange(true) },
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
                        onPendingInspectorSeekMsChange(null)
                        onInspectorIdChange(savedId)
                    },
                )
            }
            onClearOrphanDrafts()
        },
        onDiscardOrphanDrafts = {
            orphanDrafts.forEach { draft ->
                MeetingRecorderController.discardOrphanDraft(draft)
            }
            onClearOrphanDrafts()
        },
        onDismissOrphanDrafts = { onClearOrphanDrafts() },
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
