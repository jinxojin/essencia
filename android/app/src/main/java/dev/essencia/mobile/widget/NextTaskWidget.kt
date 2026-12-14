package dev.essencia.mobile.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import dev.essencia.mobile.MainActivity
import dev.essencia.mobile.R
import dev.essencia.mobile.home.pendingTasks
import dev.essencia.mobile.home.taskDueDateTime
import dev.essencia.mobile.home.taskDueLabel
import dev.essencia.mobile.home.taskIsOverdue
import dev.essencia.mobile.identity.DeviceIdentityStore
import java.io.File
import java.time.LocalDateTime
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_core.TaskFfi

/**
 * The most upcoming task for the homescreen widget (ADR-0097):
 * the earliest pending task due at/after [now]; failing that the
 * earliest overdue one (most urgent); failing that the first
 * undated pending task. Completed/deleted never qualify.
 */
internal fun nextUpcomingTask(tasks: List<TaskFfi>, now: LocalDateTime): TaskFfi? {
    val pending = pendingTasks(tasks)
    val dated = pending
        .mapNotNull { task -> taskDueDateTime(task)?.let { task to it } }
        .sortedBy { it.second }
    return dated.firstOrNull { !it.second.isBefore(now) }?.first
        ?: dated.firstOrNull()?.first
        ?: pending.firstOrNull()
}

/** Asks the system to re-run [NextTaskWidgetProvider.onUpdate] for
 *  every placed widget. Called by the scaffold whenever the task
 *  list reloads (startup, processing, resume, share intake). */
object NextTaskWidgetRefresher {
    fun refresh(context: Context) {
        val manager = AppWidgetManager.getInstance(context)
        val ids = manager.getAppWidgetIds(
            ComponentName(context, NextTaskWidgetProvider::class.java),
        )
        if (ids.isEmpty()) return
        val intent = Intent(context, NextTaskWidgetProvider::class.java)
            .setAction(AppWidgetManager.ACTION_APPWIDGET_UPDATE)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids)
        context.sendBroadcast(intent)
    }
}

/**
 * 2x2 homescreen widget: the most upcoming task (title + live due
 * label). Data is read live from the vault by opening the workspace
 * directly (the BackgroundSyncJobService cold-open pattern) — no
 * plaintext snapshot ever leaves the encrypted store. Updates run
 * on a short-lived thread under `goAsync`.
 */
class NextTaskWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        val pendingResult = goAsync()
        Thread {
            try {
                val task = loadNextTask(context)
                appWidgetIds.forEach { id ->
                    appWidgetManager.updateAppWidget(id, widgetViews(context, task))
                }
            } catch (e: Exception) {
                // A widget must never crash the launcher: fall back
                // to the honest empty rendering.
                appWidgetIds.forEach { id ->
                    appWidgetManager.updateAppWidget(id, widgetViews(context, null))
                }
            } finally {
                pendingResult.finish()
            }
        }.start()
    }

    private fun loadNextTask(context: Context): TaskFfi? {
        val appContext = context.applicationContext
        val identity = DeviceIdentityStore(appContext).load() ?: return null
        val core = CoreHandle.open(
            File(appContext.filesDir, "essencia.db").absolutePath,
            identity.deviceId,
            identity.vaultKeyBase64,
        )
        return try {
            nextUpcomingTask(core.listTasks(200u), LocalDateTime.now())
        } finally {
            core.close()
        }
    }

    override fun onReceive(context: Context, intent: Intent?) {
        super.onReceive(context, intent)
        // Device night-mode flips recolor widgets immediately
        // (scheme is inverted vs device mode — see WidgetPalette).
        if (intent?.action == Intent.ACTION_CONFIGURATION_CHANGED) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(
                ComponentName(context, NextTaskWidgetProvider::class.java),
            )
            if (ids.isNotEmpty()) onUpdate(context, manager, ids)
        }
    }

    private fun widgetViews(context: Context, task: TaskFfi?): RemoteViews {
        val scheme = widgetColorScheme(context)
        val views = RemoteViews(context.packageName, R.layout.widget_next_task)
        views.setInt(
            R.id.widget_next_task_root,
            "setBackgroundResource",
            scheme.cardBackgroundRes,
        )
        views.setWidgetTextColor(R.id.widget_next_task_title, scheme.titleColor)
        val now = LocalDateTime.now()
        if (task != null) {
            views.setTextViewText(
                R.id.widget_next_task_title,
                task.title.ifBlank { "(untitled task)" },
            )
            views.setTextViewText(
                R.id.widget_next_task_due,
                taskDueLabel(task, now),
            )
            views.setWidgetTextColor(
                R.id.widget_next_task_due,
                if (taskIsOverdue(task, now)) scheme.dueErrorColor else scheme.dueColor,
            )
        } else {
            views.setTextViewText(R.id.widget_next_task_title, "No upcoming tasks")
            views.setTextViewText(R.id.widget_next_task_due, "All clear")
            views.setWidgetTextColor(R.id.widget_next_task_due, scheme.dueColor)
        }
        // Deliberately a PLAIN launcher launch (no trampoline, no
        // NO_ANIMATION, no CLEAR_TOP): the system morphs the app
        // open from this widget's own bounds, start and return —
        // the reference calendar-widget behavior. Capture widget/
        // shortcuts keep the trampoline bottom-glide instead
        // (maintainer call, 2026-12-14: morph-from-source only here).
        val openApp = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        views.setOnClickPendingIntent(R.id.widget_next_task_root, openApp)
        return views
    }
}
