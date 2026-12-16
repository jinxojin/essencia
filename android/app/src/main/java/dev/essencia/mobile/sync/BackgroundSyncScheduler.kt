package dev.essencia.mobile.sync

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import dev.essencia.mobile.home.TaskReminderScheduler
import dev.essencia.mobile.widget.NextTaskWidgetRefresher

/**
 * Opt-in periodic background Wi-Fi sync via the platform
 * `JobScheduler` (zero new dependencies — deliberately not
 * `androidx.work`). Default OFF: enabling is an explicit user choice
 * in Settings → Sync.
 *
 * The job runs at most every [INTERVAL_MS] (the platform minimum for
 * periodic jobs), only on unmetered (Wi-Fi) networks, and only while
 * the device is idle enough for JobScheduler to fire — a cold open
 * of the workspace costs a few hundred ms of LAN sync, well under
 * 1% battery/day. No wake lock is taken; JobScheduler holds its own
 * execution window. The job is `setPersisted(true)`, so the schedule
 * survives a reboot (`RECEIVE_BOOT_COMPLETED` is declared in the
 * manifest); Settings also re-schedules the opt-in on every open as
 * a belt-and-braces fallback.
 */
object BackgroundSyncScheduler {

    /** Platform-minimum periodic interval: 15 minutes. */
    const val INTERVAL_MS: Long = 15L * 60L * 1000L

    const val JOB_ID = 4701

    private const val PREFS_NAME = "essencia_background_sync"
    private const val KEY_ENABLED = "enabled"

    /** Whether the user opted in (default OFF). */
    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, false)

    /** Persists the opt-in and schedules or cancels the periodic job. */
    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .commit()
        if (enabled) {
            schedule(context)
        } else {
            cancel(context)
        }
    }

    /**
     * (Re)schedules the 15-minute Wi-Fi-only periodic job. Persisted
     * so the opt-in survives a reboot without any app-process start
     * (permission already in the manifest); without it the job — and
     * with it the user's explicit choice — silently dies at boot.
     */
    fun schedule(context: Context) {
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
        val info = JobInfo.Builder(
            JOB_ID,
            ComponentName(context, BackgroundSyncJobService::class.java),
        )
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
            .setPersisted(true)
            .setPeriodic(INTERVAL_MS)
            .build()
        scheduler.schedule(info)
    }

    /** Cancels the periodic job (opt-out). */
    fun cancel(context: Context) {
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
        scheduler.cancel(JOB_ID)
    }
}

/**
 * Refreshes the homescreen next-task widget and re-arms the
 * due-task reminder chain after a sync applied inbound changes
 * (ADR-0097/0099): desktop-side task edits would otherwise leave
 * the widget showing a stale task and the alarm chain armed to a
 * stale due date until the next foreground task reload. Both
 * refreshers open the workspace themselves, so call this only
 * AFTER any cold-open core handles have been closed. Blocking
 * (reminders recompute reads the vault) — run it off the main
 * thread. No-op when the widget is unplaced or reminders are off.
 */
internal fun refreshAfterInboundSync(context: Context) {
    NextTaskWidgetRefresher.refresh(context)
    TaskReminderScheduler.computeAndSchedule(context)
}
