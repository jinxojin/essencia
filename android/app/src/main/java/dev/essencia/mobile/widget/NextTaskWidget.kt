package dev.essencia.mobile.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import dev.essencia.mobile.EssenciaActivity
import dev.essencia.mobile.R
import dev.essencia.mobile.home.pendingTasks
import dev.essencia.mobile.home.taskDueDateTime
import dev.essencia.mobile.home.taskDueLabel
import dev.essencia.mobile.home.taskIsOverdue
import dev.essencia.mobile.identity.loadIdentityOrNull
import dev.essencia.mobile.trash.TRASH_LIST_LIMIT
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
internal fun nextUpcomingTask(
    tasks: List<TaskFfi>,
    now: LocalDateTime,
    hiddenCaptureIds: Set<String> = emptySet(),
): TaskFfi? {
    val pending = pendingTasks(tasks, hiddenCaptureIds)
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
        val identity = loadIdentityOrNull(appContext) ?: return null
        val core = CoreHandle.open(
            File(appContext.filesDir, "essencia.db").absolutePath,
            identity.deviceId,
            identity.vaultKeyBase64,
        )
        return try {
            val hidden = core.listTrashedCaptures(TRASH_LIST_LIMIT).map { it.id }.toSet()
            nextUpcomingTask(core.listTasks(200u), LocalDateTime.now(), hidden)
        } finally {
            core.close()
        }
    }

    private fun widgetViews(context: Context, task: TaskFfi?): RemoteViews {
        // Colors/backgrounds come from resources (layout +
        // values-night/drawable-night) so the launcher re-resolves
        // them on device flips; only text/clicks are set here, plus
        // the state-dependent due tint recorded as a COLOR RESOURCE
        // (see widgetDueColorRes). No CONFIGURATION_CHANGED refresh:
        // the widget host re-inflates the layout itself on a night
        // flip, and every recorded color is a resource id, so there
        // is nothing stale to re-render.
        val views = RemoteViews(context.packageName, R.layout.widget_next_task)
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
            views.setColor(
                R.id.widget_next_task_due,
                "setTextColor",
                widgetDueColorRes(taskIsOverdue(task, now)),
            )
        } else {
            views.setTextViewText(R.id.widget_next_task_title, "No upcoming tasks")
            views.setTextViewText(R.id.widget_next_task_due, "All clear")
        }
        // Deliberately a launcher launch (no trampoline, no
        // NO_ANIMATION): the system morphs the app open from this
        // widget's own bounds, start and return — the reference
        // calendar-widget behavior. Capture widget/shortcuts keep
        // the trampoline bottom-glide instead (maintainer call,
        // 2026-12-14: morph-from-source only here).
        //
        // CLEAR_TASK (2026-12-15, regression fix): a plain NEW_TASK
        // launch to an already-existing EssenciaActivity task is a
        // task-to-front transition — no launch bounds, so the
        // start/end morph source vanished whenever the app task
        // was alive in recents. Clearing the task makes every
        // widget tap a fresh launch the morph can attach to; the
        // widget entry always lands on the home tab anyway, so
        // no in-app place is lost (the composer is its own task
        // and is never cleared from here).
        val openApp = PendingIntent.getActivity(
            context,
            0,
            Intent(context, EssenciaActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TASK,
                )
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        views.setOnClickPendingIntent(R.id.widget_next_task_root, openApp)
        return views
    }
}

/** Due-label ink as a color RESOURCE id (ADR-0097): `RemoteViews.
 *  setColor` records the resource id, which the widget host
 *  re-resolves from values/values-night when it re-inflates on a
 *  device night flip. The old `setInt("setTextColor", argb)` baked
 *  the UiModeManager-matched hex into the recorded action, so a
 *  flipped widget stayed stuck on its first-render tint.
 *  Overdue paints the error red, otherwise the plain due ink. */
internal fun widgetDueColorRes(overdue: Boolean): Int =
    if (overdue) R.color.widget_due_error else R.color.widget_due
