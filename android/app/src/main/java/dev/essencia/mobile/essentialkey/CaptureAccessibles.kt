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
    private const val KEY_HOLD_TO_TALK = "hold_to_talk"

    // Assistant-action vocabulary (ADR-0038): the three actions every
    // entry surface offers. Legacy stored values ("voice"/"note"/
    // "screenshot") normalize on read — see [normalizeAction].
    const val ASSIST_SCREENSHOT_TEXT = "screenshot_text"
    const val ASSIST_SCREENSHOT_VOICE = "screenshot_voice"
    const val ASSIST_OPEN_APP = "open_app"

    // Per-gesture Essential Key actions (ADR-0037/0038). There is no
    // plain screenshot or plain voice action: screenshot gestures
    // continue into text/voice input on the saved capture, and
    // OPEN_APP just opens Essencia. ASSISTANT (single press only)
    // defers to [assistAction]; NONE swallows the gesture silently.
    const val GESTURE_SINGLE = "single"
    const val GESTURE_HOLD = "hold"
    const val GESTURE_DOUBLE = "double"
    const val GESTURE_TRIPLE = "triple"

    const val ACTION_SCREENSHOT_TEXT = "screenshot_text"
    const val ACTION_SCREENSHOT_VOICE = "screenshot_voice"
    const val ACTION_OPEN_APP = "open_app"
    const val ACTION_ASSISTANT = "assistant"
    const val ACTION_NONE = "none"

    private const val KEY_GESTURE_PREFIX = "essential_"

    /**
     * Maps any stored action (including pre-ADR-0038 legacy values)
     * into the current vocabulary: plain screenshot → screenshot+text,
     * plain voice → screenshot+voice, compose/note → open app.
     * Unknown values fall back to [fallback].
     */
    fun normalizeAction(raw: String?, fallback: String): String = when (raw) {
        ACTION_SCREENSHOT_TEXT, ACTION_SCREENSHOT_VOICE, ACTION_OPEN_APP,
        ACTION_ASSISTANT, ACTION_NONE,
        -> raw
        "screenshot" -> ACTION_SCREENSHOT_TEXT
        "voice" -> ACTION_SCREENSHOT_VOICE
        "compose", "note" -> ACTION_OPEN_APP
        else -> fallback
    }

    /** Default action per gesture (ADR-0038 mapping). */
    fun gestureDefault(gesture: String): String = when (gesture) {
        GESTURE_SINGLE -> ACTION_ASSISTANT
        GESTURE_HOLD -> ACTION_SCREENSHOT_VOICE
        GESTURE_DOUBLE -> ACTION_SCREENSHOT_TEXT
        GESTURE_TRIPLE -> ACTION_OPEN_APP
        else -> ACTION_NONE
    }

    /** Configured Essential Key action for [gesture] (single/hold/double/triple). */
    fun essentialGestureAction(context: Context, gesture: String): String =
        normalizeAction(
            prefs(context).getString(KEY_GESTURE_PREFIX + gesture, null),
            gestureDefault(gesture),
        )

    fun setEssentialGestureAction(context: Context, gesture: String, action: String) {
        prefs(context).edit().putString(KEY_GESTURE_PREFIX + gesture, action).commit()
    }

    /** Volume-down double-press/hold shortcuts (default on). */
    fun volumeShortcut(context: Context): Boolean =
        prefs(context).getBoolean(KEY_VOLUME_SHORTCUT, true)

    fun setVolumeShortcut(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_VOLUME_SHORTCUT, enabled).commit()
    }

    /**
     * What the default-assistant entry points do (ADR-0038
     * vocabulary, legacy values normalized on read). Default matches
     * the old voice default, now screenshot+voice.
     */
    fun assistAction(context: Context): String =
        normalizeAction(
            prefs(context).getString(KEY_ASSIST_ACTION, null),
            ASSIST_SCREENSHOT_VOICE,
        )

    fun setAssistAction(context: Context, action: String) {
        prefs(context).edit().putString(KEY_ASSIST_ACTION, action).commit()
    }

    /**
     * Hold-to-talk voice submit (ADR-0065, default on): a voice
     * capture begun while its key is still held (Essential Key /
     * volume hold, power-button assistant) submits the moment that
     * key is lifted, instead of waiting for a tap on send. Tap-entry
     * voice (double/single press, notification) and in-sheet
     * text→voice switches are never armed — see PushToTalk.
     */
    fun holdToTalk(context: Context): Boolean =
        prefs(context).getBoolean(KEY_HOLD_TO_TALK, true)

    fun setHoldToTalk(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_HOLD_TO_TALK, enabled).commit()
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
