package dev.essencia.mobile.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.essencia_core.TaskFfi
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

/**
 * Manual task due-date/time editing helpers: the written stamp is the
 * floating-local `YYYY-MM-DDTHH:MM:SS` shape the core engine and Local API
 * v2 `update_task` use, the stored `dueLabel` is the live For You human
 * derivation, and clearing nulls both (Local API null-clear semantics).
 */
class TaskDueEditorTest {

    private fun task(dueAt: String? = null, dueLabel: String = "") = TaskFfi(
        id = "task-1",
        sourceId = "local",
        title = "Test task",
        dueAt = dueAt,
        dueLabel = dueLabel,
        status = "upcoming",
        captureId = null,
        hlc = "",
        originDevice = "",
        deleted = false,
    )

    @Test
    fun formatDueAtDateOnlyIsMidnight() {
        assertEquals(
            "2026-12-25T00:00:00",
            formatTaskDueAt(LocalDate.of(2026, 12, 25), null),
        )
    }

    @Test
    fun formatDueAtWithTimeIsFloatingLocal() {
        assertEquals(
            "2026-12-25T18:30:00",
            formatTaskDueAt(LocalDate.of(2026, 12, 25), LocalTime.of(18, 30)),
        )
    }

    @Test
    fun isValidDueAtAcceptsStrictStamps() {
        assertTrue(isValidTaskDueAt("2026-12-25T18:30:00"))
        assertTrue(isValidTaskDueAt("2024-02-29T00:00:00")) // real leap day
        assertTrue(isValidTaskDueAt("1999-01-01T00:00:00"))
    }

    @Test
    fun isValidDueAtRejectsMalformedStamps() {
        assertFalse(isValidTaskDueAt("2026-02-31T00:00:00")) // impossible date
        assertFalse(isValidTaskDueAt("2026-12-25 18:30:00")) // space separator
        assertFalse(isValidTaskDueAt("2026-12-25T18:30")) // too short
        assertFalse(isValidTaskDueAt("2026-12-25")) // date only, no time
        assertFalse(isValidTaskDueAt("")) // empty
    }

    @Test
    fun manualDueWritesStampAndTodayLabel() {
        val now = LocalDateTime.of(2026, 12, 21, 9, 0)
        val updated = taskWithManualDue(
            task(),
            LocalDate.of(2026, 12, 21),
            LocalTime.of(18, 0),
            now,
        )
        assertEquals("2026-12-21T18:00:00", updated.dueAt)
        assertEquals("Today 18:00", updated.dueLabel)
    }

    @Test
    fun manualDueTomorrowDateOnlyLabel() {
        val now = LocalDateTime.of(2026, 12, 21, 9, 0)
        val updated = taskWithManualDue(
            task(),
            LocalDate.of(2026, 12, 22),
            null,
            now,
        )
        assertEquals("2026-12-22T00:00:00", updated.dueAt)
        assertEquals("Tomorrow 00:00", updated.dueLabel)
    }

    @Test
    fun manualDuePreservesOtherFields() {
        val now = LocalDateTime.of(2026, 12, 21, 9, 0)
        val original = task(dueAt = "2026-12-20T10:00:00", dueLabel = "Yesterday 10:00")
        val updated = taskWithManualDue(
            original,
            LocalDate.of(2026, 12, 23),
            LocalTime.of(9, 15),
            now,
        )
        assertEquals("task-1", updated.id)
        assertEquals("Test task", updated.title)
        assertEquals("upcoming", updated.status)
        assertFalse(updated.deleted)
        assertEquals("2026-12-23T09:15:00", updated.dueAt)
    }

    @Test
    fun clearedDueNullsStampAndLabel() {
        val cleared = taskWithClearedDue(
            task(dueAt = "2026-12-25T18:00:00", dueLabel = "Tomorrow 18:00"),
        )
        assertNull(cleared.dueAt)
        assertEquals("", cleared.dueLabel)
        assertEquals("task-1", cleared.id)
        assertEquals("upcoming", cleared.status)
    }

    @Test
    fun initialTimePreservesNonMidnightAndSeedsNine() {
        assertEquals(
            LocalTime.of(18, 30),
            initialTaskDueTime(LocalDateTime.of(2026, 12, 21, 18, 30)),
        )
        // Missing due and all-day (midnight) stamps both seed 09:00.
        assertEquals(LocalTime.of(9, 0), initialTaskDueTime(null))
        assertEquals(
            LocalTime.of(9, 0),
            initialTaskDueTime(LocalDateTime.of(2026, 12, 21, 0, 0)),
        )
    }

    @Test
    fun hasAnyDueCountsStructuredStampAndRealLabels() {
        assertTrue(taskHasAnyDue(task(dueAt = "2026-12-25T18:00:00")))
        assertTrue(taskHasAnyDue(task(dueLabel = "Friday")))
        assertFalse(taskHasAnyDue(task()))
        assertFalse(taskHasAnyDue(task(dueLabel = "No due date")))
        assertFalse(taskHasAnyDue(task(dueLabel = "no due date")))
        assertFalse(taskHasAnyDue(task(dueLabel = "  ")))
    }
}