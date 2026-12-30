package dev.essencia.mobile.home

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.essencia.mobile.components.AdwBoxedList
import dev.essencia.mobile.components.AdwPreferencesGroup
import dev.essencia.mobile.components.AdwRowContainer
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCollapsingSection
import dev.essencia.mobile.components.EssenciaHaptic
import dev.essencia.mobile.components.EssenciaMotion
import dev.essencia.mobile.components.horizontalBleed
import dev.essencia.mobile.components.horizontalScrollEdgeFade
import dev.essencia.mobile.components.essenciaPressScale
import dev.essencia.mobile.components.rememberEssenciaHaptics
import dev.essencia.mobile.components.rememberScrollCollapseState
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.EssenciaEmptyState
import dev.essencia.mobile.components.EssenciaModalSheet
import dev.essencia.mobile.components.EssenciaPill
import dev.essencia.mobile.components.PicaMascotPose
import dev.essencia.mobile.library.TaskDueSheet
import dev.essencia.mobile.library.taskHasAnyDue
import dev.essencia.mobile.theme.EssenciaIcons
import dev.essencia.mobile.theme.EssenciaRadius
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import dev.essencia.mobile.theme.UiIcon
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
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
 * a standalone task opens its own management sheet; the checkbox
 * completes/reopens the task.
 */
@Composable
fun ForYouScreen(
    tasks: List<TaskFfi>,
    trashedCaptureIds: Set<String> = emptySet(),
    onToggleTask: (TaskFfi, Long) -> Unit,
    onOpenCapture: (String) -> Unit,
    onSetTaskDue: (TaskFfi, LocalDate, LocalTime?) -> Unit = { _, _, _ -> },
    onClearTaskDue: (TaskFfi) -> Unit = {},
    onDeleteTask: (TaskFfi) -> Unit = {},
) {
    val colors = EssenciaTheme.colors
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
    val undated = remember(tasks, trashedCaptureIds) { undatedTasks(tasks, trashedCaptureIds) }
    // Filter pills (2026-12-14 rework, official Tasks style):
    // null = the full partitioned home; a bucket shows only that
    // bucket's section. Past = completed tasks.
    val tomorrows = remember(tasks, today, trashedCaptureIds) { tomorrowsTasks(tasks, today, trashedCaptureIds) }
    val future = remember(tasks, today, trashedCaptureIds) { futureTasks(tasks, today, trashedCaptureIds) }
    val completed = remember(tasks, trashedCaptureIds) { completedTasks(tasks, trashedCaptureIds) }
    var bucket by remember { mutableStateOf<String?>(null) }
    // Standalone task management (2026-12-23 handout): a task without
    // a source capture opens this sheet instead of an inspector; due
    // edit + delete confirm live here too. Exactly one of the three
    // states is ever non-null — each transition clears the current
    // sheet before setting the next, so two dialogs never stack.
    var selectedStandaloneTask by remember { mutableStateOf<TaskFfi?>(null) }
    var dueEditTask by remember { mutableStateOf<TaskFfi?>(null) }
    var pendingDeleteTask by remember { mutableStateOf<TaskFfi?>(null) }

    fun handleOpenTask(task: TaskFfi) {
        val captureId = task.captureId
        if (captureId != null) {
            onOpenCapture(captureId)
        } else {
            selectedStandaloneTask = task
        }
    }
    val listState = rememberLazyListState()
    // Draw-phase edge fade state for the filter rail (Pass 1.7).
    val filterScrollState = rememberScrollState()
    // FloatState read only in layout/draw (2026-12-23 smoothness
    // handout): collapsing pills trigger zero recompositions.
    val pillsCollapse = rememberScrollCollapseState(
        firstVisibleItemIndex = { listState.firstVisibleItemIndex },
        firstVisibleItemScrollOffset = { listState.firstVisibleItemScrollOffset },
    )

    Column(modifier = Modifier.fillMaxSize()) {
        // Pinned filter pills (2026-12-14): collapse away while
        // the list scrolls down, return on scroll-up.
        EssenciaCollapsingSection(fraction = { pillsCollapse.floatValue }) {
            // Filter pills on top (2026-12-14): bucket counts ride
            // superscript on the labels; tapping the selected pill
            // again clears back to the full home.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalBleed(EssenciaSpacing.md)
                    .horizontalScrollEdgeFade(filterScrollState)
                    .horizontalScroll(filterScrollState)
                    .padding(horizontal = EssenciaSpacing.md),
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
                    label = "No date",
                    count = undated.size,
                    selected = bucket == "nodate",
                    onClick = { bucket = if (bucket == "nodate") null else "nodate" },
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
                            title = "Overdue",
                            tasks = overdue,
                            now = now,
                            onToggleTask = onToggleTask,
                            onOpenTask = { task -> handleOpenTask(task) },
                        )
                    }
                }
                item {
                    DueTasksSection(
                        title = "Today",
                        tasks = todays,
                        now = now,
                        emptyTitle = "Nothing due today",
                        emptyBody = "Tasks due today will appear here.",
                        onToggleTask = onToggleTask,
                        onOpenTask = { task -> handleOpenTask(task) },
                    )
                }
                if (upcoming.isNotEmpty()) {
                    item {
                        DueTasksSection(
                            title = "Upcoming",
                            tasks = upcoming,
                            now = now,
                            onToggleTask = onToggleTask,
                            onOpenTask = { task -> handleOpenTask(task) },
                        )
                    }
                }
            } else {
                // One bucket at a time (2026-12-14): the selected
                // filter's section, with its own empty state.
                item {
                    when (bucket) {
                        "overdue" -> DueTasksSection(
                            title = "Overdue",
                            tasks = overdue,
                            now = now,
                            emptyTitle = "Nothing overdue",
                            emptyBody = "Overdue tasks will appear here.",
                            onToggleTask = onToggleTask,
                            onOpenTask = { task -> handleOpenTask(task) },
                        )
                        "tomorrow" -> DueTasksSection(
                            title = "Tomorrow",
                            tasks = tomorrows,
                            now = now,
                            emptyTitle = "Nothing due tomorrow",
                            emptyBody = "Tasks due tomorrow will appear here.",
                            onToggleTask = onToggleTask,
                            onOpenTask = { task -> handleOpenTask(task) },
                        )
                        "future" -> DueTasksSection(
                            title = "Upcoming",
                            tasks = future,
                            now = now,
                            emptyTitle = "Nothing coming up",
                            emptyBody = "Tasks due after tomorrow will appear here.",
                            onToggleTask = onToggleTask,
                            onOpenTask = { task -> handleOpenTask(task) },
                        )
                        "nodate" -> DueTasksSection(
                            title = "No date",
                            tasks = undated,
                            now = now,
                            emptyTitle = "No undated tasks",
                            emptyBody = "Pending tasks without a due date will appear here.",
                            onToggleTask = onToggleTask,
                            onOpenTask = { task -> handleOpenTask(task) },
                        )
                        "past" -> DueTasksSection(
                            title = "Completed",
                            tasks = completed,
                            now = now,
                            emptyTitle = "Nothing completed yet",
                            emptyBody = "Completed tasks will appear here.",
                            onToggleTask = onToggleTask,
                            onOpenTask = { task -> handleOpenTask(task) },
                        )
                        else -> DueTasksSection(
                            title = "Today",
                            tasks = todays,
                            now = now,
                            emptyTitle = "Nothing due today",
                            emptyBody = "Tasks due today will appear here.",
                            onToggleTask = onToggleTask,
                            onOpenTask = { task -> handleOpenTask(task) },
                        )
                    }
                }
            }
        }
    }
    // Standalone task sheet (2026-12-23 handout): the task's full
    // title, optional due label, then stacked due/delete actions.
    // Each action clears this sheet first, then opens the next.
    selectedStandaloneTask?.let { target ->
        EssenciaModalSheet(onDismiss = { selectedStandaloneTask = null }) {
            Text(
                text = target.title.ifBlank { "(untitled task)" },
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            val dueLabel = taskDueLabel(target, now)
            if (dueLabel.isNotBlank()) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                Text(
                    text = dueLabel,
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.caption,
                    fontFamily = FontFamily.Monospace,
                    style = TextStyle(fontFeatureSettings = "tnum"),
                )
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            EssenciaButton(
                label = if (taskHasAnyDue(target)) "Change due date" else "Set due date",
                modifier = Modifier.fillMaxWidth(),
                variant = EssenciaButtonVariant.Secondary,
                onClick = {
                    selectedStandaloneTask = null
                    dueEditTask = target
                },
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaButton(
                label = "Delete task",
                modifier = Modifier.fillMaxWidth(),
                // Sheet opener, not the permanent delete: Signal Red is
                // reserved for the confirm sheet's final action (design
                // §0.3, 2026-12-24 audit).
                variant = EssenciaButtonVariant.Secondary,
                onClick = {
                    selectedStandaloneTask = null
                    pendingDeleteTask = target
                },
            )
        }
    }
    // Due-date editor: the inspector's sheet reused for standalone
    // tasks; save/clear close it first, then persist.
    dueEditTask?.let { target ->
        TaskDueSheet(
            task = target,
            onDismiss = { dueEditTask = null },
            onSave = { date, time ->
                dueEditTask = null
                onSetTaskDue(target, date, time)
            },
            onClear = {
                dueEditTask = null
                onClearTaskDue(target)
            },
        )
    }
    // Delete confirmation (mirrors CaptureInspector): the task
    // tombstones across paired devices, so it confirms first.
    pendingDeleteTask?.let { target ->
        EssenciaModalSheet(onDismiss = { pendingDeleteTask = null }) {
            Text(
                "Delete task?",
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Text(
                "Remove \"${target.title.ifBlank { "(untitled)" }}\" from " +
                    "this phone and every paired device? You cannot " +
                    "undo this action.",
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
                    variant = EssenciaButtonVariant.Ghost,
                    onClick = { pendingDeleteTask = null },
                )
                EssenciaButton(
                    modifier = Modifier.weight(1f),
                    label = "Delete",
                    variant = EssenciaButtonVariant.Destructive,
                    onClick = {
                        pendingDeleteTask = null
                        onDeleteTask(target)
                    },
                )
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
    onToggleTask: (TaskFfi, Long) -> Unit,
    onOpenTask: (TaskFfi) -> Unit,
) {
    Spacer(modifier = Modifier.height(EssenciaSpacing.mlg))
    if (tasks.isEmpty()) {
        if (emptyTitle != null) {
            AdwPreferencesGroup(title = title) {
                EssenciaEmptyState(
                    title = emptyTitle,
                    body = emptyBody,
                    mascot = PicaMascotPose.ForYou,
                )
            }
        }
    } else {
        AdwPreferencesGroup(
            title = title,
            modifier = Modifier.animateContentSize(
                animationSpec = tween(EssenciaMotion.ENTER_MS, easing = EssenciaMotion.EaseOut),
            ),
        ) {
            tasks.forEachIndexed { index, task ->
                if (index > 0) {
                    EssenciaDivider()
                }
                key(task.id) {
                    Box(modifier = Modifier.padding(horizontal = EssenciaSpacing.md)) {
                        DueTaskRow(
                            task = task,
                            now = now,
                            onToggle = { beatMs -> onToggleTask(task, beatMs) },
                            onOpen = { onOpenTask(task) },
                        )
                    }
                }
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
    AdwBoxedList {
        AdwRowContainer {
            Row(verticalAlignment = Alignment.CenterVertically) {
            // Odometer roll (2026-12-24 micro-interactions handout): the
            // count rolls vertically in the direction of the change,
            // clipped inside its tnum box so the label never shifts.
            AnimatedContent(
                targetState = count,
                transitionSpec = {
                    val enter: androidx.compose.animation.EnterTransition
                    val exit: androidx.compose.animation.ExitTransition
                    if (targetState > initialState) {
                        enter = fadeIn(tween(140)) +
                            slideInVertically(
                                animationSpec = tween(EssenciaMotion.MORPH_MS, easing = EssenciaMotion.EaseOut),
                            ) { it / 2 }
                        exit = fadeOut(tween(110)) +
                            slideOutVertically(
                                animationSpec = tween(EssenciaMotion.MORPH_MS, easing = EssenciaMotion.EaseOut),
                            ) { -it / 2 }
                    } else {
                        enter = fadeIn(tween(140)) +
                            slideInVertically(
                                animationSpec = tween(EssenciaMotion.MORPH_MS, easing = EssenciaMotion.EaseOut),
                            ) { -it / 2 }
                        exit = fadeOut(tween(110)) +
                            slideOutVertically(
                                animationSpec = tween(EssenciaMotion.MORPH_MS, easing = EssenciaMotion.EaseOut),
                            ) { it / 2 }
                    }
                    (enter togetherWith exit).using(SizeTransform(clip = true))
                },
                label = "pendingCountRoll",
            ) { targetCount ->
                Text(
                    text = targetCount.toString(),
                    color = colors.textDisplay,
                    fontSize = EssenciaTypeSizes.display,
                    fontFamily = FontFamily.Monospace,
                    style = TextStyle(fontFeatureSettings = "tnum"),
                )
            }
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
}

/**
 * One open task in a due-date section: a 48dp checkbox toggle (completing removes
 * the row and drops the pending count), a 2-line title (taps open the
 * source capture's inspector when the task has one, else the
 * standalone-task sheet), and the due label — derived live from the
 * structured `due_at` at [now] (ADR-0069), never the stored
 * extraction-time snapshot — error ink when overdue at [now], muted
 * otherwise, mirroring the desktop checklist.
 */
@Composable
internal fun DueTaskRow(
    task: TaskFfi,
    now: LocalDateTime,
    onToggle: (Long) -> Unit,
    onOpen: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    // Completed rows (the Past bucket): filled checkbox, reopen
    // semantics, never red for a past due label.
    val completed = task.status == "completed"
    val overdue = !completed && taskIsOverdue(task, now)
    // Check-off choreography (2026-12-24 micro-interactions handout):
    // completing plays a CHECK_BEAT_MS visual beat (fill, title strike,
    // checkmark pop) before the row leaves its open bucket, so the
    // completion is visible. Reopening from Past is instant. A second
    // tap while the beat runs is ignored. The beat delay travels with
    // the toggle callback (2026-12-24 audit): the write lands in the
    // scaffold-owned session scope, so a tab switch, scroll-off,
    // reorder, or close inside the beat never drops the toggle — a
    // row-scoped delay used to cancel it silently.
    var pendingComplete by remember(task.id, completed) { mutableStateOf(false) }
    // Safety reset: if toggleTask fails asynchronously or returns early
    // without flipping [completed], clear the optimistic beat so the
    // checkbox never gets stuck checked and unresponsive.
    LaunchedEffect(pendingComplete) {
        if (pendingComplete) {
            kotlinx.coroutines.delay(EssenciaMotion.CHECK_BEAT_MS + 1_500L)
            pendingComplete = false
        }
    }
    val visualCompleted = completed || pendingComplete
    Row(verticalAlignment = Alignment.CenterVertically) {
        DueTaskCheckBox(
            completed = completed,
            visualCompleted = visualCompleted,
            taskTitle = task.title,
            onClick = {
                if (!pendingComplete) {
                    if (completed) {
                        onToggle(0L)
                    } else {
                        pendingComplete = true
                        try {
                            onToggle(EssenciaMotion.CHECK_BEAT_MS)
                        } catch (e: Exception) {
                            pendingComplete = false
                            throw e
                        }
                    }
                }
            },
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .clickable { onOpen() }
                .padding(vertical = EssenciaSpacing.sm),
        ) {
            DueTaskTitle(
                title = task.title.ifBlank { "(untitled task)" },
                visualCompleted = visualCompleted,
            )
        }
        val dueLabel = taskDueLabel(task, now)
        if (dueLabel.isNotBlank()) {
            // Undated rows drop the trailing label entirely so the
            // title gets the full row width (2026-12-23 handout).
            Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
            Text(
                text = dueLabel,
                color = if (overdue) colors.error else colors.textSecondary,
                fontSize = EssenciaTypeSizes.caption,
                fontFamily = FontFamily.Monospace,
                style = TextStyle(fontFeatureSettings = "tnum"),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Isolated 48dp checkbox container + 24dp square so fill tweens draw
 * without recomposing [DueTaskRow] or its subtree.
 */
@Composable
private fun DueTaskCheckBox(
    completed: Boolean,
    visualCompleted: Boolean,
    taskTitle: String,
    onClick: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    // Tiered snap + subtle compression (2026-12-24 interactions
    // handout): the direction-specific haptic fires before the
    // toggle; the 24.dp square compresses, the 48.dp hit area holds.
    val haptics = rememberEssenciaHaptics()
    val checkboxInteraction = remember { MutableInteractionSource() }
    val boxFill = animateColorAsState(
        targetValue = if (visualCompleted) colors.highlightFill else colors.surfaceRaised,
        animationSpec = tween(EssenciaMotion.MORPH_MS, easing = EssenciaMotion.EaseOut),
        label = "taskCheckFill",
    )
    Box(
        modifier = Modifier
            .size(48.dp)
            .clip(CircleShape)
            .clickable(
                interactionSource = checkboxInteraction,
                onClick = {
                    if (completed || !visualCompleted) {
                        haptics.perform(
                            if (completed) EssenciaHaptic.ToggleOff else EssenciaHaptic.ToggleOn,
                        )
                    }
                    onClick()
                },
            )
            .semantics {
                contentDescription =
                    if (completed) "Reopen task: $taskTitle"
                    else "Complete task: $taskTitle"
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(24.dp)
                .essenciaPressScale(checkboxInteraction, pressedScale = 0.92f)
                .clip(RoundedCornerShape(EssenciaRadius.small))
                .drawBehind { drawRect(boxFill.value) }
                .border(1.dp, colors.dividerStrong, RoundedCornerShape(EssenciaRadius.small)),
            contentAlignment = Alignment.Center,
        ) {
            TaskCheckMark(visible = visualCompleted, tint = colors.highlightInk)
        }
    }
}

/**
 * Isolated animated task title so color tweens never recompose the
 * due-date label or outer [DueTaskRow].
 */
@Composable
private fun DueTaskTitle(
    title: String,
    visualCompleted: Boolean,
) {
    val colors = EssenciaTheme.colors
    val titleColor by animateColorAsState(
        targetValue = if (visualCompleted) colors.textMuted else colors.textPrimary,
        animationSpec = tween(EssenciaMotion.MORPH_MS, easing = EssenciaMotion.EaseOut),
        label = "taskTitleColor",
    )
    Text(
        text = title,
        color = titleColor,
        fontSize = EssenciaTypeSizes.body,
        textDecoration = if (visualCompleted) TextDecoration.LineThrough else TextDecoration.None,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
}

/**
 * Checkmark pop + subtle settle rotation inside the 24dp checkbox
 * square (2026-12-24 micro-interactions handout): the glyph scales in
 * from 0.5 while rotating -18 degrees to rest, and fades/scales out on
 * uncheck. Its own composable so the AnimatedVisibility call never
 * competes with the Row/Column scope overloads from the row nesting.
 */
@Composable
private fun TaskCheckMark(
    visible: Boolean,
    tint: androidx.compose.ui.graphics.Color,
) {
    val checkRotation = animateFloatAsState(
        targetValue = if (visible) 0f else -18f,
        animationSpec = tween(EssenciaMotion.MORPH_MS, easing = EssenciaMotion.EaseOut),
        label = "taskCheckRotation",
    )
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(120, easing = EssenciaMotion.EaseOut)) +
            scaleIn(
                animationSpec = tween(160, easing = EssenciaMotion.EaseOut),
                initialScale = 0.5f,
            ),
        exit = fadeOut(tween(100)) +
            scaleOut(animationSpec = tween(100), targetScale = 0.6f),
    ) {
        Icon(
            painter = EssenciaIcons.painter(UiIcon.Check),
            contentDescription = null,
            tint = tint,
            modifier = Modifier
                .size(16.dp)
                .graphicsLayer { rotationZ = checkRotation.value },
        )
    }
}
