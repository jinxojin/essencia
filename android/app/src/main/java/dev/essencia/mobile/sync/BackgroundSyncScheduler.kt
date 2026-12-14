package dev.essencia.mobile.sync

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context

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
 * execution window.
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

    /** (Re)schedules the 15-minute Wi-Fi-only periodic job. */
    fun schedule(context: Context) {
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
        val info = JobInfo.Builder(
            JOB_ID,
            ComponentName(context, BackgroundSyncJobService::class.java),
        )
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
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
