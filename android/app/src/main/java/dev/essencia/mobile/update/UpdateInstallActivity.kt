package dev.essencia.mobile.update

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Bundle
import android.util.Log

/**
 * PackageInstaller session callback trampoline for in-app
 * self-update (ADR-0092, hardened 2026-12-14): a transparent,
 * never-visible activity registered as the session's callback
 * PendingIntent. `STATUS_PENDING_USER_ACTION` carries the system
 * installer intent — forward it (only the user can confirm), then
 * finish. On success the app process is replaced by the system;
 * relaunch the main activity so the user lands back in Essencia on
 * the new version. Every failure path finishes quietly and logs —
 * a callback must never crash the app.
 */
class UpdateInstallActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)
            when (status) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION")
                    val confirmation = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                    if (confirmation != null) {
                        confirmation.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(confirmation)
                    }
                }
                PackageInstaller.STATUS_SUCCESS -> {
                    val launch = packageManager.getLaunchIntentForPackage(packageName)
                    if (launch != null) {
                        launch.addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK,
                        )
                        startActivity(launch)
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
        } finally {
            finish()
        }
    }
}
