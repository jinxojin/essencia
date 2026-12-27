package dev.essencia.mobile.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.util.Log
import androidx.core.content.IntentCompat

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

    // Set on any failure status (see [UpdateInstallReceiver]) so the
    // About page can reset its install buttons and surface the
    // installer's message instead of hanging on "Installing…" —
    // failures used to be log-only (field-reported 2026-12-15).
    @Volatile
    var failureMessage: String? = null

    @Volatile
    var failureListener: (() -> Unit)? = null

    fun offer(intent: Intent) {
        pendingConfirmation = intent
        listener?.invoke()
    }

    fun markSucceeded() {
        installSucceeded = true
        successListener?.invoke()
    }

    /** Records a PackageInstaller failure and wakes the UI. */
    fun markFailed(message: String) {
        failureMessage = message
        // A failed session can never produce a usable confirmation.
        pendingConfirmation = null
        failureListener?.invoke()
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
 * replaced by the system; relaunch main best-effort. Failure
 * statuses are logged AND forwarded to
 * [InstallConfirmationStore.markFailed] so the About page can
 * recover; a callback must never crash the app.
 */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        try {
            val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)
            when (status) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    val confirmation = IntentCompat.getParcelableExtra(
                        intent,
                        Intent.EXTRA_INTENT,
                        Intent::class.java,
                    )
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
                else -> {
                    // Every failure status (FAILURE, ABORTED, BLOCKED,
                    // INVALID, …) must reach the UI: log-only failures
                    // left the About page stuck on "Installing…" with
                    // the buttons dead (field-reported 2026-12-15).
                    val message = describeInstallStatus(
                        status,
                        intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE),
                    )
                    Log.w("EssenciaUpdate", "install session status=$status message=$message")
                    InstallConfirmationStore.markFailed(message)
                }
            }
        } catch (e: Exception) {
            Log.w("EssenciaUpdate", "install callback failed: ${e.message}")
        }
    }
}
