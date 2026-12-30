package dev.essencia.mobile.capture

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import dev.essencia.mobile.EssenciaActivity
import dev.essencia.mobile.essentialkey.EssentialKeyService
import dev.essencia.mobile.theme.EssenciaIcons
import dev.essencia.mobile.theme.UiIcon

/**
 * Opt-in ongoing capture notification (ADR-0012, default off):
 * Screenshot+text / Screenshot+voice / Open Essencia actions
 * (ADR-0038 — no plain screenshot or plain voice). Posted only
 * while the Settings toggle is on (reposted on app launch), cancelled
 * the moment it is switched off. Screenshot combos route through
 * the accessibility service when enabled and say so when it is not;
 * the screenshot lands first, then the app opens for text/voice input.
 */
object CaptureNotification {

    const val ACTION_SCREENSHOT_TEXT = "dev.essencia.mobile.action.SCREENSHOT_TEXT"
    const val ACTION_SCREENSHOT_VOICE = "dev.essencia.mobile.action.SCREENSHOT_VOICE"
    const val ACTION_OPEN_APP = "dev.essencia.mobile.action.OPEN_APP"

    private const val CHANNEL_ID = "capture_actions"
    private const val NOTIFICATION_ID = 4711

    /** Open-app PendingIntent request code (2026-12-30 routing handout):
     *  the capture notification keeps code 0; every other activity
     *  deep-link owns a distinct code. */
    internal const val OPEN_ACTIVITY_REQUEST_CODE = 0

    fun show(context: Context) {
        val manager =
            context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Capture actions",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Text, voice, and open capture shortcuts"
        }
        manager.createNotificationChannel(channel)

        val openApp = PendingIntent.getActivity(
            context,
            OPEN_ACTIVITY_REQUEST_CODE,
            Intent(context, EssenciaActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(EssenciaIcons.resource(EssenciaIcons.savedIconPack(context), UiIcon.Capture))
            .setContentTitle("Essencia")
            .setContentText("Capture shortcuts")
            .setOngoing(true)
            .setContentIntent(openApp)
            .addAction(0, "Text", broadcast(context, ACTION_SCREENSHOT_TEXT, 1))
            .addAction(0, "Voice", broadcast(context, ACTION_SCREENSHOT_VOICE, 2))
            .addAction(0, "Open", broadcast(context, ACTION_OPEN_APP, 3))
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
            CaptureNotification.ACTION_OPEN_APP ->
                openMode(context, EssenciaActivity.MODE_NOTE)
            CaptureNotification.ACTION_SCREENSHOT_TEXT ->
                captureWithMode(context, CaptureComposerActivity.MODE_TEXT)
            CaptureNotification.ACTION_SCREENSHOT_VOICE ->
                captureWithMode(context, CaptureComposerActivity.MODE_VOICE)
        }
    }

    private fun captureWithMode(context: Context, mode: String) {
        val service = EssentialKeyService.instance
        if (service != null) {
            service.captureScreen(0, mode)
        } else {
            dev.essencia.mobile.components.AppToasts.notify(
                context,
                "Enable Essencia in Accessibility settings for screenshot capture",
            )
        }
    }

    private fun openMode(context: Context, mode: String) {
        val intent = Intent(context, EssenciaActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP,
            )
            putExtra(EssenciaActivity.EXTRA_MODE, mode)
        }
        context.startActivity(intent)
    }
}
