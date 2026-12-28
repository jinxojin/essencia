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
    private const val KEY_CLIPBOARD_SUGGEST = "clipboard_suggest"
    private const val KEY_CLIPBOARD_HANDLED = "clipboard_handled"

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

    /**
     * Meeting Mode (ADR-0111 fast entry): start a meeting session, or
     * drop a highlight marker when one already runs. Defaults never
     * change — the user opts in per gesture.
     */
    const val ACTION_MEETING = "meeting"

    // Unrelated system actions (2026-12-14): no capture is made —
    // the gesture just runs the system function. Sound mode cycles
    // normal → vibrate → silent as ONE action; Do-not-disturb is a
    // separate toggle. The brief split values (sound_on/off,
    // vibration) normalize back to the cycle for stored prefs.
    const val ACTION_CAMERA = "camera"
    const val ACTION_FLASHLIGHT = "flashlight"
    const val ACTION_SOUND_MODE = "sound_mode"
    const val ACTION_DND = "dnd"
    const val ACTION_OPEN_CUSTOM_APP = "open_custom_app"

    private const val KEY_GESTURE_PREFIX = "essential_"
    private const val KEY_OPEN_PACKAGE_PREFIX = "essential_open_pkg_"

    /**
     * Maps any stored action (including pre-ADR-0038 legacy values)
     * into the current vocabulary: plain screenshot → screenshot+text,
     * plain voice → screenshot+voice, compose/note → open app.
     * Unknown values fall back to [fallback].
     */
    fun normalizeAction(raw: String?, fallback: String): String = when (raw) {
        ACTION_SCREENSHOT_TEXT, ACTION_SCREENSHOT_VOICE, ACTION_OPEN_APP,
        ACTION_ASSISTANT, ACTION_NONE, ACTION_MEETING,
        ACTION_CAMERA, ACTION_FLASHLIGHT,
        ACTION_SOUND_MODE, ACTION_DND,
        ACTION_OPEN_CUSTOM_APP,
        -> raw
        "sound_on", "sound_off", "vibration" -> ACTION_SOUND_MODE
        "screenshot" -> ACTION_SCREENSHOT_TEXT
        "voice" -> ACTION_SCREENSHOT_VOICE
        "compose", "note" -> ACTION_OPEN_APP
        else -> fallback
    }

    /** Default action per gesture: single -> Text, hold -> Voice,
     *  double -> Open Essencia, triple -> None. */
    fun gestureDefault(gesture: String): String = when (gesture) {
        GESTURE_SINGLE -> ACTION_SCREENSHOT_TEXT
        GESTURE_HOLD -> ACTION_SCREENSHOT_VOICE
        GESTURE_DOUBLE -> ACTION_OPEN_APP
        GESTURE_TRIPLE -> ACTION_NONE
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

    /** App package for a gesture's OPEN_CUSTOM_APP action, if chosen. */
    fun openAppPackage(context: Context, gesture: String): String? =
        prefs(context).getString(KEY_OPEN_PACKAGE_PREFIX + gesture, null)

    fun setOpenAppPackage(context: Context, gesture: String, pkg: String) {
        prefs(context).edit()
            .putString(KEY_OPEN_PACKAGE_PREFIX + gesture, pkg)
            .commit()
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

    /**
     * Clipboard suggestion probe (ADR-0089, default on like
     * desktop): when Essencia is opened, offer the current
     * clipboard content as a dismissible capture suggestion. The
     * read only happens while Essencia is in the foreground
     * (Android 10+ platform rule); sensitive clips are never read.
     */
    fun clipboardSuggestEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_CLIPBOARD_SUGGEST, true)

    fun setClipboardSuggestEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_CLIPBOARD_SUGGEST, enabled).commit()
    }

    /**
     * Persisted handled-clipboard keys (ADR-0089): SHA-256 hex
     * digests from `clipboardSuggestionKey`, newest first,
     * comma-joined. Digests only — clipboard plaintext is never
     * written to prefs. Captured/dismissed content is not
     * re-suggested across app restarts.
     */
    fun clipboardHandledKeys(context: Context): List<String> =
        prefs(context).getString(KEY_CLIPBOARD_HANDLED, null)
            ?.split(",")
            ?.filter { it.isNotEmpty() }
            ?: emptyList()

    fun setClipboardHandledKeys(context: Context, keys: List<String>) {
        prefs(context).edit()
            .putString(KEY_CLIPBOARD_HANDLED, keys.joinToString(","))
            .commit()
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
