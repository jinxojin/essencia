package dev.essencia.mobile.home

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.essencia.mobile.EssenciaActivity
import dev.essencia.mobile.identity.loadIdentityOrNull
import dev.essencia.mobile.theme.EssenciaIcons
import dev.essencia.mobile.theme.UiIcon
import dev.essencia.mobile.trash.TRASH_LIST_LIMIT
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_core.TaskFfi

/**
 * Opt-in due-task reminders (ADR-0099): one notification 30 minutes
 * before a task's due time, for pending tasks with a real timed
 * `due_at` only (never derived date labels, never date-only dues).
 * Default OFF; exact alarms need the system grant — without it the
 * scheduler simply never arms (the settings row explains why).
 *
 * Single-chain scheduling: at most one alarm is ever outstanding,
 * for the earliest not-yet-notified timed due. Firing notifies
 * every task due within the lead window, marks each notified
 * (persisted `task@due_at` keys, so reschedules/boot never
 * re-notify), then recomputes the next alarm. Recomputed on task
 * reloads (scaffold), toggle changes, and boot/time changes.
 */

/** Minutes before due time at which the reminder fires. */
internal const val REMINDER_LEAD_MINUTES: Long = 30L

/** Dedupe key for one task at one due instant. */
internal fun reminderKey(task: TaskFfi): String = "${task.id}@${task.dueAt.orEmpty()}"

/**
 * The task's structured due time when it carries an actual clock
 * time. Date-only dues parse to midnight in [taskDueDateTime] and
 * are excluded — a reminder at 23:30 the night before a dateless
 * "due Dec 20" would be noise, not a deadline.
 */
internal fun timedDue(task: TaskFfi): LocalDateTime? {
    val due = taskDueDateTime(task) ?: return null
    val midnight = due.hour == 0 && due.minute == 0 && due.second == 0 && due.nano == 0
    return if (midnight) null else due
}

/** The next alarm to arm, or null when nothing qualifies. */
internal data class ReminderPlan(
    val taskId: String,
    val key: String,
    val due: LocalDateTime,
    val alarmAt: LocalDateTime,
)

internal fun nextReminderPlan(
    tasks: List<TaskFfi>,
    now: LocalDateTime,
    notifiedKeys: Set<String>,
): ReminderPlan? =
    pendingTasks(tasks)
        .mapNotNull { task ->
            val due = timedDue(task) ?: return@mapNotNull null
            if (!due.isAfter(now)) return@mapNotNull null
            val key = reminderKey(task)
            if (key in notifiedKeys) return@mapNotNull null
            ReminderPlan(
                taskId = task.id,
                key = key,
                due = due,
                alarmAt = due.minusMinutes(REMINDER_LEAD_MINUTES),
            )
        }
        .minByOrNull { it.due }

/**
 * Tasks to notify right now: timed dues within
 * (now, now + lead + slack], not yet notified, earliest first.
 * The slack covers exact-alarm delivery jitter so a fire that
 * lands a few minutes late still announces the due.
 */
internal fun dueSoonTasks(
    tasks: List<TaskFfi>,
    now: LocalDateTime,
    notifiedKeys: Set<String>,
): List<TaskFfi> {
    val windowEnd = now.plusMinutes(REMINDER_LEAD_MINUTES + 5)
    return pendingTasks(tasks)
        .filter { task ->
            val due = timedDue(task) ?: return@filter false
            due.isAfter(now) && !due.isAfter(windowEnd) &&
                reminderKey(task) !in notifiedKeys
        }
        .sortedBy { timedDue(it) }
}

object TaskReminderScheduler {

    private const val ACTION_FIRE = "dev.essencia.mobile.action.TASK_REMINDER"
    private const val REQUEST_CODE = 4702

    /** Open-app PendingIntent request code (2026-12-30 routing handout):
     *  disjoint from every other activity deep-link (capture 0, sync 1,
     *  local API 3, tape 4, tape tile 5). PendingIntent identity ignores
     *  extras, so a shared code let the last writer clobber this tap's
     *  mode. */
    internal const val OPEN_ACTIVITY_REQUEST_CODE = 2
    private const val CHANNEL_ID = "task_reminders"
    // Notification ids must stay disjoint from every other posted
    // notification: CaptureNotification pins 4711, and the old base
    // 4700 + hash band (0..1023) covered it — a reminder could have
    // silently replaced the capture-in-progress notification. The
    // 10_000 base tops out at 11_023, clear of every other id.
    internal const val NOTIFICATION_ID_BASE = 10_000

    /** The notification id one task's reminder occupies. */
    internal fun reminderNotificationId(taskId: String): Int =
        NOTIFICATION_ID_BASE + (taskId.hashCode() and 0x3FF)

    private const val PREFS_NAME = "essencia_task_reminders"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_NOTIFIED = "notified_keys"

    /** Whether the user opted in (default OFF). */
    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, false)

    /** Persists the opt-in; arms the chain or cancels the alarm. */
    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).commit()
        if (enabled) {
            rescheduleAsync(context)
        } else {
            cancelAlarm(context)
        }
    }

    /** Exact-alarm grant state (API 31+; the app's minSdk is 31). */
    fun canScheduleExact(context: Context): Boolean =
        context.getSystemService(AlarmManager::class.java)
            ?.canScheduleExactAlarms() ?: false

    /**
     * Recomputes the alarm chain from the live vault. Blocking
     * (opens the workspace) — callers use [rescheduleAsync] or an
     * IO thread.
     */
    fun computeAndSchedule(context: Context) {
        if (!isEnabled(context) || !canScheduleExact(context)) {
            cancelAlarm(context)
            return
        }
        val tasks = loadTasks(context)
        if (tasks == null) {
            cancelAlarm(context)
            return
        }
        val plan = nextReminderPlan(tasks, LocalDateTime.now(), notifiedKeys(context))
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
        val pending = alarmPendingIntent(context)
        if (plan == null) {
            alarmManager.cancel(pending)
            return
        }
        try {
            alarmManager.setExactAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                plan.alarmAt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(),
                pending,
            )
        } catch (e: Exception) {
            // Grant revoked between check and arm: stay disarmed,
            // the settings row surfaces the permission state.
            alarmManager.cancel(pending)
        }
    }

    /** Fire-and-forget recompute on a daemon thread. */
    fun rescheduleAsync(context: Context) {
        val appContext = context.applicationContext
        Thread({ computeAndSchedule(appContext) }, "essencia-task-reminders")
            .apply { isDaemon = true }
            .start()
    }

    fun cancelAlarm(context: Context) {
        context.getSystemService(AlarmManager::class.java)?.cancel(alarmPendingIntent(context))
    }

    internal fun notifiedKeys(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_NOTIFIED, emptySet()).orEmpty().toSet()

    internal fun markNotified(context: Context, key: String) {
        val updated = notifiedKeys(context).toMutableSet().apply { add(key) }
        prefs(context).edit().putStringSet(KEY_NOTIFIED, updated).commit()
    }

    /**
     * Posts the reminder for [task] (unless notifications are
     * permission-denied, in which case the caller still marks it
     * notified so the chain keeps moving).
     */
    internal fun notifyTask(context: Context, task: TaskFfi, now: LocalDateTime) {
        ensureChannel(context)
        val label = taskDueLabel(task, now)
        val openIntent = PendingIntent.getActivity(
            context,
            OPEN_ACTIVITY_REQUEST_CODE,
            Intent(context, EssenciaActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(
                EssenciaIcons.resource(EssenciaIcons.savedIconPack(context), UiIcon.Calendar),
            )
            .setContentTitle(task.title.ifBlank { "(untitled task)" })
            .setContentText(label)
            .setStyle(NotificationCompat.BigTextStyle().bigText(label))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.notify(reminderNotificationId(task.id), notification)
    }

    private fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Task reminders",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ),
            )
        }
    }

    private fun alarmPendingIntent(context: Context): PendingIntent {
        // Explicit component (2026-12-22 security): the alarm targets the
        // non-exported receiver, so no other app can fire a reminder.
        val intent = Intent(context, TaskReminderAlarmReceiver::class.java)
            .setAction(ACTION_FIRE)
        return PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    /**
     * Live vault read (the widget cold-open pattern): identity →
     * open → list → close. Null when no workspace exists yet.
     * Blocking — off-main-thread callers only.
     */
    internal fun loadTasks(context: Context): List<TaskFfi>? {
        val appContext = context.applicationContext
        val identity = loadIdentityOrNull(appContext) ?: return null
        val core = CoreHandle.open(
            File(appContext.filesDir, "essencia.db").absolutePath,
            identity.deviceId,
            identity.vaultKeyBase64,
        )
        return try {
            // Visibility parity with desktop visible_tasks: tasks
            // extracted from a trashed capture never remind.
            val hidden = core.listTrashedCaptures(TRASH_LIST_LIMIT).map { it.id }.toSet()
            core.listTasks(200u).filter { it.captureId !in hidden }
        } finally {
            core.close()
        }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    internal const val FIRE_ACTION = ACTION_FIRE
}

/** True for our own alarm action — the only intent the alarm receiver
 *  answers. Pure, so the split is unit-tested. */
internal fun isReminderAlarmAction(action: String?): Boolean =
    action == TaskReminderScheduler.FIRE_ACTION

/** True for the protected system broadcasts that re-arm the chain
 *  after a reboot or a clock/timezone change. Pure, so the split is
 *  unit-tested: anything else is ignored by the exported receiver.
 *  [Intent.ACTION_TIME_CHANGED] carries the value `TIME_SET`, matching
 *  the manifest action names. */
internal fun isReminderSystemAction(action: String?): Boolean =
    action == Intent.ACTION_BOOT_COMPLETED ||
        action == Intent.ACTION_TIME_CHANGED ||
        action == Intent.ACTION_TIMEZONE_CHANGED

/**
 * Our own AlarmManager fire (ADR-0099). Not exported (manifest), so no
 * other app can trigger a reminder: the intent names this component
 * explicitly. Notifies every task due inside the lead window, marks
 * them notified, then re-arms the chain. Work runs under `goAsync` on a
 * thread — the vault read must never block the broadcast main thread.
 */
class TaskReminderAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (!isReminderAlarmAction(intent?.action)) return
        val appContext = context.applicationContext
        val pending = goAsync()
        Thread({
            try {
                if (TaskReminderScheduler.isEnabled(appContext)) {
                    val now = LocalDateTime.now()
                    val tasks = TaskReminderScheduler.loadTasks(appContext)
                    if (tasks != null) {
                        val notified = TaskReminderScheduler.notifiedKeys(appContext)
                        for (task in dueSoonTasks(tasks, now, notified)) {
                            TaskReminderScheduler.notifyTask(appContext, task, now)
                            // Marked even when posting was
                            // permission-denied: re-firing the
                            // same alarm in a loop helps nobody.
                            TaskReminderScheduler.markNotified(appContext, reminderKey(task))
                        }
                    }
                    TaskReminderScheduler.computeAndSchedule(appContext)
                }
            } catch (e: Exception) {
                // A reminder must never crash the system broadcast.
            } finally {
                pending.finish()
            }
        }, "essencia-task-reminder-fire").apply { isDaemon = true }.start()
    }
}

/**
 * System re-arm triggers (boot/time changes), ADR-0099. Exported for
 * the protected system broadcasts only, and it answers just those three
 * actions — any other intent is dropped without work. The reschedule
 * opens the vault (blocking), so it runs under `goAsync` on a thread:
 * the receiver must not be killed mid-recompute, and the main thread
 * must not block on the vault open.
 */
class TaskReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (!isReminderSystemAction(intent?.action)) return
        val appContext = context.applicationContext
        val pending = goAsync()
        Thread({
            try {
                TaskReminderScheduler.computeAndSchedule(appContext)
            } catch (e: Exception) {
                // A reminder reschedule must never crash the broadcast.
            } finally {
                pending.finish()
            }
        }, "essencia-task-reminder-reschedule").apply { isDaemon = true }.start()
    }
}
