package dev.essencia.mobile.library

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridItemSpan
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.lazy.staggeredgrid.rememberLazyStaggeredGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaCollapsingSection
import dev.essencia.mobile.components.EssenciaEmptyState
import dev.essencia.mobile.components.EssenciaModalSheet
import dev.essencia.mobile.components.EssenciaPill
import dev.essencia.mobile.components.rememberScrollCollapseFraction
import dev.essencia.mobile.components.EssenciaTextField
import dev.essencia.mobile.home.CaptureProcessor
import dev.essencia.mobile.theme.EssenciaRadius
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import uniffi.essencia_core.CaptureFfi
import uniffi.essencia_core.CollectionFfi
import java.io.File

/**
 * Library tab (desktop `library.rs`): kind-filter pills with counts
 * over a true two-column staggered masonry of desktop capture cards.
 * Tap a card to open the inspector sheet.
 */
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
    onCreateCollection: (String) -> Unit = {},
    onRenameCollection: (CollectionFfi, String) -> Unit = { _, _ -> },
    onDeleteCollection: (CollectionFfi) -> Unit = {},
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    val blobDir = remember { File(context.filesDir, "blobs") }
    var filter by remember { mutableStateOf<String?>(null) }
    // Trash pill (2026-12-14): shows trashed captures in the same
    // grid; restore/delete-forever stays in Settings > Storage > Trash.
    var showTrash by remember { mutableStateOf(false) }
    // Collections sub-tab (2026-12-14): the second pill row lives
    // on the Collections pill (top row, between the kind pills and
    // Trash) instead of always showing under the kind row. With no
    // collection picked the sub-tab shows the collections LIST
    // (no captures); picking one opens its grid, and the pill tap
    // returns to the list. Leaving the sub-tab (or picking a
    // kind/All/Trash) clears collectionId.
    var showCollections by remember { mutableStateOf(false) }
    var collectionId by remember { mutableStateOf<String?>(null) }
    var showCollectionSheet by remember { mutableStateOf(false) }
    var collectionName by remember { mutableStateOf("") }
    var pendingDeleteCollection by remember { mutableStateOf<CollectionFfi?>(null) }
    var pendingRenameCollection by remember { mutableStateOf<CollectionFfi?>(null) }
    var renameName by remember { mutableStateOf("") }
    // Pill counts are workspace totals from the store (ADR-0076),
    // not counts of the pages loaded so far; fall back to the
    // loaded subset only before the first count load lands.
    val derivedCounts = remember(notes) { notes.groupingBy { it.kind }.eachCount() }
    val counts = processor.captureKindCounts.ifEmpty { derivedCounts }
    LaunchedEffect(Unit) { processor.refreshTrashedNotes() }
    val sourceNotes = if (showTrash) processor.trashedNotes else notes
    val filtered = sourceNotes.filter { note ->
        (filter == null || note.kind == filter) &&
            (collectionId == null ||
                note.collectionIds.contains(collectionId) ||
                smartMembers[collectionId]?.contains(note.id) == true)
    }

    // Infinite scroll (ADR-0076): fetch the next page when the
    // last visible card nears the end of the loaded filtered list.
    val gridState = rememberLazyStaggeredGridState()
    LaunchedEffect(gridState, filtered.size) {
        snapshotFlow {
            gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
        }.collect { last ->
            if (!showTrash && filtered.isNotEmpty() && last >= filtered.size - 6) {
                processor.loadMoreNotes()
            }
        }
    }
    // Filter pills collapse scroll-linked (2026-12-14): the
    // header height tracks scroll offset 1:1, reclaiming the
    // pinned space for cards as the grid scrolls down.
    val pillsFraction = rememberScrollCollapseFraction(
        firstVisibleItemIndex = { gridState.firstVisibleItemIndex },
        firstVisibleItemScrollOffset = { gridState.firstVisibleItemScrollOffset },
    )
    // A filter matching nothing loaded yet may still match older
    // pages: keep loading until it matches or the workspace ends.
    LaunchedEffect(filter, collectionId, showTrash, notes.size, processor.hasMoreNotes, processor.loadingMoreNotes) {
        if (!showTrash && filtered.isEmpty() && processor.hasMoreNotes && !processor.loadingMoreNotes) {
            processor.loadMoreNotes()
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
    Column(modifier = Modifier.fillMaxSize()) {
        // No LIBRARY title header (ADR-0018): the dock tab names the
        // screen; the filter row is the first thing on show.
        EssenciaCollapsingSection(fraction = pillsFraction) {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
            ) {
                EssenciaPill(
                    label = "All",
                    count = counts.values.sum(),
                    selected = filter == null && !showTrash && !showCollections,
                    onClick = {
                        filter = null
                        showTrash = false
                        showCollections = false
                        collectionId = null
                    },
                    compact = true,
                )
                counts.entries.sortedBy { it.key }.forEach { (kind, count) ->
                    EssenciaPill(
                        label = captureKindTitle(kind),
                        count = count,
                        selected = !showTrash && !showCollections && filter == kind,
                        onClick = {
                            filter = kind
                            showTrash = false
                            showCollections = false
                            collectionId = null
                        },
                        compact = true,
                    )
                }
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
                        }
                    },
                    compact = true,
                )
            }
            // Collections sub-tab row (ADR-0079, moved 2026-12-14):
            // ALL collections as toggle pills — manual filter by
            // stored membership, smart by derived memberships
            // (smartMembers) — name only (member counts would
            // describe loaded pages, not the workspace), plus the
            // create/manage pill. Shown only while the Collections
            // sub-tab is active; hidden in Trash view.
            if (showCollections && !showTrash) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                ) {
                    collections.forEach { collection ->
                        EssenciaPill(
                            label = collection.name,
                            selected = collectionId == collection.id,
                            onClick = {
                                collectionId =
                                    if (collectionId == collection.id) null else collection.id
                            },
                            compact = true,
                        )
                    }
                    EssenciaPill(
                        label = "New collection",
                        selected = false,
                        onClick = { showCollectionSheet = true },
                        compact = true,
                    )
                }
            }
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
                                                        EssenciaRadius.medium,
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
                                EssenciaCard(padding = EssenciaSpacing.md) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .semantics {
                                                contentDescription =
                                                    "Open collection ${collection.name}"
                                            }
                                            .clickable {
                                                collectionId = collection.id
                                            },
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
                                        if (collection.kind == "smart") {
                                            Text(
                                                text = "auto",
                                                color = colors.textSecondary,
                                                fontSize = EssenciaTypeSizes.caption,
                                                fontFamily = FontFamily.Monospace,
                                            )
                                        }
                                    }
                                }
                            }
                        }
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
            EssenciaEmptyState(
                title = when {
                    showTrash -> "Trash is empty"
                    collectionId != null -> "Nothing in this collection"
                    filter == null -> "No captures yet"
                    else -> "No captures of this kind"
                },
                body = if (showTrash) {
                    "Trashed notes are kept for 30 days in " +
                        "Settings → Storage → Trash."
                } else {
                    "Switch the filter or capture something new."
                },
            )
            if (!showTrash && processor.hasMoreNotes && notes.isNotEmpty()) {
                EssenciaButton(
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
                // Bottom clearance for the floating dock overlay (ADR-0015).
                contentPadding = PaddingValues(
                    bottom = EssenciaSpacing.xxxl + EssenciaSpacing.xl,
                ),
                horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                verticalItemSpacing = EssenciaSpacing.sm,
            ) {
                items(filtered, key = { it.id }) { note ->
                    DesktopCaptureCard(
                        note = note,
                        processing = processor.processingNoteId == note.id,
                        imageFile = note.imageAsset?.let { File(blobDir, it) },
                        onClick = { onOpenNote(note) },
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
            EssenciaButton(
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
    }

    // New collection (ADR-0079): CREATE-ONLY sheet (2026-12-14) —
    // name field + create. Rename/delete live on the collections
    // list rows as swipe actions, not in this sheet.
    if (showCollectionSheet) {
        EssenciaModalSheet(onDismiss = { showCollectionSheet = false }) {
            Text(
                "New collection",
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaTextField(
                value = collectionName,
                onValueChange = { collectionName = it },
                placeholder = "Collection name",
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            EssenciaButton(
                label = "Create collection",
                variant = EssenciaButtonVariant.Primary,
                enabled = collectionName.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    onCreateCollection(collectionName.trim())
                    collectionName = ""
                    showCollectionSheet = false
                },
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        }
    }

    pendingDeleteCollection?.let { collection ->
        EssenciaModalSheet(onDismiss = { pendingDeleteCollection = null }) {
            Text(
                "Delete collection?",
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Text(
                "\"${collection.name}\" will stop listing. Its captures stay " +
                    "in your library untouched.",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
            ) {
                EssenciaButton(
                    modifier = Modifier.weight(1f),
                    label = "Cancel",
                    variant = EssenciaButtonVariant.Secondary,
                    onClick = { pendingDeleteCollection = null },
                )
                EssenciaButton(
                    modifier = Modifier.weight(1f),
                    label = "Delete collection",
                    variant = EssenciaButtonVariant.Destructive,
                    onClick = {
                        onDeleteCollection(collection)
                        if (collectionId == collection.id) collectionId = null
                        pendingDeleteCollection = null
                        showCollectionSheet = false
                    },
                )
            }
        }
    }

    // Rename (2026-12-14): seeded with the current name; Save is
    // enabled only for a non-blank, changed name. Core trims again
    // and rejects blank. The manage sheet stays open underneath so
    // the renamed row is visible once collections reload.
    pendingRenameCollection?.let { collection ->
        EssenciaModalSheet(onDismiss = { pendingRenameCollection = null }) {
            Text(
                "Rename collection",
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaTextField(
                value = renameName,
                onValueChange = { renameName = it },
                placeholder = "Collection name",
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
            ) {
                EssenciaButton(
                    modifier = Modifier.weight(1f),
                    label = "Cancel",
                    variant = EssenciaButtonVariant.Secondary,
                    onClick = { pendingRenameCollection = null },
                )
                EssenciaButton(
                    modifier = Modifier.weight(1f),
                    label = "Save name",
                    variant = EssenciaButtonVariant.Primary,
                    enabled = renameName.isNotBlank() &&
                        renameName.trim() != collection.name,
                    onClick = {
                        onRenameCollection(collection, renameName.trim())
                        pendingRenameCollection = null
                    },
                )
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        }
    }
}
