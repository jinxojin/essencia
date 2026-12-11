package dev.essencia.mobile.essentialkey

import android.content.Context

/**
 * User preferences for the extra capture surfaces (ADR-0012): the
 * volume-down hotkey, the assistant action, and the capture
 * notification. One small prefs file shared by the accessibility
 * service, the assistant session, Settings, and the notification —
 * all plain booleans/strings, no secrets.
 */
object CaptureAccessibles {

    private const val PREFS_NAME = "capture_accessibles"
    private const val KEY_VOLUME_SHORTCUT = "volume_shortcut"
    private const val KEY_ASSIST_ACTION = "assist_action"
    private const val KEY_NOTIFICATION = "capture_notification"

    const val ASSIST_VOICE = "voice"
    const val ASSIST_NOTE = "note"
    const val ASSIST_SCREENSHOT = "screenshot"

    /** Volume-down double-press/hold shortcuts (default on). */
    fun volumeShortcut(context: Context): Boolean =
        prefs(context).getBoolean(KEY_VOLUME_SHORTCUT, true)

    fun setVolumeShortcut(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_VOLUME_SHORTCUT, enabled).commit()
    }

    /** What the default-assistant entry points do: voice/note/screenshot. */
    fun assistAction(context: Context): String =
        prefs(context).getString(KEY_ASSIST_ACTION, ASSIST_VOICE) ?: ASSIST_VOICE

    fun setAssistAction(context: Context, action: String) {
        prefs(context).edit().putString(KEY_ASSIST_ACTION, action).commit()
    }

    /** Ongoing capture notification (default off — battery/silence). */
    fun notificationEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_NOTIFICATION, false)

    fun setNotificationEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_NOTIFICATION, enabled).commit()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
