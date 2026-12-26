package dev.essencia.mobile.search

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredHeightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import dev.essencia.mobile.components.AdwBoxedList
import dev.essencia.mobile.components.AdwPreferencesGroup
import dev.essencia.mobile.components.AdwRowContainer
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.EssenciaEmptyState
import dev.essencia.mobile.components.PicaMascotPose
import dev.essencia.mobile.home.DueTaskRow
import dev.essencia.mobile.library.captureCardMetaDate
import dev.essencia.mobile.library.capturePreview
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.delay
import uniffi.essencia_core.CaptureFfi
import uniffi.essencia_core.TaskFfi

/** Search matches across title, body, summary, transcript, and tags.
 *  Allocation-free (2026-12-23 smoothness handout): short-circuiting
 *  `contains(ignoreCase = true)` replaces the per-keystroke
 *  lowercase + listOf + joinToString allocations over every loaded
 *  capture. */
fun captureMatchesQuery(note: CaptureFfi, query: String): Boolean {
    val q = query.trim()
    if (q.isEmpty()) return false
    return note.title.contains(q, ignoreCase = true) ||
        note.body.contains(q, ignoreCase = true) ||
        note.summary.contains(q, ignoreCase = true) ||
        (note.transcript?.contains(q, ignoreCase = true) == true) ||
        note.tags.any { it.contains(q, ignoreCase = true) }
}

/** Debounce for the capture search call (ADR-0109 phase 3): hybrid
 *  search embeds the query once per settled keystroke burst, not once
 *  per keystroke. [kotlinx.coroutines.LaunchedEffect] cancellation
 *  drops superseded queries, so no trailing dead delays remain. */
private const val SEARCH_DEBOUNCE_MS = 150L

/**
 * Search tab (desktop `Search` view): result rows under the shared
 * [query]; tapping a row opens the inspector sheet. The query field
 * itself lives in the bottom dock's search-input mode (ADR-0016) —
 * the scaffold owns [query] and passes it here, so there is exactly
 * one search field/state, never a second independent one in content.
 */
@Composable
fun SearchScreen(
    notes: List<CaptureFfi>,
    onOpenNote: (CaptureFfi) -> Unit,
    query: String,
    // Null memoizes one Instant for the screen's lifetime (2026-12-23
    // smoothness handout): the old default re-evaluated
    // Instant.now() per recomposition, breaking skipping on every
    // keystroke; tests may still pin it explicitly.
    now: java.time.Instant? = null,
    // Whole-workspace semantic + keyword search (ADR-0109 phase 3):
    // hybrid RRF fusion when the embedding model is installed and idle,
    // expanded FTS5 (title/summary/body/transcript/image_caption/tags/
    // links) as the clean fallback otherwise. Merged ahead of the
    // in-memory loaded-page filter, which stays as a safety net
    // (ADR-0076). Debounced 150 ms by the caller's query effect.
    onSearchFts: suspend (String) -> List<CaptureFfi> = { emptyList() },
    trashedCaptureIds: Set<String> = emptySet(),
    taskRefreshKey: Any? = Unit,
    onSearchTasks: suspend (String) -> List<TaskFfi> = { emptyList() },
    onToggleTask: (TaskFfi, Long) -> Unit = { _, _ -> },
    onOpenCaptureId: (String) -> Unit = {},
) {
    val effectiveNow = now ?: remember { java.time.Instant.now() }
    var ftsResults by remember { mutableStateOf<List<CaptureFfi>>(emptyList()) }
    // Settled-query tracking (2026-12-23 handout): the empty state must
    // not flash "No matches" while the debounce or the async search
    // runs. Only a completed effect marks its query settled — a
    // superseded query (CancellationException) never does.
    var settledFtsQuery by remember { mutableStateOf("") }
    LaunchedEffect(query) {
        if (query.isBlank()) {
            ftsResults = emptyList()
            settledFtsQuery = ""
        } else {
            val trimmed = query.trim()
            // 150 ms debounce (ADR-0109 phase 3): one hybrid search per
            // settled burst; a new keystroke cancels this effect first.
            delay(SEARCH_DEBOUNCE_MS)
            try {
                ftsResults = onSearchFts(trimmed)
                settledFtsQuery = trimmed
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                ftsResults = emptyList()
                settledFtsQuery = trimmed
            }
        }
    }

    var taskResults by remember { mutableStateOf<List<TaskFfi>>(emptyList()) }
    var settledTasksQuery by remember { mutableStateOf("") }
    LaunchedEffect(query, taskRefreshKey) {
        if (query.isBlank()) {
            taskResults = emptyList()
            settledTasksQuery = ""
        } else {
            val trimmed = query.trim()
            // Typing bursts debounce like the FTS search (2026-12-23
            // handout); a checkbox toggle (taskRefreshKey change with
            // the settled query unchanged) still refreshes at once.
            if (settledTasksQuery != trimmed) delay(SEARCH_DEBOUNCE_MS)
            try {
                taskResults = onSearchTasks(trimmed)
                settledTasksQuery = trimmed
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                taskResults = emptyList()
                settledTasksQuery = trimmed
            }
        }
    }

    val visibleTasks = remember(taskResults, trashedCaptureIds) {
        taskResults.filter { it.captureId == null || it.captureId !in trashedCaptureIds }
    }

    val results = remember(query, notes, ftsResults) {
        if (query.isBlank()) {
            // No recent-captures list (removed 2026-12-14): it was
            // an arbitrary take(5) duplicating the Library tab.
            // Blank query shows the prompt below instead.
            emptyList()
        } else {
            val seen = HashSet<String>()
            (ftsResults + notes.filter { captureMatchesQuery(it, query) })
                .filter { seen.add(it.id) }
        }
    }

    // A query whose async searches have not settled yet is still
    // searching, never "no matches" (2026-12-23 handout).
    val trimmedQuery = query.trim()
    val searching = trimmedQuery.isNotEmpty() &&
        (settledFtsQuery != trimmedQuery || settledTasksQuery != trimmedQuery)

    Column(modifier = Modifier.fillMaxSize()) {
        // No SEARCH title header (ADR-0018): the dock tab / search-input
        // mode already names the screen.
        when {
            query.isBlank() -> {
                // Centered in the tab (2026-12-15): title + subtext
                // sit mid-screen, not hugging the top under the dock.
                // Scrollable + bottom clearance (2026-12-24 audit): the
                // floating SearchModeSwitcher + dock stack never sits
                // over the state, and tall content scrolls.
                SearchStateBox {
                    EssenciaEmptyState(
                        title = "Search captures & tasks",
                        // Points at the switcher (2026-12-24 handout):
                        // Ask Vault is a mode of the Search tab now.
                        body = "Type in the search bar to find notes, " +
                            "transcripts, tags, or tasks, or switch to " +
                            "Ask Vault.",
                        mascot = PicaMascotPose.Search,
                    )
                }
            }
            results.isEmpty() && visibleTasks.isEmpty() && searching -> {
                // Quiet in-flight readout instead of the "No matches"
                // flash while the debounce/search runs.
                SearchStateBox {
                    Text(
                        "Searching…",
                        color = EssenciaTheme.colors.textSecondary,
                        fontSize = EssenciaTypeSizes.small,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
            results.isEmpty() && visibleTasks.isEmpty() -> {
                SearchStateBox {
                    EssenciaEmptyState(
                        title = "No matches",
                        body = "Nothing matches \u201C$query\u201D. Try a different word.",
                        mascot = PicaMascotPose.Search,
                    )
                }
            }
            else -> {
                SearchResultList(
                    visibleTasks = visibleTasks,
                    results = results,
                    onOpenNote = onOpenNote,
                    onToggleTask = onToggleTask,
                    onOpenCaptureId = onOpenCaptureId,
                    now = effectiveNow,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

/** Scrollable centered container for the Search tab's blank,
 *  searching, and no-matches states (2026-12-24 audit). The bottom
 *  clearance matches [SearchResultList] and AskVaultView: the floating
 *  SearchModeSwitcher + dock stack never sits over the content. The
 *  min-height keeps the 2026-12-15 mid-screen centering when the
 *  content fits, and lets tall content (large fonts) scroll instead of
 *  clipping. */
@Composable
private fun ColumnScope.SearchStateBox(content: @Composable () -> Unit) {
    val clearance = EssenciaSpacing.xxxl + EssenciaSpacing.xxxl + EssenciaSpacing.lg
    BoxWithConstraints(modifier = Modifier.weight(1f)) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(bottom = clearance)
                // Clamp (2026-12-25 review fix): a compact/IME/split-screen
                // viewport can shrink below the clearance, and a negative
                // min height throws — coerce to 0.dp instead.
                .requiredHeightIn(min = (maxHeight - clearance).coerceAtLeast(0.dp)),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            content()
        }
    }
}

@Composable
private fun SearchResultList(
    visibleTasks: List<TaskFfi>,
    results: List<CaptureFfi>,
    onOpenNote: (CaptureFfi) -> Unit,
    onToggleTask: (TaskFfi, Long) -> Unit,
    onOpenCaptureId: (String) -> Unit,
    now: java.time.Instant,
    modifier: Modifier = Modifier,
) {
    val colors = EssenciaTheme.colors
    val localNow = remember(now) { LocalDateTime.ofInstant(now, ZoneId.systemDefault()) }
    LazyColumn(
        modifier = modifier,
        // Bottom clearance for the floating dock overlay (ADR-0015) +
        // the Search | Ask Vault switcher above it (2026-12-24
        // handout); sm top so the first header/card breathes below the
        // dock input.
        contentPadding = PaddingValues(
            top = EssenciaSpacing.sm,
            bottom = EssenciaSpacing.xxxl + EssenciaSpacing.xxxl + EssenciaSpacing.lg,
        ),
    ) {
        if (visibleTasks.isNotEmpty()) {
            item(key = "tasks_card") {
                AdwPreferencesGroup(title = "Tasks") {
                    visibleTasks.forEachIndexed { index, task ->
                        if (index > 0) {
                            EssenciaDivider()
                        }
                        // Keyed by task.id (matching ForYouScreen): row
                        // check-off animations never bleed across rows
                        // when visibleTasks shrinks or reorders mid-beat.
                        key(task.id) {
                            DueTaskRow(
                                task = task,
                                now = localNow,
                                onToggle = { beatMs -> onToggleTask(task, beatMs) },
                                onOpen = { task.captureId?.let(onOpenCaptureId) },
                            )
                        }
                    }
                }
            }
            if (results.isNotEmpty()) {
                item(key = "tasks_captures_spacer") {
                    Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
                }
            }
        }
        if (results.isNotEmpty()) {
            item(key = "captures_header") {
                Text(
                    text = "Captures",
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.small,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = EssenciaSpacing.xs),
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            }
            items(results, key = { it.id }) { note ->
                AdwBoxedList(modifier = Modifier.clickable { onOpenNote(note) }) {
                    AdwRowContainer {
                        // Same title+stamp anatomy as the Library card (ADR-0030):
                        // body SemiBold title in textPrimary, timestamp mono at
                        // the title's right — one capture-title treatment per app.
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                        ) {
                            Text(
                                text = note.title.ifBlank { "(untitled)" },
                                color = colors.textPrimary,
                                fontSize = EssenciaTypeSizes.body,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = captureCardMetaDate(note.createdAt, note.hlc, now),
                                color = colors.textSecondary,
                                fontSize = EssenciaTypeSizes.caption,
                                fontFamily = FontFamily.Monospace,
                                style = TextStyle(fontFeatureSettings = "tnum"),
                                maxLines = 1,
                                modifier = Modifier.padding(top = EssenciaSpacing.xs),
                            )
                        }
                        val preview = capturePreview(note)
                        // One-line hug-content preview (ADR-0034/0036): the
                        // Library card's shared capturePreview (suppressed
                        // when it merely repeats the title), truncated to a
                        // single line so every row is title + one preview.
                        if (preview.isNotBlank()) {
                            Text(
                                text = preview,
                                color = colors.textSecondary,
                                fontSize = EssenciaTypeSizes.small,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            }
        }
    }
}
