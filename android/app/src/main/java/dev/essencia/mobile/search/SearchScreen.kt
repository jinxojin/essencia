package dev.essencia.mobile.search

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaEmptyState
import dev.essencia.mobile.components.EssenciaSectionLabel
import dev.essencia.mobile.components.EssenciaTextField
import dev.essencia.mobile.library.captureKindTitle
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import uniffi.essencia_core.CaptureFfi

/** Search matches across title, body, summary, transcript, and tags. */
fun captureMatchesQuery(note: CaptureFfi, query: String): Boolean {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return false
    val haystacks = listOf(
        note.title,
        note.body,
        note.summary,
        note.transcript ?: "",
        note.tags.joinToString(" "),
    )
    return haystacks.any { it.lowercase().contains(q) }
}

/**
 * Search tab (desktop `Search` view): focused field up top, results
 * as compact rows; tapping a row opens the inspector sheet.
 */
@Composable
fun SearchScreen(
    notes: List<CaptureFfi>,
    onOpenNote: (CaptureFfi) -> Unit,
) {
    val colors = EssenciaTheme.colors
    var query by remember { mutableStateOf("") }
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) { focusRequester.requestFocus() }

    val results = remember(query, notes) {
        if (query.isBlank()) {
            notes.take(5)
        } else {
            notes.filter { captureMatchesQuery(it, query) }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        EssenciaSectionLabel("SEARCH")
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaTextField(
            value = query,
            onValueChange = { query = it },
            label = "Search",
            placeholder = "Search title, summary, transcript, tags…",
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(focusRequester),
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        when {
            query.isBlank() -> {
                EssenciaSectionLabel("RECENT")
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                if (results.isEmpty()) {
                    EssenciaEmptyState(
                        title = "No captures yet",
                        body = "Capture something and it will show up here.",
                    )
                } else {
                    SearchResultList(results, onOpenNote, Modifier.weight(1f))
                }
            }
            results.isEmpty() -> {
                EssenciaEmptyState(
                    title = "No matches",
                    body = "Nothing matches \u201C$query\u201D. Try a different word.",
                )
            }
            else -> {
                EssenciaSectionLabel("RESULTS")
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                SearchResultList(results, onOpenNote, Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun SearchResultList(
    results: List<CaptureFfi>,
    onOpenNote: (CaptureFfi) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EssenciaTheme.colors
    LazyColumn(modifier = modifier) {
        items(results, key = { it.id }) { note ->
            EssenciaCard(modifier = Modifier.clickable { onOpenNote(note) }) {
                Text(
                    text = note.title.ifBlank { "(untitled)" },
                    color = colors.textDisplay,
                    fontSize = EssenciaTypeSizes.body,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val preview = note.summary.ifBlank { note.body }
                if (preview.isNotBlank()) {
                    Text(
                        text = preview,
                        color = colors.textSecondary,
                        fontSize = EssenciaTypeSizes.small,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = "${captureKindTitle(note.kind)} · " +
                        dev.essencia.mobile.library.captureMetaDate(note.createdAt, note.hlc),
                    color = colors.textMuted,
                    fontSize = EssenciaTypeSizes.caption,
                    fontFamily = FontFamily.Monospace,
                    style = TextStyle(fontFeatureSettings = "tnum"),
                    maxLines = 1,
                )
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        }
    }
}
