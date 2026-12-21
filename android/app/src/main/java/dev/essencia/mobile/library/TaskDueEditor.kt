package dev.essencia.mobile.library

import dev.essencia.mobile.home.taskDueDateTime
import dev.essencia.mobile.home.taskDueLabel
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale
import uniffi.essencia_core.TaskFfi

/**
 * Pure helpers for manual task due-date/time editing in the capture
 * inspector (parity gap: desktop Quick Capture's due field). The written
 * stamp is the floating-local `YYYY-MM-DDTHH:MM:SS` shape the core engine
 * and Local API v2 `update_task` use (no zone offset); the stored
 * `dueLabel` is a human snapshot matching the live For You derivation
 * (`taskDueLabel`), so the record reads the same on every shell. Clearing
 * nulls `dueAt` and empties `dueLabel` (Local API null-clear semantics).
 */

// STRICT + absolute year (`uuuu`) so impossible calendar dates like
// `2026-02-31` are rejected, matching chrono's strict Local API parse.
private val dueAtFormatter: DateTimeFormatter =
    DateTimeFormatter
        .ofPattern("uuuu-MM-dd'T'HH:mm:ss", Locale.ENGLISH)
        .withResolverStyle(ResolverStyle.STRICT)

/** Format a due date + optional time as a floating-local
 *  `YYYY-MM-DDTHH:MM:SS` stamp. A null time means all-day (midnight,
 *  `T00:00:00`). */
fun formatTaskDueAt(date: LocalDate, time: LocalTime?): String =
    date.atTime(time ?: LocalTime.MIDNIGHT).format(dueAtFormatter)

/** Strict `YYYY-MM-DDTHH:MM:SS` check — exact length plus a real calendar
 *  parse, mirroring Local API `is_valid_timestamp` (impossible dates like
 *  `2026-02-31` are rejected, as are space-separated or short forms). */
fun isValidTaskDueAt(raw: String): Boolean =
    raw.length == 19 &&
        runCatching { LocalDateTime.parse(raw, dueAtFormatter) }.isSuccess

/** Task carrying a manual due date/time: writes the floating-local `dueAt`
 *  stamp and a fresh human `dueLabel` snapshot (the live For You derivation
 *  at [now]); every other field (id, status, capture link, deleted flag) is
 *  preserved so `CoreHandle.saveTask` re-stamps and sync-logs the record. */
fun taskWithManualDue(
    task: TaskFfi,
    date: LocalDate,
    time: LocalTime?,
    now: LocalDateTime,
): TaskFfi {
    val dueAt = formatTaskDueAt(date, time)
    return task.copy(
        dueAt = dueAt,
        dueLabel = taskDueLabel(task.copy(dueAt = dueAt), now),
    )
}

/** Task with the due date/time cleared: null `dueAt` + empty `dueLabel`,
 *  mirroring Local API `update_task`'s JSON-null clear semantics. */
fun taskWithClearedDue(task: TaskFfi): TaskFfi =
    task.copy(dueAt = null, dueLabel = "")

/**
 * Initial picker time (2026-12-21 patch): a stored non-midnight time is
 * preserved; a missing due or an all-day (midnight) one seeds 09:00 so
 * enabling "Add time" never opens the picker on 00:00.
 */
internal fun initialTaskDueTime(existing: LocalDateTime?): LocalTime =
    existing?.toLocalTime()?.takeIf { it != LocalTime.MIDNIGHT }
        ?: LocalTime.of(9, 0)

/**
 * Whether the task has a due to change or clear (2026-12-21 patch): a
 * structured parseable `dueAt`, or a real free-text `dueLabel`. Blank
 * labels and the pipeline's case-insensitive "No due date" sentinel
 * (`NO_DUE_LABEL`) do not count — they are the no-due state, so the
 * sheet shows SET (not CHANGE) and hides Clear.
 */
internal fun taskHasAnyDue(task: TaskFfi): Boolean {
    if (taskDueDateTime(task) != null) return true
    val label = task.dueLabel.trim()
    return label.isNotEmpty() && !label.equals("No due date", ignoreCase = true)
}