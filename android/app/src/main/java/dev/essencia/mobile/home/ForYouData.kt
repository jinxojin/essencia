package dev.essencia.mobile.home

import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import uniffi.essencia_core.TaskFfi

/**
 * Pure derivations for the For You home tab (ADR-0017): pending-task
 * counts and today's task list, mirroring the desktop definitions
 * (`open_task_count` / `todays_schedule` in the desktop app layer):
 * pending = upcoming or overdue (not completed, not deleted); today's
 * tasks = pending tasks whose structured `due_at` falls on the local
 * date, earliest first. Freeform/unparseable due values never count
 * as due today — the structured timestamp is the only authority.
 */
fun pendingTasks(tasks: List<TaskFfi>): List<TaskFfi> =
    tasks.filter { !it.deleted && it.status != "completed" }

fun pendingTaskCount(tasks: List<TaskFfi>): Int = pendingTasks(tasks).size

fun overdueTaskCount(tasks: List<TaskFfi>): Int =
    pendingTasks(tasks).count { it.status == "overdue" }

/**
 * The local date a task is due, from its structured `due_at`
 * (`YYYY-MM-DDTHH:MM:SS` floating local, a bare date, or RFC 3339 —
 * see core `datetime::parse_local_iso`), or null when absent or
 * unparseable. RFC 3339 offsets convert to the device-local date.
 */
fun taskDueDate(task: TaskFfi): LocalDate? {
    val raw = task.dueAt?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (raw.contains('T') && (raw.endsWith("Z") || Regex(".*[+-]\\d{2}:\\d{2}$").matches(raw))) {
        return runCatching {
            OffsetDateTime.parse(raw)
                .toInstant()
                .atZone(ZoneId.systemDefault())
                .toLocalDate()
        }.getOrNull()
    }
    return runCatching {
        LocalDate.parse(raw.take(10), DateTimeFormatter.ISO_LOCAL_DATE)
    }.getOrNull()
}

/** Pending tasks due on [today], earliest due timestamp first. */
fun todaysTasks(tasks: List<TaskFfi>, today: LocalDate): List<TaskFfi> =
    pendingTasks(tasks)
        .filter { taskDueDate(it) == today }
        .sortedBy { it.dueAt.orEmpty() }
