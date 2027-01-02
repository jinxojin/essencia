package dev.essencia.mobile.library

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridItemSpan
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.lazy.staggeredgrid.rememberLazyStaggeredGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.essencia.mobile.components.ADW_CARD_RADIUS
import dev.essencia.mobile.components.AdwBoxedList
import dev.essencia.mobile.components.AdwButton
import dev.essencia.mobile.components.AdwRowContainer
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCollapsingSection
import dev.essencia.mobile.components.EssenciaEmptyState
import dev.essencia.mobile.components.EssenciaPill
import dev.essencia.mobile.components.horizontalBleed
import dev.essencia.mobile.components.horizontalScrollEdgeFade
import dev.essencia.mobile.components.PicaMascotPose
import dev.essencia.mobile.components.rememberScrollCollapseState
import dev.essencia.mobile.capture.MeetingRecorderService
import dev.essencia.mobile.home.CaptureProcessor
import dev.essencia.mobile.theme.EssenciaIcons
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import dev.essencia.mobile.theme.UiIcon
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext
import uniffi.essencia_core.CaptureFfi
import uniffi.essencia_core.CollectionFfi
import java.io.File

/**
 * Library tab (desktop `library.rs`): kind-filter pills with counts
 * over a true two-column staggered masonry of desktop capture cards.
 * Tap a card to open the inspector sheet.
 */
internal fun toggleLibraryKindFilter(
    currentFilter: String?,
    tappedKind: String,
    otherFilterActive: Boolean,
): String? = if (!otherFilterActive && currentFilter == tappedKind) null else tappedKind

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(
    notes: List<CaptureFfi>,
    processor: CaptureProcessor,
    onOpenNote: (CaptureFfi) -> Unit,
    // Collections (ADR-0079): manual and smart collections filter
    // the grid (smart via core-derived memberships, smartMembers).
    // In the manage sheet smart collections stay listed as "auto"
    // (membership is derived, never stored or renamed/deleted here).
    collections: List<CollectionFfi> = emptyList(),
    // Derived smart memberships (collection id -> capture ids over
    // the whole workspace) so the Collections sub-tab can filter
    // smart collections too; manual membership rides collectionIds.
    smartMembers: Map<String, Set<String>> = emptyMap(),
    // Live member counts per collection over the whole workspace
    // (core `collectionMemberCounts`) — row readouts and the
    // browse-complete check below, never loaded-page counts.
    collectionCounts: Map<String, Int> = emptyMap(),
    onCreateCollection: (String) -> Unit = {},
    onRenameCollection: (CollectionFfi, String) -> Unit = { _, _ -> },
    onDeleteCollection: (CollectionFfi) -> Unit = {},
    // Share one collection as Markdown (2026-12-21): the Share pill in
    // the collections pill row opens CollectionShareSheet; the scaffold
    // supplies the core-rendered Markdown (the IO hop lives in the
    // sheet's preview producer, mirroring the capture share sheet).
    onShareCollectionMarkdown: (CollectionFfi) -> String? = { null },
    // Meeting entry (ADR-0111 Phase 1 Slice B): the secondary in-app
    // recording surface — opens the scaffold's TapeRecorderSheet.
    onOpenMeeting: () -> Unit = {},
    // Audio import entry (WS4B): opens the system document picker for
    // audio/* files and imports the selection as a tape.
    onImportAudio: () -> Unit = {},
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    val blobDir = remember { File(context.filesDir, "blobs") }
    // Shared with rememberCaptureBitmap's card decode (2026-12-23
    // smoothness handout): the lookahead prefetch warms the same
    // WebP thumbs the card frame loads.
    val thumbCacheDir = remember(context) { cardThumbCacheDir(context) }
    var filter by remember { mutableStateOf<String?>(null) }
    // Trash pill (2026-12-14): shows trashed captures in the same
    // grid; restore/delete-forever stays in Settings > Storage > Trash.
    var showTrash by remember { mutableStateOf(false) }
    // Meeting filter (ADR-0111 Slice 5): an inline pill in the top
    // filter row, mutually exclusive with All/kind/Collections/Trash.
    // Matches the invariant `meeting` tag (ADR-0111 §3) case-
    // insensitively; the workspace-wide count (processor
    // meetingNoteCount) drives the pill badge and the pagination
    // stop, never loaded-page counts.
    var showMeetings by remember { mutableStateOf(false) }
    // Collections sub-tab (2026-12-14): the second pill row lives
    // on the Collections pill (top row, between the kind pills and
    // Trash) instead of always showing under the kind row. With no
    // collection picked the sub-tab shows the collections LIST
    // (no captures); picking one opens its grid, and the pill tap
    // returns to the list. Leaving the sub-tab (or picking a
    // kind/All/Trash) clears collectionId.
    var showCollections by remember { mutableStateOf(false) }
    // Sheet states ride to [LibraryCollectionSheets] (Wave 2 split);
    // the *State handles below stay the single source of truth for
    // the delegated properties the screen body drives.
    val collectionIdState = remember { mutableStateOf<String?>(null) }
    var collectionId by collectionIdState
    val showCollectionSheetState = remember { mutableStateOf(false) }
    var showCollectionSheet by showCollectionSheetState
    val collectionNameState = remember { mutableStateOf("") }
    var collectionName by collectionNameState
    val pendingDeleteCollectionState = remember { mutableStateOf<CollectionFfi?>(null) }
    var pendingDeleteCollection by pendingDeleteCollectionState
    val pendingRenameCollectionState = remember { mutableStateOf<CollectionFfi?>(null) }
    var pendingRenameCollection by pendingRenameCollectionState
    val renameNameState = remember { mutableStateOf("") }
    var renameName by renameNameState
    // Long-press menu (2026-12-23 handout): a discoverable entry to
    // the same rename/delete actions the swipes fire. Manual rows
    // only; smart rows stay read-only.
    val menuCollectionState = remember { mutableStateOf<CollectionFfi?>(null) }
    var menuCollection by menuCollectionState
    // The collection whose Markdown share sheet is open (2026-12-21).
    val shareCollectionState = remember { mutableStateOf<CollectionFfi?>(null) }
    var shareCollection by shareCollectionState
    // System Back inside the Collections sub-tab (2026-12-22 bug):
    // walking back used to exit the app because no BackHandler owned
    // the sub-tab state. First Back leaves a picked collection (back
    // to the list), the next Back leaves the sub-tab. Open modal
    // sheets consume Back themselves (ModalBottomSheet), so they
    // always win first.
    BackHandler(enabled = showCollections && !showTrash) {
        if (collectionId != null) {
            collectionId = null
        } else {
            showCollections = false
        }
    }
    // Pill counts are workspace totals from the store (ADR-0076),
    // not counts of the pages loaded so far; fall back to the
    // loaded subset only before the first count load lands.
    val derivedCounts = remember(notes) { notes.groupingBy { it.kind }.eachCount() }
    val counts = processor.captureKindCounts.ifEmpty { derivedCounts }
    // Trash refresh fires only when entering the Trash view (2026-12-23
    // smoothness handout): mounting the tab no longer re-queries SQLite
    // on every swipe; the scaffold refreshes collections + trash once
    // per workspace open and per foreground resume.
    LaunchedEffect(showTrash) {
        if (showTrash) processor.refreshTrashedNotes()
    }
    val sourceNotes = if (showTrash) processor.trashedNotes else notes
    // Memoized derived state (2026-12-23 smoothness handout): the
    // filter, the pill rows, and the pill totals are pure functions
    // of these inputs, so a scroll frame never re-runs them.
    val filtered = remember(sourceNotes, filter, collectionId, smartMembers, showMeetings) {
        sourceNotes.filter { note ->
            (!showMeetings || isTapeNote(note)) &&
                (filter == null || note.kind == filter) &&
                (collectionId == null ||
                    note.collectionIds.contains(collectionId) ||
                    smartMembers[collectionId]?.contains(note.id) == true)
        }
    }
    val sortedKindCounts = remember(counts) { counts.entries.sortedBy { it.key } }
    // Counts come straight from the workspace query; no "All" pill exists.
    // Browse completeness (2026-12-21 parity review): once the
    // picked collection's workspace-wide member count is known and
    // matched, stop paging — older members no longer hide behind
    // endless loading, and the workspace is not drained once every
    // member is on screen.
    val membersComplete = collectionMembersComplete(
        collectionId = collectionId,
        expectedCount = collectionId?.let { collectionCounts[it] },
        loadedMatches = filtered.size,
    )
    // Meeting-filter browse completeness (ADR-0111 Slice 5): the
    // loaded pages hold every meeting capture once the workspace-wide
    // tag count is known and matched — paging stops there and never
    // relies solely on loaded pages. An unknown count (first load not
    // landed) stays incomplete.
    val meetingsCompleteNow = showMeetings &&
        tapesComplete(processor.meetingNoteCount, filtered.size)
    val browseComplete = membersComplete || meetingsCompleteNow

    // Infinite scroll (ADR-0076): fetch the next page when the
    // last visible card nears the end of the loaded filtered list.
    // The keys cover every state that can un-stick paging (2026-12-21
    // sparse-filter fix): a page that adds no filter matches leaves
    // the visible index unchanged, so the scroll flow alone never
    // re-fires — keying on the load lifecycle flags restarts this
    // effect and snapshotFlow re-emits its current value immediately.
    val gridState = rememberLazyStaggeredGridState()
    LaunchedEffect(
        gridState, filtered.size, notes.size, showTrash, showMeetings,
        browseComplete, processor.hasMoreNotes, processor.loadingMoreNotes,
    ) {
        snapshotFlow {
            gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index
        }.collect { last ->
            if (shouldLoadMoreOnVisible(last, filtered.size, showTrash, browseComplete) &&
                processor.hasMoreNotes && !processor.loadingMoreNotes
            ) {
                processor.loadMoreNotes()
            }
        }
    }
    // Filter pills collapse scroll-linked (2026-12-14): the
    // header height tracks scroll offset 1:1, reclaiming the
    // pinned space for cards as the grid scrolls down. The
    // fraction is a FloatState read only in layout/draw
    // (2026-12-23 handout): zero recompositions per frame.
    val filterScrollState = rememberScrollState()
    val pillsCollapse = rememberScrollCollapseState(
        firstVisibleItemIndex = { gridState.firstVisibleItemIndex },
        firstVisibleItemScrollOffset = { gridState.firstVisibleItemScrollOffset },
    )
    // 60-second clock for the card stamps (2026-12-23 handout): the
    // "<24h" window only needs minute-granularity freshness, and a
    // stable `now` lets Compose skip unchanged cards while the grid
    // scrolls instead of re-parsing every date per frame.
    var cardNow by remember { mutableStateOf(java.time.Instant.now()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(60_000L)
            cardNow = java.time.Instant.now()
        }
    }
    // Stable card-open callback (2026-12-23 handout): the lambda the
    // grid captures never changes identity across recompositions.
    val currentOnOpenNote by rememberUpdatedState(onOpenNote)
    // Lookahead prefetch (2026-12-23 handout): warm the card thumbs
    // six items past the last visible one. collectLatest cancels
    // stale mid-list work the moment a fast fling moves the target.
    LaunchedEffect(gridState, filtered, thumbCacheDir) {
        snapshotFlow {
            gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index
        }.distinctUntilChanged().collectLatest { last ->
            if (last == null) return@collectLatest
            ((last + 1)..(last + 6)).filter { it in filtered.indices }
                .forEach { idx ->
                    val asset = filtered[idx].imageAsset ?: return@forEach
                    val thumbFile = File(blobDir, asset)
                    withContext(Dispatchers.IO) {
                        prefetchCardBitmap(thumbFile, thumbCacheDir)
                    }
                }
        }
    }
    // A filter matching nothing loaded yet may still match older
    // pages: keep loading until it matches or the workspace ends.
    LaunchedEffect(
        filter, collectionId, showTrash, showMeetings, notes.size,
        browseComplete, processor.hasMoreNotes, processor.loadingMoreNotes,
    ) {
        if (!showTrash && !browseComplete && filtered.isEmpty() &&
            processor.hasMoreNotes && !processor.loadingMoreNotes
        ) {
            processor.loadMoreNotes()
        }
    }
    // Meeting session readout for the floating Record a meeting/Open
    // meeting button (ADR-0111 Slice 5): a bounded 1 s tick ONLY while
    // the Meeting filter view is open — the effect dies with the view,
    // mirroring TapeRecorderSheet's open-scoped tick; nothing polls
    // idle.
    var meetingSessionActive by remember {
        mutableStateOf(MeetingRecorderService.isSessionActive())
    }
    LaunchedEffect(showMeetings) {
        if (!showMeetings) return@LaunchedEffect
        while (true) {
            delay(1_000)
            val active = MeetingRecorderService.isSessionActive()
            if (active != meetingSessionActive) meetingSessionActive = active
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
    Column(modifier = Modifier.fillMaxSize()) {
        // No LIBRARY title header (ADR-0018): the dock tab names the
        // screen; the filter row is the first thing on show.
        EssenciaCollapsingSection(fraction = { pillsCollapse.floatValue }) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalBleed(EssenciaSpacing.md)
                    .horizontalScrollEdgeFade(filterScrollState)
                    .horizontalScroll(filterScrollState)
                    .padding(horizontal = EssenciaSpacing.md),
                horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
            ) {
                sortedKindCounts.forEach { (kind, count) ->
                    EssenciaPill(
                        label = captureKindTitle(kind),
                        count = count,
                        selected = !showTrash && !showCollections && !showMeetings &&
                            filter == kind,
                        onClick = {
                            filter = toggleLibraryKindFilter(
                                currentFilter = filter,
                                tappedKind = kind,
                                otherFilterActive = showTrash || showCollections || showMeetings,
                            )
                            showTrash = false
                            showCollections = false
                            showMeetings = false
                            collectionId = null
                        },
                        compact = true,
                    )
                }
                // Tape filter (ADR-0111 Slice 5, Tape Mode slice 3
                // rebrand): inline in the top row between the kind pills
                // and Collections; the workspace-wide tag count (both
                // `tape` and legacy `meeting` spellings) rides the badge,
                // and the floating Record/Open button below starts or
                // reopens the session.
                EssenciaPill(
                    label = "Tape",
                    count = processor.meetingNoteCount,
                    selected = showMeetings,
                    onClick = {
                        showMeetings = !showMeetings
                        if (showMeetings) {
                            filter = null
                            showTrash = false
                            showCollections = false
                            collectionId = null
                        }
                    },
                    compact = true,
                )
                EssenciaPill(
                    label = "Collections",
                    count = collections.size,
                    selected = showCollections,
                    onClick = {
                        // Enter sub-tab -> list view; tap again with
                        // a collection open -> back to the list;
                        // tap again at the list -> leave sub-tab.
                        when {
                            !showCollections -> {
                                showCollections = true
                                showTrash = false
                                showMeetings = false
                                filter = null
                                collectionId = null
                            }
                            collectionId != null -> collectionId = null
                            else -> showCollections = false
                        }
                    },
                    compact = true,
                )
                EssenciaPill(
                    label = "Trash",
                    count = processor.trashedNotes.size,
                    selected = showTrash,
                    onClick = {
                        showTrash = !showTrash
                        if (showTrash) {
                            filter = null
                            collectionId = null
                            showCollections = false
                            showMeetings = false
                        }
                    },
                    compact = true,
                )
            }
            // The second pill row (collection toggle pills + Share +
            // New) was removed 2026-12-22 per maintainer request: the
            // Collections list rows (tap = open) and the floating New
            // button already cover browsing and creation, so the
            // toggle row was redundant chrome. Share (field-reported
            // 2026-12-22: the top-row pill was not visible) moved to
            // a floating button above the dock — same slot as New,
            // shown only while a collection is picked.
            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        }
        if (showCollections && !showTrash && collectionId == null) {
            // Collections LIST view (2026-12-14): the sub-tab shows
            // only the collections — no captures — until one is
            // picked. Tap a row to open its grid; the Collections
            // pill then returns here. (Field-reported: showing all
            // captures first read as the pill doing nothing.)
            // Manual rows are swipe-to-act (2026-12-14): swipe
            // right = Rename, left = Delete, both snap back and
            // open their confirm/edit sheets (no Manage mode, no
            // inline buttons). Smart rows stay read-only auto and
            // are not swipeable (membership is derived).
            if (collections.isEmpty()) {
                EssenciaEmptyState(
                    title = "No collections yet",
                    body = "Tap New below to create one.",
                    mascot = PicaMascotPose.Library,
                )
            } else {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                ) {
                    collections.forEach { collection ->
                        key(collection.id) {
                            // Swipe-to-act state: confirmValueChange
                            // always returns false, so the row snaps
                            // back after firing — the rename/delete
                            // sheets own the actual action (delete
                            // behind its confirm sheet, never direct).
                            val swipeState = rememberSwipeToDismissBoxState(
                                confirmValueChange = { value ->
                                    when (value) {
                                        SwipeToDismissBoxValue.StartToEnd -> {
                                            renameName = collection.name
                                            pendingRenameCollection = collection
                                        }
                                        SwipeToDismissBoxValue.EndToStart -> {
                                            pendingDeleteCollection = collection
                                        }
                                        SwipeToDismissBoxValue.Settled -> Unit
                                    }
                                    false
                                },
                                positionalThreshold = { total -> total * 0.35f },
                            )
                            SwipeToDismissBox(
                                state = swipeState,
                                enableDismissFromStartToEnd =
                                    collection.kind != "smart",
                                enableDismissFromEndToStart =
                                    collection.kind != "smart",
                                backgroundContent = {
                                    val direction = swipeState.dismissDirection
                                    if (direction != null) {
                                        val renameReveal =
                                            direction ==
                                                SwipeToDismissBoxValue.StartToEnd
                                        Box(
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .clip(
                                                    RoundedCornerShape(
                                                        ADW_CARD_RADIUS,
                                                    ),
                                                )
                                                .background(
                                                    if (renameReveal) {
                                                        colors.highlightFill
                                                    } else {
                                                        colors.error
                                                    },
                                                )
                                                .padding(
                                                    horizontal = EssenciaSpacing.md,
                                                ),
                                            contentAlignment =
                                                if (renameReveal) {
                                                    Alignment.CenterStart
                                                } else {
                                                    Alignment.CenterEnd
                                                },
                                        ) {
                                            Text(
                                                text = if (renameReveal) {
                                                    "Rename"
                                                } else {
                                                    "Delete"
                                                },
                                                color = if (renameReveal) {
                                                    colors.highlightInk
                                                } else {
                                                    colors.background
                                                },
                                                fontSize = EssenciaTypeSizes.body,
                                                fontWeight = FontWeight.SemiBold,
                                            )
                                        }
                                    }
                                },
                            ) {
                                AdwBoxedList {
                                    @OptIn(ExperimentalFoundationApi::class)
                                    AdwRowContainer(
                                        modifier = Modifier
                                            .semantics {
                                                contentDescription =
                                                    "Open collection ${collection.name}"
                                            }
                                            // Long-press opens the menu
                                            // (2026-12-23 handout); the
                                            // swipes above keep the same
                                            // actions. Smart rows have
                                            // nothing to manage.
                                            .combinedClickable(
                                                onClick = {
                                                    collectionId = collection.id
                                                },
                                                onLongClick = if (collection.kind != "smart") {
                                                    { menuCollection = collection }
                                                } else null,
                                            ),
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(
                                                EssenciaSpacing.sm,
                                            ),
                                        ) {
                                            Text(
                                                text = collection.name,
                                                color = colors.textPrimary,
                                                fontSize = EssenciaTypeSizes.body,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f),
                                            )
                                            // Live member count (desktop row
                                            // parity): workspace-wide from
                                            // core, tabular mono; hidden
                                            // only before the first count
                                            // load lands.
                                            collectionCounts[collection.id]?.let { count ->
                                                Text(
                                                    text = "$count",
                                                    color = colors.textSecondary,
                                                    fontSize = EssenciaTypeSizes.caption,
                                                    fontFamily = FontFamily.Monospace,
                                                    style = TextStyle(
                                                        fontFeatureSettings = "tnum",
                                                    ),
                                                )
                                            }
                                            if (collection.kind == "smart") {
                                                Text(
                                                    text = "auto",
                                                    color = colors.textSecondary,
                                                    fontSize = EssenciaTypeSizes.caption,
                                                    fontFamily = FontFamily.Monospace,
                                                )
                                            }
                                            Icon(
                                                painter = EssenciaIcons.painter(UiIcon.ChevronRight),
                                                contentDescription = null,
                                                tint = colors.textMuted,
                                                modifier = Modifier.size(18.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    // Quiet discoverability hint (2026-12-23 handout):
                    // names the two swipe directions and the long-press
                    // menu once, under the manual rows.
                    if (collections.any { it.kind != "smart" }) {
                        Text(
                            text = "Swipe or long-press a collection to rename or delete.",
                            color = colors.textMuted,
                            fontSize = EssenciaTypeSizes.caption,
                            modifier = Modifier.padding(top = EssenciaSpacing.xs),
                        )
                    }
                    // Bottom clearance for the floating dock plus
                    // the floating New button above it.
                    Spacer(
                        modifier = Modifier.height(
                            EssenciaSpacing.xxxl +
                                EssenciaSpacing.xxl +
                                EssenciaSpacing.xl,
                        ),
                    )
                }
            }
        } else if (filtered.isEmpty()) {
            val pickedCollection = collections.firstOrNull { it.id == collectionId }
            EssenciaEmptyState(
                title = when {
                    showTrash -> "Trash is empty"
                    showMeetings -> "No tapes yet"
                    collectionId != null -> "Nothing in this collection"
                    filter == null -> "No captures yet"
                    else -> "No captures of this kind"
                },
                // Per-kind guidance (desktop parity): smart members
                // arrive via the rule, manual members via the
                // capture inspector's collection pills. The tape
                // view points at its floating Record button.
                body = when {
                    showTrash -> "Trashed notes are kept for 30 days in " +
                        "Settings → Storage → Trash."
                    showMeetings -> "Tap Start tape below."
                    pickedCollection?.kind == "smart" ->
                        "Captures matching the rule appear here automatically."
                    collectionId != null ->
                        "Toggle membership from a capture's inspector."
                    else -> "Switch the filter or capture something new."
                },
                mascot = if (showTrash) PicaMascotPose.Trash else PicaMascotPose.Library,
            )
            if (!showTrash && !showMeetings && collectionId == null && filter != null) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                AdwButton(
                    label = "Show all",
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                    variant = EssenciaButtonVariant.Secondary,
                    onClick = { filter = null },
                )
            }
            if (!showTrash && !browseComplete &&
                processor.hasMoreNotes && notes.isNotEmpty()
            ) {
                AdwButton(
                    // Constant label (essencia-design-eng): busy = disabled.
                    modifier = Modifier.fillMaxWidth(),
                    label = "Load more",
                    enabled = !processor.loadingMoreNotes,
                    variant = EssenciaButtonVariant.Secondary,
                    onClick = { processor.loadMoreNotes() },
                )
            }
        } else {
            LazyVerticalStaggeredGrid(
                state = gridState,
                columns = StaggeredGridCells.Fixed(2),
                modifier = Modifier.weight(1f),
                // Bottom clearance for the floating dock overlay (ADR-0015)
                // plus the floating meeting Record/Open button in the
                // Meeting filter view (ADR-0111 Slice 5): xxxl + lg is
                // the button's own bottom inset, xxl clears its height.
                contentPadding = PaddingValues(
                    bottom = if (showMeetings) {
                        EssenciaSpacing.xxxl + EssenciaSpacing.lg + EssenciaSpacing.xxl
                    } else {
                        EssenciaSpacing.xxxl + EssenciaSpacing.xl
                    },
                ),
                horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                verticalItemSpacing = EssenciaSpacing.sm,
            ) {
                // contentType splits image vs text cards (2026-12-23
                // handout): the grid keeps both sub-tree shapes alive
                // instead of tearing down and rebuilding per item.
                items(
                    filtered,
                    key = { it.id },
                    contentType = { if (it.imageAsset != null) "image" else "text" },
                ) { note ->
                    val imageFile = remember(note.imageAsset, blobDir) {
                        note.imageAsset?.let { File(blobDir, it) }
                    }
                    val onClick = remember(note) { { currentOnOpenNote(note) } }
                    DesktopCaptureCard(
                        note = note,
                        processing = processor.processingNoteId == note.id,
                        imageFile = imageFile,
                        onClick = onClick,
                        now = cardNow,
                    )
                }
                if (processor.loadingMoreNotes) {
                    item(span = StaggeredGridItemSpan.FullLine, key = "load-more") {
                        Text(
                            text = "Loading more…",
                            color = colors.textSecondary,
                            fontSize = EssenciaTypeSizes.caption,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.padding(EssenciaSpacing.md),
                        )
                    }
                }
            }
        }
    }
        // Floating New above the dock (2026-12-14), shown only in
        // the Collections list view: opens the create-only New
        // sheet. (The Manage toggle that revealed inline row
        // buttons was removed the same day — swipe-to-act on the
        // rows replaced it.) Bottom inset clears the 80dp dock
        // (xxxl+md) plus an lg gap.
        if (showCollections && !showTrash && collectionId == null) {
            AdwButton(
                label = "New",
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(
                        bottom = EssenciaSpacing.xxxl + EssenciaSpacing.lg,
                    ),
                variant = EssenciaButtonVariant.Secondary,
                onClick = { showCollectionSheet = true },
            )
        }
        // Floating Share above the dock (2026-12-22 field report):
        // the same slot New occupies in the list view, shown while a
        // collection is picked — opens its Markdown share sheet.
        if (showCollections && !showTrash && collectionId != null) {
            collections.firstOrNull { it.id == collectionId }?.let { picked ->
                AdwButton(
                    label = "Share",
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(
                            bottom = EssenciaSpacing.xxxl + EssenciaSpacing.lg,
                        ),
                    variant = EssenciaButtonVariant.Secondary,
                    onClick = { shareCollection = picked },
                )
            }
        }
        // Floating tape entry (ADR-0111 Slice 5, Tape Mode slice 3
        // rebrand; 2026-12-28 on-device handout): shown while the Tape
        // filter view is open — "Open tape" when a session is live (the
        // sheet reopens onto it), "Start tape" when idle (the tap
        // autostarts a session the moment the sheet opens). Both land
        // on onOpenMeeting; the sheet owns the Save/Discard chrome, so
        // the single Execute budget lives there, never here. Bottom
        // inset clears the dock (xxxl) plus an lg gap, mirroring
        // New/Share.
        if (showMeetings) {
            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(horizontal = EssenciaSpacing.md)
                    .padding(bottom = EssenciaSpacing.xxxl + EssenciaSpacing.lg),
                horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
            ) {
                AdwButton(
                    label = if (meetingSessionActive) "Open tape" else "Start tape",
                    modifier = Modifier.weight(1f),
                    variant = EssenciaButtonVariant.Secondary,
                    onClick = onOpenMeeting,
                )
                AdwButton(
                    label = "Import audio",
                    modifier = Modifier.weight(1f),
                    variant = EssenciaButtonVariant.Secondary,
                    onClick = onImportAudio,
                )
            }
        }
    }

    // Collections management sheets (ADR-0079): create/delete/rename
    // + Markdown share live in [LibraryCollectionSheets] (Wave 2
    // split). The floating New/Share buttons above open them; row
    // swipe actions seed the delete/rename states.
    LibraryCollectionSheets(
        showCollectionSheetState = showCollectionSheetState,
        collectionNameState = collectionNameState,
        onCreateCollection = onCreateCollection,
        pendingDeleteCollectionState = pendingDeleteCollectionState,
        onDeleteCollection = onDeleteCollection,
        collectionIdState = collectionIdState,
        pendingRenameCollectionState = pendingRenameCollectionState,
        renameNameState = renameNameState,
        onRenameCollection = onRenameCollection,
        shareCollectionState = shareCollectionState,
        onShareCollectionMarkdown = onShareCollectionMarkdown,
        menuCollectionState = menuCollectionState,
    )
}

/**
 * Collection-browse completeness (2026-12-21 parity review): the
 * loaded pages hold every member of the picked collection once its
 * workspace-wide member count is known and matched — paging stops
 * there instead of draining the workspace. An unknown count (first
 * load not landed) stays incomplete so filtering never settles on
 * the first loaded page only.
 */
internal fun collectionMembersComplete(
    collectionId: String?,
    expectedCount: Int?,
    loadedMatches: Int,
): Boolean = collectionId != null &&
    expectedCount != null &&
    loadedMatches >= expectedCount

/**
 * Tape-filter membership (ADR-0111 §3, Tape Mode slice 3): true when
 * [note] carries the invariant tag — canonical `tape` or legacy
 * `meeting`, case-insensitive so the display filter matches the store's
 * normalized (lowercased) tags either way. Pure — unit-tested.
 */
internal fun isTapeNote(note: CaptureFfi): Boolean =
    note.tags.any { it.equals("tape", ignoreCase = true) ||
        it.equals("meeting", ignoreCase = true) }

/**
 * Meeting-filter browse completeness (ADR-0111 Slice 5): the loaded
 * pages hold every meeting capture once the workspace-wide tag count
 * is known and matched — paging stops there instead of draining the
 * workspace. An unknown count (first load not landed) stays incomplete
 * so the filter never settles on the first loaded page only. Pure —
 * unit-tested.
 */
internal fun tapesComplete(expectedCount: Int?, loadedMatches: Int): Boolean =
    expectedCount != null && loadedMatches >= expectedCount

/**
 * Infinite-scroll trigger over the filtered grid (2026-12-21 stall
 * fix): fire when the last visible card is within the 6-item tail
 * window of the loaded filtered list. Never in Trash, never once the
 * picked collection is complete, and never on an empty list (the
 * empty-state loader owns that case) or with nothing visible yet.
 */
internal fun shouldLoadMoreOnVisible(
    lastVisibleIndex: Int?,
    filteredCount: Int,
    showTrash: Boolean,
    membersComplete: Boolean,
): Boolean = !showTrash && !membersComplete && filteredCount > 0 &&
    lastVisibleIndex != null && lastVisibleIndex >= filteredCount - 6
