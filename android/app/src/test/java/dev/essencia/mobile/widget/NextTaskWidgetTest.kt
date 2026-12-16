package dev.essencia.mobile.widget

import dev.essencia.mobile.R
import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import uniffi.essencia_core.TaskFfi

/** ADR-0097 widget selection: earliest future due wins; overdue is
 *  the fallback; undated pending only when nothing is dated. */
class NextTaskWidgetTest {

    private fun task(
        id: String,
        status: String = "upcoming",
        dueAt: String? = null,
        deleted: Boolean = false,
        captureId: String? = null,
    ) = TaskFfi(
        id = id,
        sourceId = "local",
        title = "Task $id",
        dueAt = dueAt,
        dueLabel = "",
        status = status,
        captureId = captureId,
        hlc = "0-0",
        originDevice = "dev",
        deleted = deleted,
    )

    private val now: LocalDateTime = LocalDateTime.of(2026, 12, 14, 12, 0)

    @Test
    fun picksEarliestFutureDue() {
        val tasks = listOf(
            task("later", dueAt = "2026-12-20T09:00:00"),
            task("soon", dueAt = "2026-12-14T15:00:00"),
            task("overdue", status = "overdue", dueAt = "2026-12-13T09:00:00"),
        )
        assertEquals("soon", nextUpcomingTask(tasks, now)?.id)
    }

    @Test
    fun fallsBackToEarliestOverdueWhenNothingFuture() {
        val tasks = listOf(
            task("newer-overdue", dueAt = "2026-12-13T09:00:00"),
            task("older-overdue", dueAt = "2026-12-10T09:00:00"),
        )
        assertEquals("older-overdue", nextUpcomingTask(tasks, now)?.id)
    }

    @Test
    fun undatedPendingOnlyWhenNothingDated() {
        val tasks = listOf(task("undated"), task("dated", dueAt = "2026-12-01T09:00:00"))
        assertEquals("dated", nextUpcomingTask(tasks, now)?.id)
        assertEquals(
            "undated",
            nextUpcomingTask(listOf(task("undated")), now)?.id,
        )
    }

    @Test
    fun completedAndDeletedNeverWin() {
        val tasks = listOf(
            task("done", status = "completed", dueAt = "2026-12-14T13:00:00"),
            task("gone", dueAt = "2026-12-14T13:00:00", deleted = true),
        )
        assertNull(nextUpcomingTask(tasks, now))
        assertNull(nextUpcomingTask(emptyList(), now))
    }
    @Test
    fun trashedCaptureTaskIsSkipped() {
        val tasks = listOf(
            task("hidden", dueAt = "2026-12-14T13:00:00", captureId = "cap-trashed"),
            task("next", dueAt = "2026-12-14T15:00:00"),
        )
        assertEquals(
            "next",
            nextUpcomingTask(tasks, now, setOf("cap-trashed"))?.id,
        )
        assertNull(nextUpcomingTask(tasks.take(1), now, setOf("cap-trashed")))
    }

    @Test
    fun dueTintUsesNightReResolvableColorResources() {
        // RemoteViews.setColor records the RESOURCE id so the widget
        // host re-resolves it from values-night on a night flip; the
        // old recorded argb froze the first-render palette (ADR-0097
        // field bug, 2026-12-14).
        assertEquals(R.color.widget_due_error, widgetDueColorRes(overdue = true))
        assertEquals(R.color.widget_due, widgetDueColorRes(overdue = false))
    }
}
