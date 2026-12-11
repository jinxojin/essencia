package dev.essencia.mobile.library

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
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
    val counts = remember(notes) { notes.groupingBy { it.kind }.eachCount() }
    val filtered = if (filter == null) {
        notes
    } else {
        notes.filter { it.kind == filter }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // No LIBRARY title header (ADR-0018): the dock tab names the
        // screen; the filter row is the first thing on show.
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
        ) {
            EssenciaPill(
                label = "All (${notes.size})",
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
                title = "No captures of this kind",
                body = "Switch the filter or capture something new.",
            )
        } else {
            LazyVerticalStaggeredGrid(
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
            }
        }
    }
}
