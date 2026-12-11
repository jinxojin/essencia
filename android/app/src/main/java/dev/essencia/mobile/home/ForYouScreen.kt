package dev.essencia.mobile.home

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.EssenciaEmptyState
import dev.essencia.mobile.components.EssenciaSectionLabel
import dev.essencia.mobile.theme.EssenciaRadius
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import java.time.LocalDate
import uniffi.essencia_core.SpaceEventFfi
import uniffi.essencia_core.TaskFfi

/**
 * For You tab (ADR-0017): a welcoming home screen — pending-task hero,
 * horizontally scrollable events, then today's tasks. Exactly these
 * three sections, in this order. There is deliberately no in-app
 * capture here: capturing happens only through the shortcut/hotkey
 * accessibles (ADR-0012), whose intake lives in the scaffold-owned
 * [CaptureProcessor]. Tapping a task title with a source capture opens
 * that capture's inspector; the checkbox completes/reopens the task.
 */
@Composable
fun ForYouScreen(
    tasks: List<TaskFfi>,
    events: List<SpaceEventFfi>,
    onToggleTask: (TaskFfi) -> Unit,
    onOpenCapture: (String) -> Unit,
) {
    val today = remember { LocalDate.now() }
    val pending = remember(tasks) { pendingTasks(tasks) }
    val todays = remember(tasks, today) { todaysTasks(tasks, today) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        // Bottom clearance for the floating dock overlay (ADR-0015):
        // last items scroll clear above it instead of hiding behind it.
        contentPadding = PaddingValues(
            bottom = EssenciaSpacing.xxxl + EssenciaSpacing.xl,
        ),
    ) {
        item {
            PendingTasksHero(pending = pending, overdue = overdueTaskCount(tasks))
        }
        item {
            Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
            EssenciaSectionLabel("EVENTS")
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        }
        if (events.isEmpty()) {
            item {
                EssenciaEmptyState(
                    title = "No events yet",
                    body = "Events captured from your notes will line up here.",
                )
            }
        } else {
            item {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm)) {
                    items(events, key = { it.id }) { event ->
                        Box(modifier = Modifier.width(224.dp)) {
                            EssenciaCard {
                                Text(
                                    text = event.timeLabel.ifBlank { "Event" },
                                    color = EssenciaTheme.colors.textMuted,
                                    fontSize = EssenciaTypeSizes.caption,
                                    fontFamily = FontFamily.Monospace,
                                    style = TextStyle(fontFeatureSettings = "tnum"),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                                Text(
                                    text = event.title.ifBlank { "(untitled)" },
                                    color = EssenciaTheme.colors.textPrimary,
                                    fontSize = EssenciaTypeSizes.body,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (event.location.isNotBlank()) {
                                    Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                                    Text(
                                        text = event.location,
                                        color = EssenciaTheme.colors.textSecondary,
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
        }
        item {
            Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
            EssenciaSectionLabel("TODAY'S TASKS")
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        }
        if (todays.isEmpty()) {
            item {
                EssenciaEmptyState(
                    title = "Nothing due today",
                    body = "Tasks due today will appear here.",
                )
            }
        } else {
            item {
                EssenciaCard {
                    todays.forEachIndexed { index, task ->
                        if (index > 0) {
                            EssenciaDivider()
                        }
                        TodayTaskRow(
                            task = task,
                            onToggle = { onToggleTask(task) },
                            onOpen = {
                                task.captureId?.let(onOpenCapture)
                            },
                        )
                    }
                }
            }
        }
    }
}

/** Section 1: the pending-task count, prominent first (ADR-0017). */
@Composable
private fun PendingTasksHero(pending: List<TaskFfi>, overdue: Int) {
    val colors = EssenciaTheme.colors
    val count = pending.size
    EssenciaCard {
        EssenciaSectionLabel("PENDING TASKS")
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = count.toString(),
                color = colors.textDisplay,
                fontSize = EssenciaTypeSizes.display,
                fontFamily = FontFamily.Monospace,
                style = TextStyle(fontFeatureSettings = "tnum"),
            )
            Spacer(modifier = Modifier.width(EssenciaSpacing.md))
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
                        color = colors.textMuted,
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
 * One of today's open tasks: a 48dp checkbox toggle (completing removes
 * the row and drops the pending count), the title (taps through to the
 * source capture when the task has one), and the due label — error ink
 * when overdue, muted otherwise, mirroring the desktop checklist.
 */
@Composable
private fun TodayTaskRow(task: TaskFfi, onToggle: () -> Unit, onOpen: () -> Unit) {
    val colors = EssenciaTheme.colors
    val overdue = task.status == "overdue"
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .clickable { onToggle() }
                .semantics {
                    contentDescription = "Complete task: ${task.title}"
                },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(24.dp)
                    .clip(RoundedCornerShape(EssenciaRadius.small))
                    .border(1.dp, colors.dividerStrong, RoundedCornerShape(EssenciaRadius.small)),
            )
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .clickable(enabled = task.captureId != null) { onOpen() }
                .padding(vertical = EssenciaSpacing.sm),
        ) {
            Text(
                text = task.title.ifBlank { "(untitled task)" },
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
        Text(
            text = task.dueLabel,
            color = if (overdue) colors.error else colors.textMuted,
            fontSize = EssenciaTypeSizes.caption,
            fontFamily = FontFamily.Monospace,
            style = TextStyle(fontFeatureSettings = "tnum"),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
