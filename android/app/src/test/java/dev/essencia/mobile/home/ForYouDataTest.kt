package dev.essencia.mobile.home

import java.time.LocalDate
import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
        captureId: String? = null,
    ) = TaskFfi(
        id = id,
        sourceId = "local",
        title = "Task $id",
        dueAt = dueAt,
        dueLabel = dueLabel,
        status = status,
        captureId = captureId,
        hlc = "0-0",
        originDevice = "dev",
        deleted = deleted,
    )

    private val today: LocalDate = LocalDate.of(2026, 12, 11)

    @Test
    fun pendingCountsUpcomingAndOverdueOnly() {
        val tasks = listOf(
            task("a"),
            task("b", status = "overdue", dueAt = "2026-12-10T09:00:00"),
            task("c", status = "completed"),
            task("d", deleted = true),
        )
        assertEquals(2, pendingTaskCount(tasks))
        // Hero overdue count = OVERDUE TASKS section size (ADR-0070).
        assertEquals(1, overdueTaskCount(tasks, today))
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
    fun overdueAndUpcomingPartitionPendingTasksByDueDate() {
        // today = 2026-12-11 (ADR-0070): overdue is yesterday and
        // earlier, upcoming is tomorrow and later, each earliest
        // first; completed/deleted/undated/freeform never section.
        val tasks = listOf(
            task("in-3-days", dueAt = "2026-12-14T09:00:00"),
            task("yesterday", dueAt = "2026-12-10T18:00:00"),
            task("done-yesterday", status = "completed", dueAt = "2026-12-10T09:00:00"),
            task("tomorrow", dueAt = "2026-12-12T09:00:00"),
            task("last-week", dueAt = "2026-12-04T09:00:00"),
            task("deleted-tomorrow", deleted = true, dueAt = "2026-12-12T10:00:00"),
            task("today-task", dueAt = "2026-12-11T09:00:00"),
            task("undated"),
            task("freeform", dueLabel = "someday"),
        )
        assertEquals(
            listOf("last-week", "yesterday"),
            overdueTasks(tasks, today).map { it.id },
        )
        assertEquals(listOf("today-task"), todaysTasks(tasks, today).map { it.id })
        assertEquals(
            listOf("tomorrow", "in-3-days"),
            upcomingTasks(tasks, today).map { it.id },
        )
    }

    @Test
    fun tomorrowFutureAndCompletedBucketsPartitionPendingTasks() {
        // Filter-pill buckets (2026-12-14): Tomorrow is exactly
        // today+1, Future is after that, Past is completed tasks
        // newest-due first (undated last, deleted excluded).
        val tasks = listOf(
            task("in-10-days", dueAt = "2026-12-21T09:00:00"),
            task("tomorrow", dueAt = "2026-12-12T09:00:00"),
            task("in-3-days", dueAt = "2026-12-14T09:00:00"),
            task("today-task", dueAt = "2026-12-11T09:00:00"),
            task("done-old", status = "completed", dueAt = "2026-12-01T09:00:00"),
            task("done-recent", status = "completed", dueAt = "2026-12-10T09:00:00"),
            task("done-undated", status = "completed"),
            task("done-deleted", status = "completed", deleted = true, dueAt = "2026-12-10T09:00:00"),
        )
        assertEquals(
            listOf("tomorrow"),
            tomorrowsTasks(tasks, today).map { it.id },
        )
        assertEquals(
            listOf("in-3-days", "in-10-days"),
            futureTasks(tasks, today).map { it.id },
        )
        assertEquals(
            listOf("done-recent", "done-old", "done-undated"),
            completedTasks(tasks).map { it.id },
        )
    }

    @Test
    fun undatedTasksBucketCoversNullBlankAndFreeformDues() {
        // No date pill (2026-12-23 handout): open tasks whose dueAt
        // is null, blank, or freeform; completed/deleted/hidden rows
        // stay out like every other pending bucket.
        val tasks = listOf(
            task("null-due"),
            task("blank-due", dueAt = ""),
            task("freeform", dueLabel = "someday"),
            task("dated", dueAt = "2026-12-11T09:00:00"),
            task("done", status = "completed"),
            task("gone", deleted = true),
            task("hidden", captureId = "cap-trashed"),
        )
        assertEquals(
            listOf("null-due", "blank-due", "freeform"),
            undatedTasks(tasks, setOf("cap-trashed")).map { it.id },
        )
    }

    @Test
    fun overdueTodayUpcomingUndatedStrictlyPartitionPending() {
        val tasks = listOf(
            task("yesterday", dueAt = "2026-12-10T18:00:00"),
            task("today-task", dueAt = "2026-12-11T09:00:00"),
            task("tomorrow", dueAt = "2026-12-12T09:00:00"),
            task("undated"),
            task("freeform", dueLabel = "someday"),
            task("done", status = "completed", dueAt = "2026-12-11T08:00:00"),
            task("deleted", deleted = true),
        )
        val pending = pendingTasks(tasks)
        val partitionSize = overdueTasks(tasks, today).size +
            todaysTasks(tasks, today).size +
            upcomingTasks(tasks, today).size +
            undatedTasks(tasks).size
        assertEquals(pending.size, partitionSize)
        // Disjoint too: every pending task appears exactly once.
        val ids = (overdueTasks(tasks, today) +
            todaysTasks(tasks, today) +
            upcomingTasks(tasks, today) +
            undatedTasks(tasks)).map { it.id }.sorted()
        assertEquals(pending.map { it.id }.sorted(), ids)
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

    @Test
    fun dueLabelIsDerivedLiveFromDueAtNotTheStoredSnapshot() {
        // Captured yesterday: the stored label said "Tomorrow 09:00"
        // and froze. Display must re-derive against `now` (ADR-0069).
        val stale = task("x", dueAt = "2026-12-11T09:00:00", dueLabel = "Tomorrow 09:00")
        assertEquals(
            "Today 09:00",
            taskDueLabel(stale, LocalDateTime.of(2026, 12, 11, 10, 0)),
        )
        assertEquals(
            "Yesterday 09:00",
            taskDueLabel(stale, LocalDateTime.of(2026, 12, 12, 10, 0)),
        )
        assertEquals(
            "Friday 09:00",
            taskDueLabel(stale, LocalDateTime.of(2026, 12, 6, 10, 0)),
        )
        assertEquals(
            "2027-01-02 08:00",
            taskDueLabel(
                task("y", dueAt = "2027-01-02T08:00:00", dueLabel = "Holiday"),
                LocalDateTime.of(2026, 12, 11, 10, 0),
            ),
        )
        // Freeform dues keep their stored label verbatim.
        assertEquals(
            "someday",
            taskDueLabel(
                task("z", dueLabel = "someday"),
                LocalDateTime.of(2026, 12, 11, 10, 0),
            ),
        )
    }

    @Test
    fun overdueTurnsTrueWhenTheDueTimePasses() {
        val task = task("x", dueAt = "2026-12-11T09:00:00")
        assertFalse(taskIsOverdue(task, LocalDateTime.of(2026, 12, 11, 8, 0)))
        assertTrue(taskIsOverdue(task, LocalDateTime.of(2026, 12, 11, 10, 0)))
        // …but a task due today is not in the OVERDUE section/count
        // (date partition, ADR-0070) — it renders red in TODAY'S.
        assertEquals(0, overdueTaskCount(listOf(task), today))
    }
    @Test
    fun mixedDueFormatsSortByParsedInstantNotRawText() {
        // Desktop parity (for_you.rs): raw `due_at` is not an
        // ordering — space-separated forms sort before `T` forms in
        // text, and an RFC 3339 wire sorts by its characters rather
        // than by the local instant it converts to. Pin the zone so
        // the RFC 3339 conversions are deterministic.
        val savedZone = java.util.TimeZone.getDefault()
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"))
            val tasks = listOf(
                task("space-evening", dueAt = "2026-12-11 18:00"),
                task("wire-late", dueAt = "2026-12-11T23:30:00Z"),
                task("t-morning", dueAt = "2026-12-11T09:00:00"),
                task("wire-offset-morning", dueAt = "2026-12-11T07:00:00+02:00"),
                task(
                    "done-t-evening",
                    status = "completed",
                    dueAt = "2026-12-11T18:00:00",
                ),
                task(
                    "done-space-evening",
                    status = "completed",
                    dueAt = "2026-12-11 18:00",
                ),
                task(
                    "done-earlier",
                    status = "completed",
                    dueAt = "2026-12-09T10:00:00",
                ),
            )
            // Parsed instants: 05:00 (offset), 09:00 (T), 18:00 (space),
            // 23:30 (Z) — raw text would have put the 18:00 space form first.
            assertEquals(
                listOf("wire-offset-morning", "t-morning", "space-evening", "wire-late"),
                todaysTasks(tasks, today).map { it.id },
            )
            // Past: most recently due first; the equal 18:00 tie breaks
            // on raw `due_at` descending ("T…" > " 18:00"), T-form first.
            assertEquals(
                listOf("done-t-evening", "done-space-evening", "done-earlier"),
                completedTasks(tasks).map { it.id },
            )
        } finally {
            java.util.TimeZone.setDefault(savedZone)
        }
    }

    @Test
    fun trashedCaptureTasksHiddenFromPendingAndCompleted() {
        // Desktop visible_tasks parity: trash hides linked tasks
        // by visibility (rows remain; restore reveals them).
        val tasks = listOf(
            task("visible", captureId = "cap-live"),
            task("hidden", captureId = "cap-trashed"),
            task("hidden-done", status = "completed", captureId = "cap-trashed"),
            task("visible-done", status = "completed", captureId = "cap-live"),
        )
        val hidden = setOf("cap-trashed")
        assertEquals(
            listOf("visible"),
            pendingTasks(tasks, hidden).map { it.id },
        )
        assertEquals(
            listOf("visible-done"),
            completedTasks(tasks, hidden).map { it.id },
        )
        // Default (no hidden set) keeps legacy behaviour.
        assertEquals(2, pendingTasks(tasks).size)
    }
}
