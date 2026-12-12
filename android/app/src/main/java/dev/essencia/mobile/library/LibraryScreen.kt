package dev.essencia.mobile.library

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridItemSpan
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.lazy.staggeredgrid.rememberLazyStaggeredGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaEmptyState
import dev.essencia.mobile.components.EssenciaPill
import dev.essencia.mobile.home.CaptureProcessor
import dev.essencia.mobile.theme.EssenciaSpacing
import uniffi.essencia_core.CaptureFfi
import java.io.File

/**
 * Library tab (desktop `library.rs`): kind-filter pills with counts
 * over a true two-column staggered masonry of desktop capture cards.
 * Tap a card to open the inspector sheet.
 */
@Composable
fun LibraryScreen(
    notes: List<CaptureFfi>,
    processor: CaptureProcessor,
    onOpenNote: (CaptureFfi) -> Unit,
) {
    val context = LocalContext.current
    val blobDir = remember { File(context.filesDir, "blobs") }
    var filter by remember { mutableStateOf<String?>(null) }
    // Pill counts are workspace totals from the store (ADR-0076),
    // not counts of the pages loaded so far; fall back to the
    // loaded subset only before the first count load lands.
    val derivedCounts = remember(notes) { notes.groupingBy { it.kind }.eachCount() }
    val counts = processor.captureKindCounts.ifEmpty { derivedCounts }
    val filtered = if (filter == null) {
        notes
    } else {
        notes.filter { it.kind == filter }
    }

    // Infinite scroll (ADR-0076): fetch the next page when the
    // last visible card nears the end of the loaded filtered list.
    val gridState = rememberLazyStaggeredGridState()
    LaunchedEffect(gridState, filtered.size) {
        snapshotFlow {
            gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
        }.collect { last ->
            if (filtered.isNotEmpty() && last >= filtered.size - 6) {
                processor.loadMoreNotes()
            }
        }
    }
    // A filter matching nothing loaded yet may still match older
    // pages: keep loading until it matches or the workspace ends.
    LaunchedEffect(filter, notes.size, processor.hasMoreNotes, processor.loadingMoreNotes) {
        if (filtered.isEmpty() && processor.hasMoreNotes && !processor.loadingMoreNotes) {
            processor.loadMoreNotes()
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // No LIBRARY title header (ADR-0018): the dock tab names the
        // screen; the filter row is the first thing on show.
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
        ) {
            EssenciaPill(
                label = "All (${counts.values.sum()})",
                selected = filter == null,
                onClick = { filter = null },
                compact = true,
            )
            counts.entries.sortedBy { it.key }.forEach { (kind, count) ->
                EssenciaPill(
                    label = "${captureKindTitle(kind)} ($count)",
                    selected = filter == kind,
                    onClick = { filter = kind },
                    compact = true,
                )
            }
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        if (filtered.isEmpty()) {
            EssenciaEmptyState(
                title = if (filter == null) "No captures yet" else "No captures of this kind",
                body = "Switch the filter or capture something new.",
            )
            if (processor.hasMoreNotes && notes.isNotEmpty()) {
                EssenciaButton(
                    label = if (processor.loadingMoreNotes) "Loading…" else "Load more",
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
                            color = dev.essencia.mobile.theme.EssenciaTheme.colors.textMuted,
                            fontSize = dev.essencia.mobile.theme.EssenciaTypeSizes.caption,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.padding(EssenciaSpacing.md),
                        )
                    }
                }
            }
        }
    }
}
