package dev.essencia.mobile.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.util.Log

/**
 * Holds the PackageInstaller user-confirmation intent between the
 * session callback and the UI. The intent is launched by an
 * explicit user tap in the foreground (About → Install):
 * auto-launching it from the callback puts the system installer
 * activity *behind* the app under Android background-activity-launch
 * rules — field-reported 2026-12-14 (“dialog doesn't open until I
 * unfocus out of the app”). A user-tap launch is BAL-exempt and
 * deterministic.
 */
object InstallConfirmationStore {
    @Volatile
    var pendingConfirmation: Intent? = null

    @Volatile
    var listener: (() -> Unit)? = null

    // Set on STATUS_SUCCESS so the UI can tell a confirmed install
    // from a cancelled dialog (both resume the app; only success
    // carries this signal). Reset by the UI per attempt.
    @Volatile
    var installSucceeded: Boolean = false

    @Volatile
    var successListener: (() -> Unit)? = null

    fun offer(intent: Intent) {
        pendingConfirmation = intent
        listener?.invoke()
    }

    fun markSucceeded() {
        installSucceeded = true
        successListener?.invoke()
    }

    fun take(): Intent? {
        val pending = pendingConfirmation
        pendingConfirmation = null
        return pending
    }
}

/**
 * PackageInstaller session callbacks for in-app self-update
 * (ADR-0092). `STATUS_PENDING_USER_ACTION` stores the system
 * installer intent for the UI's Confirm button (see
 * [InstallConfirmationStore]). On success the app process is
 * replaced by the system; relaunch main best-effort. Failures log
 * only — a callback must never crash the app.
 */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        try {
            val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)
            when (status) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION")
                    val confirmation = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                    if (confirmation != null) {
                        InstallConfirmationStore.offer(confirmation)
                    }
                }
                PackageInstaller.STATUS_SUCCESS -> {
                    InstallConfirmationStore.markSucceeded()
                    val launch = context.packageManager
                        .getLaunchIntentForPackage(context.packageName)
                    if (launch != null) {
                        launch.addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK,
                        )
                        context.startActivity(launch)
                    }
                }
                else -> Log.w(
                    "EssenciaUpdate",
                    "install session status=$status message=" +
                        intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE),
                )
            }
        } catch (e: Exception) {
            Log.w("EssenciaUpdate", "install callback failed: ${e.message}")
        }
    }
}
