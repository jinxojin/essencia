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

    // Per-gesture Essential Key actions (ADR-0037). Values reuse the
    // assist-action vocabulary where they overlap; COMPOSE opens the
    // app in note mode (same target as ASSIST_NOTE), ASSISTANT defers
    // to [assistAction], NONE swallows the gesture silently.
    const val GESTURE_SINGLE = "single"
    const val GESTURE_HOLD = "hold"
    const val GESTURE_DOUBLE = "double"
    const val GESTURE_TRIPLE = "triple"

    const val ACTION_VOICE = "voice"
    const val ACTION_SCREENSHOT = "screenshot"
    const val ACTION_COMPOSE = "compose"
    const val ACTION_ASSISTANT = "assistant"
    const val ACTION_NONE = "none"

    private const val KEY_GESTURE_PREFIX = "essential_"

    /** Default action per gesture — the pre-configuration mapping. */
    fun gestureDefault(gesture: String): String = when (gesture) {
        GESTURE_SINGLE -> ACTION_ASSISTANT
        GESTURE_HOLD -> ACTION_VOICE
        GESTURE_DOUBLE -> ACTION_SCREENSHOT
        GESTURE_TRIPLE -> ACTION_COMPOSE
        else -> ACTION_NONE
    }

    /** Configured Essential Key action for [gesture] (single/hold/double/triple). */
    fun essentialGestureAction(context: Context, gesture: String): String =
        prefs(context).getString(KEY_GESTURE_PREFIX + gesture, gestureDefault(gesture))
            ?: gestureDefault(gesture)

    fun setEssentialGestureAction(context: Context, gesture: String, action: String) {
        prefs(context).edit().putString(KEY_GESTURE_PREFIX + gesture, action).commit()
    }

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
