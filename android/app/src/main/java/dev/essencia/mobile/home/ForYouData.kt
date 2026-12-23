package dev.essencia.mobile.home

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale
import uniffi.essencia_core.TaskFfi

private val dueClockFormatter: DateTimeFormatter =
    DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)
private val dueStampFormatter: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ENGLISH)

/**
 * Pure derivations for the For You home tab (ADR-0017, amended by
 * ADR-0070): pending-task counts and the overdue / today / upcoming
 * partitions, mirroring the desktop definitions
 * (`open_task_count` / `todays_schedule` in the desktop app layer):
 * pending = upcoming or overdue (not completed, not deleted); the
 * three sections partition pending tasks by their structured
 * `due_at` local date relative to today — before (overdue, yesterday
 * and earlier), on (today), after (upcoming, tomorrow and later) —
 * earliest due timestamp first within each. Freeform/unparseable due
 * values never count as due on any date — the structured timestamp
 * is the only authority (undated pending tasks count in the hero
 * only).
 */
fun pendingTasks(
    tasks: List<TaskFfi>,
    hiddenCaptureIds: Set<String> = emptySet(),
): List<TaskFfi> =
    tasks.filter {
        !it.deleted && it.status != "completed" && it.captureId !in hiddenCaptureIds
    }

fun pendingTaskCount(
    tasks: List<TaskFfi>,
    hiddenCaptureIds: Set<String> = emptySet(),
): Int = pendingTasks(tasks, hiddenCaptureIds).size

/**
 * Pending tasks in the OVERDUE TASKS section (ADR-0070): due date
 * before [today]. This is the hero's overdue count, so the number
 * and the section always agree. (Row redness is the finer-grained
 * [taskIsOverdue] at `now` — a task due earlier today renders red
 * in TODAY'S TASKS without joining this count.)
 */
fun overdueTaskCount(
    tasks: List<TaskFfi>,
    today: LocalDate,
    hiddenCaptureIds: Set<String> = emptySet(),
): Int = overdueTasks(tasks, today, hiddenCaptureIds).size

/** The structured due timestamp, per [taskDueDate]'s parsing rules. */
fun taskDueDateTime(task: TaskFfi): LocalDateTime? {
    val raw = task.dueAt?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (raw.contains('T') && (raw.endsWith("Z") || Regex(".*[+-]\\d{2}:\\d{2}$").matches(raw))) {
        return runCatching {
            OffsetDateTime.parse(raw)
                .toInstant()
                .atZone(ZoneId.systemDefault())
                .toLocalDateTime()
        }.getOrNull()
    }
    val normalized = raw.replace(' ', 'T')
    return runCatching { LocalDateTime.parse(normalized) }
        .recoverCatching { LocalDate.parse(normalized.take(10)).atStartOfDay() }
        .getOrNull()
}

/**
 * The local date a task is due, from its structured `due_at`
 * (`YYYY-MM-DDTHH:MM:SS` floating local, a bare date, or RFC 3339 —
 * see core `datetime::parse_local_iso`), or null when absent or
 * unparseable. RFC 3339 offsets convert to the device-local date.
 */
fun taskDueDate(task: TaskFfi): LocalDate? = taskDueDateTime(task)?.toLocalDate()

/**
 * The due label to *display* at [now] (ADR-0069), derived live from
 * the structured `due_at` — mirroring core `format_relative_label`
 * (`Today 18:00`, `Tomorrow 14:00`, `Yesterday 15:00`, weekday within
 * the week, else `YYYY-MM-DD HH:mm`). The stored `due_label` is a
 * snapshot taken at extraction time: a task captured yesterday as
 * "Tomorrow 09:00" and due today would otherwise keep saying
 * "Tomorrow" forever. The stored string is only the fallback for
 * freeform dues that carry no structured timestamp. Nothing here
 * writes back — display derivation only, the synced record is
 * untouched.
 */
fun taskDueLabel(task: TaskFfi, now: LocalDateTime): String {
    val due = taskDueDateTime(task) ?: return task.dueLabel
    val clock = due.format(dueClockFormatter)
    return when (val days = ChronoUnit.DAYS.between(now.toLocalDate(), due.toLocalDate())) {
        0L -> "Today $clock"
        1L -> "Tomorrow $clock"
        -1L -> "Yesterday $clock"
        in 2L..6L -> "${due.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.ENGLISH)} $clock"
        else -> due.format(dueStampFormatter)
    }
}

/** True when [task] is overdue at [now]: stored status, or due time passed. */
fun taskIsOverdue(task: TaskFfi, now: LocalDateTime): Boolean {
    if (task.status == "overdue") return true
    val due = taskDueDateTime(task) ?: return false
    return due < now
}

/**
 * Bucket ordering for pending rows, matching desktop `for_you.rs`
 * `compare_due_ascending`: parsed due datetime ascending, undated
 * tasks last, and the raw `due_at` string only as the tie-breaker
 * between identical timestamps. Sorting raw strings alone is wrong —
 * a space-separated form (`2026-12-07 14:30`) sorts before `T` forms,
 * and an RFC 3339 wire sorts by its characters rather than by the
 * local instant it converts to.
 */
private val compareDueAscending = Comparator<TaskFfi> { a, b ->
    val aDue = taskDueDateTime(a)
    val bDue = taskDueDateTime(b)
    when {
        aDue != null && bDue != null ->
            aDue.compareTo(bDue).takeIf { it != 0 }
                ?: a.dueAt.orEmpty().compareTo(b.dueAt.orEmpty())
        aDue != null -> -1 // dated before undated
        bDue != null -> 1
        else -> a.dueAt.orEmpty().compareTo(b.dueAt.orEmpty())
    }
}

/**
 * Past-row ordering, matching desktop `for_you.rs`
 * `compare_due_descending`: parsed due datetime descending (most
 * recently due first), undated completions last, raw `due_at`
 * descending as the tie-breaker.
 */
private val compareDueDescending = Comparator<TaskFfi> { a, b ->
    val aDue = taskDueDateTime(a)
    val bDue = taskDueDateTime(b)
    when {
        aDue != null && bDue != null ->
            bDue.compareTo(aDue).takeIf { it != 0 }
                ?: b.dueAt.orEmpty().compareTo(a.dueAt.orEmpty())
        aDue != null -> -1 // dated before undated
        bDue != null -> 1
        else -> b.dueAt.orEmpty().compareTo(a.dueAt.orEmpty())
    }
}

/** Pending tasks due on [today], earliest due timestamp first. */
fun todaysTasks(
    tasks: List<TaskFfi>,
    today: LocalDate,
    hiddenCaptureIds: Set<String> = emptySet(),
): List<TaskFfi> =
    pendingTasks(tasks, hiddenCaptureIds)
        .filter { taskDueDate(it) == today }
        .sortedWith(compareDueAscending)

/**
 * Pending tasks due before [today] (yesterday and earlier),
 * earliest (most overdue) first.
 */
fun overdueTasks(
    tasks: List<TaskFfi>,
    today: LocalDate,
    hiddenCaptureIds: Set<String> = emptySet(),
): List<TaskFfi> =
    pendingTasks(tasks, hiddenCaptureIds)
        .filter { taskDueDate(it)?.isBefore(today) == true }
        .sortedWith(compareDueAscending)

/**
 * Pending tasks due after [today] (tomorrow and later),
 * earliest due timestamp first.
 */
fun upcomingTasks(
    tasks: List<TaskFfi>,
    today: LocalDate,
    hiddenCaptureIds: Set<String> = emptySet(),
): List<TaskFfi> =
    pendingTasks(tasks, hiddenCaptureIds)
        .filter { taskDueDate(it)?.isAfter(today) == true }
        .sortedWith(compareDueAscending)

/**
 * Pending tasks without a structured due date (the No date pill
 * bucket): neither overdue, today, nor upcoming — completes the
 * partition of [pendingTasks] so every task counted in the hero
 * is reachable in a filter bucket.
 */
fun undatedTasks(
    tasks: List<TaskFfi>,
    hiddenCaptureIds: Set<String> = emptySet(),
): List<TaskFfi> =
    pendingTasks(tasks, hiddenCaptureIds)
        .filter { taskDueDate(it) == null }

/**
 * Pending tasks due exactly [today] + 1 (the Tomorrow pill
 * bucket, 2026-12-14 filter rework), earliest first.
 */
fun tomorrowsTasks(
    tasks: List<TaskFfi>,
    today: LocalDate,
    hiddenCaptureIds: Set<String> = emptySet(),
): List<TaskFfi> =
    pendingTasks(tasks, hiddenCaptureIds)
        .filter { taskDueDate(it) == today.plusDays(1) }
        .sortedWith(compareDueAscending)

/**
 * Pending tasks due after tomorrow (the Future pill bucket),
 * earliest first.
 */
fun futureTasks(
    tasks: List<TaskFfi>,
    today: LocalDate,
    hiddenCaptureIds: Set<String> = emptySet(),
): List<TaskFfi> =
    pendingTasks(tasks, hiddenCaptureIds)
        .filter { taskDueDate(it)?.isAfter(today.plusDays(1)) == true }
        .sortedWith(compareDueAscending)

/**
 * Completed tasks (the Past pill bucket), most recently due
 * first; undated completions last. Deleted rows never show.
 */
fun completedTasks(
    tasks: List<TaskFfi>,
    hiddenCaptureIds: Set<String> = emptySet(),
): List<TaskFfi> =
    tasks.filter {
        !it.deleted && it.status == "completed" && it.captureId !in hiddenCaptureIds
    }
        .sortedWith(compareDueDescending)
