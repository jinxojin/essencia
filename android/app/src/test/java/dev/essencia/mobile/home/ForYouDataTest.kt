package dev.essencia.mobile.home

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import uniffi.essencia_core.TaskFfi

/** ADR-0017 derivations: pending counts and today's tasks. */
class ForYouDataTest {

    private fun task(
        id: String,
        status: String = "upcoming",
        dueAt: String? = null,
        dueLabel: String = "",
        deleted: Boolean = false,
    ) = TaskFfi(
        id = id,
        sourceId = "local",
        title = "Task $id",
        dueAt = dueAt,
        dueLabel = dueLabel,
        status = status,
        captureId = null,
        hlc = "0-0",
        originDevice = "dev",
        deleted = deleted,
    )

    private val today: LocalDate = LocalDate.of(2026, 12, 11)

    @Test
    fun pendingCountsUpcomingAndOverdueOnly() {
        val tasks = listOf(
            task("a"),
            task("b", status = "overdue"),
            task("c", status = "completed"),
            task("d", deleted = true),
        )
        assertEquals(2, pendingTaskCount(tasks))
        assertEquals(1, overdueTaskCount(tasks))
        assertEquals(listOf("a", "b"), pendingTasks(tasks).map { it.id })
    }

    @Test
    fun todaysTasksArePendingDueTodayEarliestFirst() {
        val tasks = listOf(
            task("late", dueAt = "2026-12-11T18:00:00"),
            task("early", dueAt = "2026-12-11T09:30:00"),
            task("tomorrow", dueAt = "2026-12-12T09:00:00"),
            task("done-today", status = "completed", dueAt = "2026-12-11T08:00:00"),
            task("overdue-today", status = "overdue", dueAt = "2026-12-11T07:15:00"),
            task("no-due"),
            task("freeform", dueLabel = "someday"),
        )
        assertEquals(
            listOf("overdue-today", "early", "late"),
            todaysTasks(tasks, today).map { it.id },
        )
    }

    @Test
    fun dueDateParsesWireShapesAndRejectsFreeform() {
        assertEquals(today, taskDueDate(task("x", dueAt = "2026-12-11T18:00:00")))
        assertEquals(today, taskDueDate(task("x", dueAt = "2026-12-11 18:00")))
        assertEquals(today, taskDueDate(task("x", dueAt = "2026-12-11")))
        assertNull(taskDueDate(task("x", dueAt = "Today 18:00")))
        assertNull(taskDueDate(task("x", dueAt = null)))
        assertNull(taskDueDate(task("x", dueAt = "")))
        assertNull(taskDueDate(task("x", dueAt = "2026-13-40T99:99:99")))
    }
}
