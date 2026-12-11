package dev.essencia.mobile.capture

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.app.NotificationCompat
import dev.essencia.mobile.MainActivity
import dev.essencia.mobile.R
import dev.essencia.mobile.essentialkey.EssentialKeyService

/**
 * Opt-in ongoing capture notification (ADR-0012, default off): Note /
 * Voice / Screenshot actions without opening the app. Posted only
 * while the Settings toggle is on (reposted on app launch), cancelled
 * the moment it is switched off. Screenshot routes through the
 * accessibility service when enabled and says so when it is not.
 */
object CaptureNotification {

    const val ACTION_NOTE = "dev.essencia.mobile.action.CAPTURE_NOTE"
    const val ACTION_VOICE = "dev.essencia.mobile.action.CAPTURE_VOICE"
    const val ACTION_SCREENSHOT = "dev.essencia.mobile.action.CAPTURE_SCREENSHOT"

    private const val CHANNEL_ID = "capture_actions"
    private const val NOTIFICATION_ID = 4711

    fun show(context: Context) {
        val manager =
            context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Capture actions",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Note, voice, and screenshot capture shortcuts"
        }
        manager.createNotificationChannel(channel)

        val openApp = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_capture)
            .setContentTitle("Essencia")
            .setContentText("Capture without opening the app")
            .setOngoing(true)
            .setContentIntent(openApp)
            .addAction(0, "Note", broadcast(context, ACTION_NOTE, 1))
            .addAction(0, "Voice", broadcast(context, ACTION_VOICE, 2))
            .addAction(0, "Screenshot", broadcast(context, ACTION_SCREENSHOT, 3))
            .build()
        try {
            manager.notify(NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            // POST_NOTIFICATIONS denied; Settings toggle flow owns the ask.
        }
    }

    fun cancel(context: Context) {
        context.getSystemService(NotificationManager::class.java)
            ?.cancel(NOTIFICATION_ID)
    }

    private fun broadcast(
        context: Context,
        action: String,
        requestCode: Int,
    ): PendingIntent {
        val intent = Intent(context, CaptureActionReceiver::class.java)
            .setAction(action)
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}

/** Routes capture-notification actions (manifest-exported=false). */
class CaptureActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            CaptureNotification.ACTION_NOTE -> openMode(context, MainActivity.MODE_NOTE)
            CaptureNotification.ACTION_VOICE -> openMode(context, MainActivity.MODE_VOICE)
            CaptureNotification.ACTION_SCREENSHOT -> {
                val service = EssentialKeyService.instance
                if (service != null) {
                    service.captureScreen(0)
                } else {
                    Toast.makeText(
                        context,
                        "Enable Essencia in Accessibility settings for screenshot capture",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
    }

    private fun openMode(context: Context, mode: String) {
        val intent = Intent(context, MainActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP,
            )
            putExtra(MainActivity.EXTRA_MODE, mode)
        }
        context.startActivity(intent)
    }
}
