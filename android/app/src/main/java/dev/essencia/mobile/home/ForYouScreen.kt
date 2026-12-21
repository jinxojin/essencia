package dev.essencia.mobile.home

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaCollapsingSection
import dev.essencia.mobile.components.rememberScrollCollapseFraction
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.EssenciaEmptyState
import dev.essencia.mobile.components.EssenciaPill
import dev.essencia.mobile.components.EssenciaSectionLabel
import dev.essencia.mobile.theme.EssenciaRadius
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import java.time.LocalDateTime
import kotlinx.coroutines.delay
import uniffi.essencia_core.TaskFfi

/**
 * For You tab (ADR-0017, amended by ADR-0070): a welcoming home
 * screen — pending-task hero, then the pending tasks partitioned by
 * structured due date: OVERDUE (yesterday and earlier), TODAY'S
 * TASKS, UPCOMING (tomorrow and later) — chronological, past →
 * present → future. The old EVENTS row is discarded (ADR-0070).
 * Overdue/upcoming sections render only when they have tasks;
 * Today's always renders (with its empty state) as the home anchor.
 * There is deliberately no in-app capture here: capturing happens
 * only through the shortcut/hotkey accessibles (ADR-0012), whose
 * intake lives in the scaffold-owned [CaptureProcessor]. Tapping a
 * task title with a source capture opens that capture's inspector;
 * the checkbox completes/reopens the task.
 */
@Composable
fun ForYouScreen(
    tasks: List<TaskFfi>,
    trashedCaptureIds: Set<String> = emptySet(),
    onToggleTask: (TaskFfi) -> Unit,
    onOpenCapture: (String) -> Unit,
) {
    // Live clock (ADR-0069): labels, today's list, and overdue state
    // derive from `now`, so the screen must notice time passing —
    // a `remember { LocalDate.now() }` froze "today" (and every
    // "Tomorrow …" label) at first composition. A 30s foreground
    // tick while this tab is composed is the whole mechanism; it
    // dies with the composition, never a background loop.
    var now by remember { mutableStateOf(LocalDateTime.now()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(30_000)
            now = LocalDateTime.now()
        }
    }
    val today = now.toLocalDate()
    val pending = remember(tasks, trashedCaptureIds) { pendingTasks(tasks, trashedCaptureIds) }
    val overdue = remember(tasks, today, trashedCaptureIds) { overdueTasks(tasks, today, trashedCaptureIds) }
    val todays = remember(tasks, today, trashedCaptureIds) { todaysTasks(tasks, today, trashedCaptureIds) }
    val upcoming = remember(tasks, today, trashedCaptureIds) { upcomingTasks(tasks, today, trashedCaptureIds) }
    // Filter pills (2026-12-14 rework, official Tasks style):
    // null = the full partitioned home; a bucket shows only that
    // bucket's section. Past = completed tasks.
    val tomorrows = remember(tasks, today, trashedCaptureIds) { tomorrowsTasks(tasks, today, trashedCaptureIds) }
    val future = remember(tasks, today, trashedCaptureIds) { futureTasks(tasks, today, trashedCaptureIds) }
    val completed = remember(tasks, trashedCaptureIds) { completedTasks(tasks, trashedCaptureIds) }
    var bucket by remember { mutableStateOf<String?>(null) }
    val listState = rememberLazyListState()
    val pillsFraction = rememberScrollCollapseFraction(
        firstVisibleItemIndex = { listState.firstVisibleItemIndex },
        firstVisibleItemScrollOffset = { listState.firstVisibleItemScrollOffset },
    )

    Column(modifier = Modifier.fillMaxSize()) {
        // Pinned filter pills (2026-12-14): collapse away while
        // the list scrolls down, return on scroll-up.
        EssenciaCollapsingSection(fraction = pillsFraction) {
            // Filter pills on top (2026-12-14): bucket counts ride
            // superscript on the labels; tapping the selected pill
            // again clears back to the full home.
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(
                    EssenciaSpacing.sm,
                ),
            ) {
                EssenciaPill(
                    label = "Overdue",
                    count = overdue.size,
                    selected = bucket == "overdue",
                    onClick = { bucket = if (bucket == "overdue") null else "overdue" },
                    compact = true,
                )
                EssenciaPill(
                    label = "Today",
                    count = todays.size,
                    selected = bucket == "today",
                    onClick = { bucket = if (bucket == "today") null else "today" },
                    compact = true,
                )
                EssenciaPill(
                    label = "Tomorrow",
                    count = tomorrows.size,
                    selected = bucket == "tomorrow",
                    onClick = { bucket = if (bucket == "tomorrow") null else "tomorrow" },
                    compact = true,
                )
                EssenciaPill(
                    label = "Future",
                    count = future.size,
                    selected = bucket == "future",
                    onClick = { bucket = if (bucket == "future") null else "future" },
                    compact = true,
                )
                EssenciaPill(
                    label = "Past",
                    count = completed.size,
                    selected = bucket == "past",
                    onClick = { bucket = if (bucket == "past") null else "past" },
                    compact = true,
                )
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        }
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f),
                // Bottom clearance for the floating dock overlay (ADR-0015):
                // last items scroll clear above it instead of hiding behind it.
                contentPadding = PaddingValues(
                    bottom = EssenciaSpacing.xxxl + EssenciaSpacing.xl,
                ),
            ) {
            item {
                PendingTasksHero(pending = pending, overdue = overdueTaskCount(tasks, today, trashedCaptureIds))
            }
            if (bucket == null) {
                // ADR-0070: pending tasks partitioned by due date —
                // overdue (yesterday and earlier) only when present, then
                // today (always, with its empty state), then upcoming
                // (tomorrow and later) only when present.
                if (overdue.isNotEmpty()) {
                    item {
                        DueTasksSection(
                            title = "OVERDUE TASKS",
                            tasks = overdue,
                            now = now,
                            onToggleTask = onToggleTask,
                            onOpenCapture = onOpenCapture,
                        )
                    }
                }
                item {
                    DueTasksSection(
                        title = "TODAY'S TASKS",
                        tasks = todays,
                        now = now,
                        emptyTitle = "Nothing due today",
                        emptyBody = "Tasks due today will appear here.",
                        onToggleTask = onToggleTask,
                        onOpenCapture = onOpenCapture,
                    )
                }
                if (upcoming.isNotEmpty()) {
                    item {
                        DueTasksSection(
                            title = "UPCOMING TASKS",
                            tasks = upcoming,
                            now = now,
                            onToggleTask = onToggleTask,
                            onOpenCapture = onOpenCapture,
                        )
                    }
                }
            } else {
                // One bucket at a time (2026-12-14): the selected
                // filter's section, with its own empty state.
                item {
                    when (bucket) {
                        "overdue" -> DueTasksSection(
                            title = "OVERDUE TASKS",
                            tasks = overdue,
                            now = now,
                            emptyTitle = "Nothing overdue",
                            emptyBody = "Overdue tasks will appear here.",
                            onToggleTask = onToggleTask,
                            onOpenCapture = onOpenCapture,
                        )
                        "tomorrow" -> DueTasksSection(
                            title = "TOMORROW'S TASKS",
                            tasks = tomorrows,
                            now = now,
                            emptyTitle = "Nothing due tomorrow",
                            emptyBody = "Tasks due tomorrow will appear here.",
                            onToggleTask = onToggleTask,
                            onOpenCapture = onOpenCapture,
                        )
                        "future" -> DueTasksSection(
                            title = "FUTURE TASKS",
                            tasks = future,
                            now = now,
                            emptyTitle = "Nothing coming up",
                            emptyBody = "Tasks due after tomorrow will appear here.",
                            onToggleTask = onToggleTask,
                            onOpenCapture = onOpenCapture,
                        )
                        "past" -> DueTasksSection(
                            title = "PAST TASKS",
                            tasks = completed,
                            now = now,
                            emptyTitle = "Nothing completed yet",
                            emptyBody = "Completed tasks will appear here.",
                            onToggleTask = onToggleTask,
                            onOpenCapture = onOpenCapture,
                        )
                        else -> DueTasksSection(
                            title = "TODAY'S TASKS",
                            tasks = todays,
                            now = now,
                            emptyTitle = "Nothing due today",
                            emptyBody = "Tasks due today will appear here.",
                            onToggleTask = onToggleTask,
                            onOpenCapture = onOpenCapture,
                        )
                    }
                }
            }
        }
    }
}

/**
 * One due-date section (ADR-0070): mono label over a single card of
 * task rows, or the empty state when [emptyTitle] is given and the
 * section is empty (today's anchor). Callers omit overdue/upcoming
 * sections entirely when they have no tasks.
 */
@Composable
private fun DueTasksSection(
    title: String,
    tasks: List<TaskFfi>,
    now: LocalDateTime,
    emptyTitle: String? = null,
    emptyBody: String = "",
    onToggleTask: (TaskFfi) -> Unit,
    onOpenCapture: (String) -> Unit,
) {
    Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
    EssenciaSectionLabel(title)
    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
    if (tasks.isEmpty()) {
        if (emptyTitle != null) {
            EssenciaEmptyState(title = emptyTitle, body = emptyBody)
        }
    } else {
        EssenciaCard {
            tasks.forEachIndexed { index, task ->
                if (index > 0) {
                    EssenciaDivider()
                }
                DueTaskRow(
                    task = task,
                    now = now,
                    onToggle = { onToggleTask(task) },
                    onOpen = {
                        task.captureId?.let(onOpenCapture)
                    },
                )
            }
        }
    }
}

/**
 * The pending-task count, prominent first (ADR-0017). No section
 * label above it (ADR-0070): "PENDING TASKS" over "28 pending
 * tasks" said the same thing twice — the count line says it once.
 */
@Composable
private fun PendingTasksHero(pending: List<TaskFfi>, overdue: Int) {
    val colors = EssenciaTheme.colors
    val count = pending.size
    EssenciaCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = count.toString(),
                color = colors.textDisplay,
                fontSize = EssenciaTypeSizes.display,
                fontFamily = FontFamily.Monospace,
                style = TextStyle(fontFeatureSettings = "tnum"),
            )
            Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (count == 1) "pending task" else "pending tasks",
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.md,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (overdue > 0) {
                    Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                    Text(
                        text = "$overdue overdue",
                        color = colors.error,
                        fontSize = EssenciaTypeSizes.small,
                        fontFamily = FontFamily.Monospace,
                        style = TextStyle(fontFeatureSettings = "tnum"),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else if (count == 0) {
                    Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                    Text(
                        text = "Nothing open right now.",
                        color = colors.textSecondary,
                        fontSize = EssenciaTypeSizes.small,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/**
 * One open task in a due-date section: a 48dp checkbox toggle (completing removes
 * the row and drops the pending count), the title (taps through to the
 * source capture when the task has one), and the due label — derived
 * live from the structured `due_at` at [now] (ADR-0069), never the
 * stored extraction-time snapshot — error ink when overdue at [now],
 * muted otherwise, mirroring the desktop checklist.
 */
@Composable
internal fun DueTaskRow(
    task: TaskFfi,
    now: LocalDateTime,
    onToggle: () -> Unit,
    onOpen: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    // Completed rows (the Past bucket): filled checkbox, reopen
    // semantics, never red for a past due label.
    val completed = task.status == "completed"
    val overdue = !completed && taskIsOverdue(task, now)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .clickable { onToggle() }
                .semantics {
                    contentDescription =
                        if (completed) "Reopen task: ${task.title}"
                        else "Complete task: ${task.title}"
                },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(24.dp)
                    .clip(RoundedCornerShape(EssenciaRadius.small))
                    .background(
                        if (completed) colors.highlightFill else colors.surfaceRaised,
                        RoundedCornerShape(EssenciaRadius.small),
                    )
                    .border(1.dp, colors.dividerStrong, RoundedCornerShape(EssenciaRadius.small)),
                contentAlignment = Alignment.Center,
            ) {
                if (completed) {
                    Icon(
                        painter = painterResource(
                            dev.essencia.mobile.R.drawable.ic_check,
                        ),
                        contentDescription = null,
                        tint = colors.highlightInk,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .clickable(enabled = task.captureId != null) { onOpen() }
                .padding(vertical = EssenciaSpacing.sm),
        ) {
            Text(
                text = task.title.ifBlank { "(untitled task)" },
                color = if (completed) colors.textMuted else colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                textDecoration = if (completed) TextDecoration.LineThrough else TextDecoration.None,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
        Text(
            text = taskDueLabel(task, now),
            color = if (overdue) colors.error else colors.textSecondary,
            fontSize = EssenciaTypeSizes.caption,
            fontFamily = FontFamily.Monospace,
            style = TextStyle(fontFeatureSettings = "tnum"),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
