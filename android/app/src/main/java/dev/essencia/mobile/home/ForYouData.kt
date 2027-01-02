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
private val ISO_OFFSET_REGEX = Regex(".*[+-]\\d{2}:\\d{2}$")

/** Pre-parsed task row fields for single-pass For You partitioning and rendering. */
data class ForYouTaskItem(
    val task: TaskFfi,
    val dueDateTime: LocalDateTime?,
    val isOverdue: Boolean,
    val dueLabel: String,
)

/** Single-pass partitioned buckets for the For You tab. */
data class ForYouPartitions(
    val pending: List<ForYouTaskItem>,
    val overdue: List<ForYouTaskItem>,
    val todays: List<ForYouTaskItem>,
    val upcoming: List<ForYouTaskItem>,
    val undated: List<ForYouTaskItem>,
    val tomorrows: List<ForYouTaskItem>,
    val future: List<ForYouTaskItem>,
    val completed: List<ForYouTaskItem>,
)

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
    if (raw.contains('T') && (raw.endsWith("Z") || ISO_OFFSET_REGEX.matches(raw))) {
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
private fun formatDueLabel(
    task: TaskFfi,
    due: LocalDateTime?,
    today: LocalDate,
): String {
    if (due == null) return task.dueLabel
    val clock = due.format(dueClockFormatter)
    return when (val days = ChronoUnit.DAYS.between(today, due.toLocalDate())) {
        0L -> "Today $clock"
        1L -> "Tomorrow $clock"
        -1L -> "Yesterday $clock"
        in 2L..6L -> "${due.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.ENGLISH)} $clock"
        else -> due.format(dueStampFormatter)
    }
}

fun taskDueLabel(task: TaskFfi, now: LocalDateTime): String =
    formatDueLabel(task, taskDueDateTime(task), now.toLocalDate())

private fun isTaskOverdue(
    task: TaskFfi,
    due: LocalDateTime?,
    now: LocalDateTime,
): Boolean {
    if (task.status == "overdue") return true
    return due != null && due < now
}

/** True when [task] is overdue at [now]: stored status, or due time passed. */
fun taskIsOverdue(task: TaskFfi, now: LocalDateTime): Boolean =
    isTaskOverdue(task, taskDueDateTime(task), now)

private val compareItemDueAscending = Comparator<ForYouTaskItem> { a, b ->
    val aDue = a.dueDateTime
    val bDue = b.dueDateTime
    when {
        aDue != null && bDue != null ->
            aDue.compareTo(bDue).takeIf { it != 0 }
                ?: a.task.dueAt.orEmpty().compareTo(b.task.dueAt.orEmpty())
        aDue != null -> -1 // dated before undated
        bDue != null -> 1
        else -> a.task.dueAt.orEmpty().compareTo(b.task.dueAt.orEmpty())
    }
}

private val compareItemDueDescending = Comparator<ForYouTaskItem> { a, b ->
    val aDue = a.dueDateTime
    val bDue = b.dueDateTime
    when {
        aDue != null && bDue != null ->
            bDue.compareTo(aDue).takeIf { it != 0 }
                ?: b.task.dueAt.orEmpty().compareTo(a.task.dueAt.orEmpty())
        aDue != null -> -1 // dated before undated
        bDue != null -> 1
        else -> b.task.dueAt.orEmpty().compareTo(a.task.dueAt.orEmpty())
    }
}

/**
 * Single-pass partitioner for the For You tab: parses each visible
 * task's `due_at` once, derives `isOverdue` and `dueLabel` once,
 * buckets all pending and completed tasks, and sorts using the cached
 * [LocalDateTime] instead of re-parsing in comparator calls.
 */
fun computeForYouPartitions(
    tasks: List<TaskFfi>,
    today: LocalDate,
    hiddenCaptureIds: Set<String> = emptySet(),
    now: LocalDateTime = today.atStartOfDay(),
): ForYouPartitions {
    val tomorrow = today.plusDays(1)
    val pending = ArrayList<ForYouTaskItem>()
    val overdue = ArrayList<ForYouTaskItem>()
    val todays = ArrayList<ForYouTaskItem>()
    val undated = ArrayList<ForYouTaskItem>()
    val tomorrows = ArrayList<ForYouTaskItem>()
    val future = ArrayList<ForYouTaskItem>()
    val completed = ArrayList<ForYouTaskItem>()

    for (task in tasks) {
        if (task.deleted || task.captureId in hiddenCaptureIds) continue
        val due = taskDueDateTime(task)
        val dueDate = due?.toLocalDate()
        val label = formatDueLabel(task, due, today)
        if (task.status == "completed") {
            completed.add(
                ForYouTaskItem(
                    task = task,
                    dueDateTime = due,
                    isOverdue = false,
                    dueLabel = label,
                ),
            )
            continue
        }
        val item = ForYouTaskItem(
            task = task,
            dueDateTime = due,
            isOverdue = isTaskOverdue(task, due, now),
            dueLabel = label,
        )
        pending.add(item)
        when {
            dueDate == null -> undated.add(item)
            dueDate.isBefore(today) -> overdue.add(item)
            dueDate == today -> todays.add(item)
            dueDate == tomorrow -> tomorrows.add(item)
            else -> future.add(item)
        }
    }

    overdue.sortWith(compareItemDueAscending)
    todays.sortWith(compareItemDueAscending)
    tomorrows.sortWith(compareItemDueAscending)
    future.sortWith(compareItemDueAscending)
    completed.sortWith(compareItemDueDescending)

    return ForYouPartitions(
        pending = pending,
        overdue = overdue,
        todays = todays,
        // Every tomorrow date precedes every future date, so concatenation preserves ascending order.
        upcoming = tomorrows + future,
        undated = undated,
        tomorrows = tomorrows,
        future = future,
        completed = completed,
    )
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
