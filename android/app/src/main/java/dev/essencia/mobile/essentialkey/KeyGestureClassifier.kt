package dev.essencia.mobile.essentialkey

/** Which physical key a gesture sequence belongs to. */
enum class KeySource {
    /** Nothing Essential Key: reports keyCode 0 with scanCode 250. */
    ESSENTIAL,

    /** Volume-down used as a universal hotkey on any phone. */
    VOLUME_DOWN,
}

/** Capture actions a resolved gesture fires. */
enum class GestureAction {
    SCREENSHOT,
    COMPOSE,
    VOICE,
}

/**
 * Pure press-pattern classifier for capture hotkeys (ADR-0012).
 * Timestamps are injected so JVM tests can replay sequences without a
 * handler or device. Mapping: double-press → screenshot, triple-press
 * → compose, long-press (held past [HOLD_MS]) → voice. A single press
 * resolves to nothing (system keeps it: Essential Space / volume).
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
    private val holdActionProvider: () -> GestureAction? = { GestureAction.VOICE },
    /**
     * Resolves a multi-press count (≥2) at decision time (ADR-0037),
     * or null for "none". Default keeps double → screenshot,
     * triple-or-more → compose.
     */
    private val multiPressActionProvider: (pressCount: Int) -> GestureAction? = { count ->
        when {
            count >= 3 -> GestureAction.COMPOSE
            count == 2 -> GestureAction.SCREENSHOT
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
     */
    fun onHoldTimeout(nowMs: Long): GestureAction? {
        if (!isDown || holdFired || nowMs - downAtMs < HOLD_MS) return null
        holdFired = true
        pressCount = 0
        candidateCount = 0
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

    fun hasPendingDecision(): Boolean = pressCount > 0 && !isDown

    private fun consumeWhileDown(): Boolean = when (source) {
        KeySource.ESSENTIAL -> true
        KeySource.VOLUME_DOWN -> pressCount > 0 || holdFired
    }
}
