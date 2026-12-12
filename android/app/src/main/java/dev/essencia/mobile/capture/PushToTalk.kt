package dev.essencia.mobile.capture

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Which still-held key a push-to-talk voice entry began from (ADR-0065). */
enum class PushToTalkSource {
    ESSENTIAL_KEY,
    VOLUME_DOWN,
    POWER_BUTTON,
}

/**
 * Immutable snapshot of the one armed push-to-talk session.
 * `sessionId == 0` means nothing is armed.
 */
data class PushToTalkState(
    val sessionId: Long = 0L,
    val source: PushToTalkSource? = null,
    val released: Boolean = false,
)

/**
 * Process-global hold-to-talk latch (ADR-0065): the key listener
 * (`EssentialKeyService`) and the assistant session arm a session
 * when a voice capture starts from a still-held key; the matching
 * key-lift releases it; the composer activity observes it and
 * submits its recording. The release is *latched* — a key lifted
 * while the screenshot is still being taken / decoded (before the
 * composer even exists) still counts, and the recording submits as
 * soon as it starts. Sessions are single-use: arming always resets
 * `released`, and only the session's own source can release it, so
 * a stray lift from an earlier gesture can never submit a later
 * capture. Tap-entry voice and in-sheet mode switches never arm
 * (see `CaptureComposerActivity.intent` call sites).
 */
object PushToTalk {

    private val current = MutableStateFlow(PushToTalkState())

    /** Latest latch state; the composer collects this while armed. */
    val state: StateFlow<PushToTalkState> = current.asStateFlow()

    @Synchronized
    fun arm(sessionId: Long, source: PushToTalkSource) {
        require(sessionId != 0L)
        current.value = PushToTalkState(sessionId, source, released = false)
    }

    /** Lifts the armed session if [source] is the key that armed it. */
    @Synchronized
    fun release(source: PushToTalkSource) {
        val s = current.value
        if (s.sessionId != 0L && s.source == source && !s.released) {
            current.value = s.copy(released = true)
        }
    }

    /** Ends [sessionId] (composer disposed / capture failed to start). */
    @Synchronized
    fun disarm(sessionId: Long) {
        if (current.value.sessionId == sessionId) {
            current.value = PushToTalkState()
        }
    }

    fun isReleased(sessionId: Long): Boolean {
        val s = current.value
        return s.sessionId == sessionId && s.released
    }
}
