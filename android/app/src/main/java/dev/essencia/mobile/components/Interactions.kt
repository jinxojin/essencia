package dev.essencia.mobile.components

import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView

/**
 * Tiered tactile feedback mapped to Android's native HapticFeedbackConstants
 * so every tap respects the system touch-feedback toggle and uses the device's
 * linear motor cleanly across API levels.
 */
enum class EssenciaHaptic {
    /** Ultra-light detent: filter pills, mode switchers, dock scrub ticks, picker tiles. */
    Tick,
    /** Crisp mechanical tap: dock tab taps, standard buttons. */
    Tap,
    /** Switch / task toggle on. */
    ToggleOn,
    /** Switch / task toggle off. */
    ToggleOff,
    /** Deliberate completion: Execute buttons, Ask Vault Send, pairing success. */
    Confirm,
    /** Heavy warning / destructive commit: permanent delete, clear trash, unpair. */
    Reject,
}

@Immutable
class EssenciaHaptics(private val view: View) {
    fun perform(tier: EssenciaHaptic) {
        val constant = resolveConstant(tier, Build.VERSION.SDK_INT)
        view.performHapticFeedback(constant)
    }

    companion object {
        /** Pure API-level mapping so unit tests can verify every tier directly. */
        internal fun resolveConstant(tier: EssenciaHaptic, sdkInt: Int): Int = when (tier) {
            EssenciaHaptic.Tick -> if (sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                HapticFeedbackConstants.SEGMENT_FREQUENT_TICK
            } else {
                HapticFeedbackConstants.CLOCK_TICK
            }
            EssenciaHaptic.Tap -> HapticFeedbackConstants.CONTEXT_CLICK
            EssenciaHaptic.ToggleOn -> if (sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                HapticFeedbackConstants.TOGGLE_ON
            } else {
                HapticFeedbackConstants.CONTEXT_CLICK
            }
            EssenciaHaptic.ToggleOff -> if (sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                HapticFeedbackConstants.TOGGLE_OFF
            } else {
                HapticFeedbackConstants.CLOCK_TICK
            }
            EssenciaHaptic.Confirm -> if (sdkInt >= Build.VERSION_CODES.R) {
                HapticFeedbackConstants.CONFIRM
            } else {
                HapticFeedbackConstants.VIRTUAL_KEY
            }
            EssenciaHaptic.Reject -> if (sdkInt >= Build.VERSION_CODES.R) {
                HapticFeedbackConstants.REJECT
            } else {
                HapticFeedbackConstants.LONG_PRESS
            }
        }
    }
}

@Composable
fun rememberEssenciaHaptics(): EssenciaHaptics {
    val view = LocalView.current
    return remember(view) { EssenciaHaptics(view) }
}

/**
 * Shared motion tokens (2026-12-24 micro-interactions handout): one
 * easing and one duration scale for every choreographed beat, so
 * press, morph, enter, and exit read as one motion family. Strong
 * ease-out everywhere — fast snap, calm settle, zero bounce (the
 * mobile motion law); the dock's settle springs and the composer's
 * ENTRY_SPRING/EXIT timings keep their own ADR-owned specs.
 */
object EssenciaMotion {
    /** Strong ease-out (0.23, 1, 0.32, 1): fast snap, calm settle, zero bounce. */
    val EaseOut = CubicBezierEasing(0.23f, 1f, 0.32f, 1f)

    const val PRESS_MS = 120
    const val MORPH_MS = 160
    const val ENTER_MS = 200
    const val EXIT_MS = 140

    /** Brief visual beat so a completed task visibly checks before leaving an open bucket. */
    const val CHECK_BEAT_MS = 180L
}

/**
 * Same-frame subtle press compression (120ms strong ease-out, rest state 1.0f).
 * Pair with the same [interactionSource] passed to clickable/Button/toggleable.
 */
fun Modifier.essenciaPressScale(
    interactionSource: InteractionSource,
    enabled: Boolean = true,
    pressedScale: Float = 0.97f,
): Modifier = composed {
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) pressedScale else 1f,
        animationSpec = tween(EssenciaMotion.PRESS_MS, easing = EssenciaMotion.EaseOut),
        label = "essenciaPressScale",
    )
    graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}