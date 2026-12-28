package dev.essencia.mobile.essentialkey

/** Which physical key a gesture sequence belongs to. */
enum class KeySource {
    /** Nothing Essential Key: reports keyCode 0 with scanCode 250. */
    ESSENTIAL,

    /** Volume-down used as a universal hotkey on any phone. */
    VOLUME_DOWN,
}

/**
 * Capture actions a resolved gesture fires (ADR-0038). There is no
 * plain-screenshot or plain-voice action: screenshot gestures always
 * continue into text or voice input on the saved capture, and the
 * remaining capture-side action just opens the app. The unrelated
 * system actions (2026-12-14) make no capture at all.
 */
enum class GestureAction {
    /** Screenshot, then a text composer attached to it. */
    SCREENSHOT_TEXT,

    /** Screenshot, then voice recording attached to it. */
    SCREENSHOT_VOICE,

    /** Open Essencia (no capture). */
    OPEN_APP,

    /**
     * Meeting Mode (ADR-0111 fast entry): start a meeting session, or
     * drop a highlight marker when one already runs. The service decides
     * which, so one gesture covers both halves.
     */
    MEETING,

    /** Open the system camera app (no capture by Essencia). */
    CAMERA,

    /** Toggle the camera torch/flashlight. */
    FLASHLIGHT,

    /** Cycle ringer mode: normal → vibrate → silent → normal. */
    SOUND_MODE,

    /** Toggle Do Not Disturb (priority filter on/off). */
    DND,

    /** Open the user-chosen app for this gesture. */
    OPEN_CUSTOM_APP,
}

/**
 * Pure press-pattern classifier for capture hotkeys (ADR-0012).
 * Timestamps are injected so JVM tests can replay sequences without a
 * handler or device. Default mapping (ADR-0038): double-press →
 * screenshot+text, triple-press → open app, long-press (held past
 * [HOLD_MS]) → screenshot+voice. A single press resolves to nothing
 * (system keeps it: Essential Space / volume). Providers let the
 * service plug in per-gesture user configuration (ADR-0037).
 *
 * Consumption: the Essential Key is always consumed (the system
 * single-press action fires regardless of accessibility consumption).
 * Volume-down passes the *first* press through (volume still works)
 * and consumes from the second press / hold onward.
 */
class KeyGestureClassifier(
    private val source: KeySource,
    /**
     * Resolves the single-press action at decision time, or null to
     * ignore single presses. The service supplies this only when the
     * system handlers are verifiably freed (ADR-0012 disabler wizard);
     * volume-down always passes null (single press = volume).
     */
    private val singleActionProvider: () -> GestureAction? = { null },
    /**
     * Resolves the hold action at hold-deadline time (ADR-0037), or
     * null for "none" (swallow silently). Default keeps the classic
     * long-press → voice mapping.
     */
    private val holdActionProvider: () -> GestureAction? = { GestureAction.SCREENSHOT_VOICE },
    /**
     * Resolves a multi-press count (≥2) at decision time (ADR-0037),
     * or null for "none". Default keeps double → screenshot+text,
     * triple-or-more → open app (ADR-0038).
     */
    private val multiPressActionProvider: (pressCount: Int) -> GestureAction? = { count ->
        when {
            count >= 3 -> GestureAction.OPEN_APP
            count == 2 -> GestureAction.SCREENSHOT_TEXT
            else -> null
        }
    },
) {

    companion object {
        /** Linux evdev scan code of the Essential Key on current Nothing phones. */
        const val ESSENTIAL_SCAN_CODE = 250
        const val DOUBLE_PRESS_MS = 350L
        const val HOLD_MS = 600L
    }

    private var pressCount = 0
    private var candidateCount = 0
    private var isDown = false
    private var downAtMs = 0L
    private var holdFired = false

    /** Returns true when the DOWN event should be consumed. */
    fun onDown(nowMs: Long, repeatCount: Int): Boolean {
        if (repeatCount > 0 || isDown) {
            return consumeWhileDown()
        }
        isDown = true
        downAtMs = nowMs
        holdFired = false
        candidateCount = pressCount + 1
        return consumeWhileDown()
    }

    /** Returns true when the UP event should be consumed. */
    fun onUp(): Boolean {
        if (!isDown) return false
        isDown = false
        if (holdFired) {
            val consumed = source == KeySource.ESSENTIAL || candidateCount > 1
            holdFired = false
            pressCount = 0
            candidateCount = 0
            return consumed
        }
        pressCount = candidateCount
        return source == KeySource.ESSENTIAL || pressCount > 1
    }

    /**
     * Hold deadline reached while still down: fires the hold action
     * once (null = configured "none", gesture swallowed). Caller
     * schedules this [HOLD_MS] after each DOWN and cancels on UP.
     * [candidateCount] stays intact — [onUp] needs it to decide
     * whether the matching UP is consumed (a tap-then-hold on
     * volume-down must swallow its UP, or the leaked key-release
     * still steps the system volume after the hold fired).
     */
    fun onHoldTimeout(nowMs: Long): GestureAction? {
        if (!isDown || holdFired || nowMs - downAtMs < HOLD_MS) return null
        holdFired = true
        pressCount = 0
        return holdActionProvider()
    }

    /**
     * Double-press window expired after the last UP: resolves the
     * pending count via the multi-press provider (≥2) or the single
     * provider (1), each possibly null for "none"/ignored.
     * Caller schedules this [DOUBLE_PRESS_MS] after each UP and
     * cancels on the next DOWN.
     */
    fun onDecisionTimeout(): GestureAction? {
        if (isDown || pressCount == 0) return null
        val action = if (pressCount >= 2) {
            multiPressActionProvider(pressCount)
        } else {
            singleActionProvider()
        }
        pressCount = 0
        candidateCount = 0
        return action
    }

    private fun consumeWhileDown(): Boolean = when (source) {
        KeySource.ESSENTIAL -> true
        KeySource.VOLUME_DOWN -> pressCount > 0 || holdFired
    }
}
