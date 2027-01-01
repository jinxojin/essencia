package dev.essencia.mobile.capture

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import dev.essencia.mobile.EssenciaActivity
import dev.essencia.mobile.theme.EssenciaIcons
import dev.essencia.mobile.theme.UiIcon
import dev.essencia.mobile.widget.ACTION_MEETING_CAPTURE
import dev.essencia.mobile.widget.ACTION_SHADE_SCREENSHOT_TEXT
import dev.essencia.mobile.widget.ACTION_SHADE_SCREENSHOT_VOICE
import dev.essencia.mobile.widget.ShortcutTrampolineActivity

/**
 * Opt-in ongoing capture notification (ADR-0012, default off):
 * Text / Voice / Tape actions. Posted only while the Settings
 * toggle is on (reposted on app launch), cancelled the moment it
 * is switched off. Every tap — body and actions — is an activity
 * PendingIntent, so the shade collapses on tap: the body opens
 * Essencia, Text/Voice route through the trampoline (shade
 * dismiss + settle wait, then screenshot with Accessibility, or
 * the translucent composer without it), and Tape opens Tape Mode.
 */
object CaptureNotification {

    private const val CHANNEL_ID = "capture_actions"
    private const val NOTIFICATION_ID = 4711

    /** Body-tap PendingIntent request code (2026-12-30 routing handout):
     *  the capture notification keeps code 0; every other activity
     *  deep-link owns a distinct code. */
    internal const val OPEN_ACTIVITY_REQUEST_CODE = 0

    /** Action PendingIntent request codes, disjoint from the body tap
     *  and from every other activity deep-link code. */
    internal const val TEXT_ACTION_REQUEST_CODE = 10
    internal const val VOICE_ACTION_REQUEST_CODE = 11
    internal const val TAPE_ACTION_REQUEST_CODE = 12

    fun show(context: Context) {
        val manager =
            context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Capture actions",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Text, voice, and tape capture shortcuts"
        }
        manager.createNotificationChannel(channel)

        val openApp = PendingIntent.getActivity(
            context,
            OPEN_ACTIVITY_REQUEST_CODE,
            Intent(context, EssenciaActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP,
            ),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(EssenciaIcons.resource(EssenciaIcons.savedIconPack(context), UiIcon.Capture))
            .setContentTitle("Essencia")
            .setContentText("Text, voice, and tape shortcuts")
            .setOngoing(true)
            .setContentIntent(openApp)
            .addAction(
                0,
                "Text",
                trampoline(context, ACTION_SHADE_SCREENSHOT_TEXT, TEXT_ACTION_REQUEST_CODE),
            )
            .addAction(
                0,
                "Voice",
                trampoline(context, ACTION_SHADE_SCREENSHOT_VOICE, VOICE_ACTION_REQUEST_CODE),
            )
            .addAction(
                0,
                "Tape",
                trampoline(context, ACTION_MEETING_CAPTURE, TAPE_ACTION_REQUEST_CODE),
            )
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

    private fun trampoline(
        context: Context,
        action: String,
        requestCode: Int,
    ): PendingIntent {
        val intent = Intent(context, ShortcutTrampolineActivity::class.java)
            .setAction(action)
            .addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP,
            )
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}
