package dev.essencia.mobile.home

import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.essencia_core.TaskFfi

/**
 * Due-task reminder planning (ADR-0099): single-chain exact alarms
 * at due−30min for timed pending tasks only, deduped per task@due.
 */
class TaskRemindersTest {

    private fun task(
        id: String,
        status: String = "upcoming",
        dueAt: String? = null,
        deleted: Boolean = false,
    ) = TaskFfi(
        id = id,
        sourceId = "local",
        title = "Task $id",
        dueAt = dueAt,
        dueLabel = "",
        status = status,
        captureId = null,
        hlc = "0-0",
        originDevice = "dev",
        deleted = deleted,
    )

    private val now: LocalDateTime = LocalDateTime.of(2026, 12, 15, 12, 0)

    @Test
    fun planPicksEarliestTimedFutureDueAtLeadTime() {
        val tasks = listOf(
            task("later", dueAt = "2026-12-15T18:00:00"),
            task("soon", dueAt = "2026-12-15T13:00:00"),
        )
        val plan = nextReminderPlan(tasks, now, emptySet())
        assertEquals("soon", plan?.taskId)
        assertEquals(LocalDateTime.of(2026, 12, 15, 12, 30), plan?.alarmAt)
        assertEquals("soon@2026-12-15T13:00:00", plan?.key)
    }

    @Test
    fun dateOnlyAndUndatedNeverPlan() {
        val tasks = listOf(
            task("undated"),
            task("date-only", dueAt = "2026-12-16"),
            task("date-only-time", dueAt = "2026-12-16T00:00:00"),
        )
        assertNull(nextReminderPlan(tasks, now, emptySet()))
        assertTrue(dueSoonTasks(tasks, now, emptySet()).isEmpty())
    }

    @Test
    fun overdueCompletedDeletedNeverPlan() {
        val tasks = listOf(
            task("overdue", dueAt = "2026-12-15T11:00:00"),
            task("done", status = "completed", dueAt = "2026-12-15T13:00:00"),
            task("gone", dueAt = "2026-12-15T13:00:00", deleted = true),
        )
        assertNull(nextReminderPlan(tasks, now, emptySet()))
    }

    @Test
    fun notifiedKeysAreSkippedAndDueKeyChangesReplan() {
        val tasks = listOf(
            task("soon", dueAt = "2026-12-15T13:00:00"),
            task("later", dueAt = "2026-12-15T18:00:00"),
        )
        val notified = setOf(reminderKey(tasks[0]))
        assertEquals("later", nextReminderPlan(tasks, now, notified)?.taskId)
        // Same task rescheduled to a new due time is a new key.
        val moved = listOf(task("soon", dueAt = "2026-12-15T14:00:00"))
        assertEquals(
            "soon",
            nextReminderPlan(moved, now, notified)?.taskId,
        )
    }

    @Test
    fun dueInsideLeadWindowPlansForImmediateFire() {
        val tasks = listOf(task("imminent", dueAt = "2026-12-15T12:10:00"))
        val plan = nextReminderPlan(tasks, now, emptySet())
        assertEquals("imminent", plan?.taskId)
        // Alarm instant is already past: setExact fires promptly,
        // which is the desired "due very soon" announcement.
        assertEquals(LocalDateTime.of(2026, 12, 15, 11, 40), plan?.alarmAt)
    }

    @Test
    fun dueSoonWindowCoversLeadPlusSlackSorted() {
        val tasks = listOf(
            task("in-40m", dueAt = "2026-12-15T12:40:00"),
            task("in-20m", dueAt = "2026-12-15T12:20:00"),
            task("overdue", dueAt = "2026-12-15T11:59:00"),
        )
        // in-40m is outside (now, now+35m]; in-20m is inside.
        assertEquals(
            listOf("in-20m"),
            dueSoonTasks(tasks, now, emptySet()).map { it.id },
        )
        // Notified keys suppress re-announcement.
        val notified = setOf(reminderKey(tasks[1]))
        assertTrue(dueSoonTasks(tasks, now, notified).isEmpty())
    }

    @Test
    fun notificationIdsAreDisjointFromCaptureNotification() {
        // CaptureNotification pins id 4711; the old base 4700 + hash
        // band (0..1023) covered it, so a reminder could replace the
        // capture-in-progress notification. The 10_000 band must
        // never reach 4711 and stays clear of SyncService id 41 too.
        val ids = (0..5_000).map {
            TaskReminderScheduler.reminderNotificationId("task-$it")
        }
        assertTrue(ids.none { it == 4711 })
        assertTrue(ids.none { it == 41 })
        assertTrue(ids.all { it in 10_000..11_023 })
    }

    @Test
    fun receiverSplitAnswersOnlyItsOwnIntents() {
        // 2026-12-22 security split: the non-exported alarm receiver
        // answers only our own fire action, and the exported receiver
        // answers only the three protected system broadcasts. Neither
        // may act on the other's intent — an exported receiver that ran
        // arbitrary actions would be a remote trigger for vault work.
        val alarm = TaskReminderScheduler.FIRE_ACTION
        assertTrue(isReminderAlarmAction(alarm))
        assertFalse(isReminderAlarmAction(android.content.Intent.ACTION_BOOT_COMPLETED))
        assertFalse(isReminderAlarmAction(null))
        assertFalse(isReminderAlarmAction("dev.essencia.mobileDEBUG"))

        assertTrue(
            isReminderSystemAction(android.content.Intent.ACTION_BOOT_COMPLETED),
        )
        assertTrue(isReminderSystemAction(android.content.Intent.ACTION_TIME_CHANGED))
        assertTrue(
            isReminderSystemAction(android.content.Intent.ACTION_TIMEZONE_CHANGED),
        )
        assertFalse(isReminderSystemAction(alarm))
        assertFalse(isReminderSystemAction(null))
        assertFalse(isReminderSystemAction("android.intent.action.PACKAGE_REPLACED"))
    }
}
