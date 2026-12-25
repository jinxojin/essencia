package dev.essencia.mobile.components

import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Constraints
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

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
): Modifier = this.then(PressScaleElement(interactionSource, enabled, pressedScale))

private data class PressScaleElement(
    val interactionSource: InteractionSource,
    val enabled: Boolean,
    val pressedScale: Float,
) : ModifierNodeElement<PressScaleNode>() {
    override fun create(): PressScaleNode = PressScaleNode(
        interactionSource = interactionSource,
        enabled = enabled,
        pressedScale = pressedScale,
    )

    override fun update(node: PressScaleNode) {
        node.update(
            interactionSource = interactionSource,
            enabled = enabled,
            pressedScale = pressedScale,
        )
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "essenciaPressScale"
        properties["interactionSource"] = interactionSource
        properties["enabled"] = enabled
        properties["pressedScale"] = pressedScale
    }
}

private class PressScaleNode(
    private var interactionSource: InteractionSource,
    private var enabled: Boolean,
    private var pressedScale: Float,
) : Modifier.Node(), LayoutModifierNode {
    private val scale = Animatable(1f)
    private var collectJob: Job? = null
    private var animJob: Job? = null
    private val activePresses = mutableListOf<PressInteraction.Press>()

    override fun onAttach() {
        activePresses.clear()
        startCollecting()
    }

    private fun startCollecting() {
        collectJob?.cancel()
        collectJob = coroutineScope.launch {
            interactionSource.interactions.collect { interaction ->
                val wasPressed = activePresses.isNotEmpty()
                when (interaction) {
                    is PressInteraction.Press -> activePresses.add(interaction)
                    is PressInteraction.Release -> activePresses.remove(interaction.press)
                    is PressInteraction.Cancel -> activePresses.remove(interaction.press)
                    else -> return@collect
                }
                if (wasPressed != activePresses.isNotEmpty()) {
                    animateToCurrentTarget()
                }
            }
        }
    }

    private fun animateToCurrentTarget() {
        val target = if (enabled && activePresses.isNotEmpty()) pressedScale else 1f
        if (scale.value == target && !scale.isRunning) return
        animJob?.cancel()
        animJob = coroutineScope.launch {
            scale.animateTo(
                targetValue = target,
                animationSpec = tween(EssenciaMotion.PRESS_MS, easing = EssenciaMotion.EaseOut),
            )
        }
    }

    fun update(
        interactionSource: InteractionSource,
        enabled: Boolean,
        pressedScale: Float,
    ) {
        val sourceChanged = this.interactionSource != interactionSource
        val paramsChanged = this.enabled != enabled || this.pressedScale != pressedScale
        this.interactionSource = interactionSource
        this.enabled = enabled
        this.pressedScale = pressedScale
        if (sourceChanged) {
            activePresses.clear()
            if (isAttached) {
                startCollecting()
            }
        }
        if (isAttached && (sourceChanged || paramsChanged)) {
            animateToCurrentTarget()
        }
    }

    override fun onDetach() {
        collectJob?.cancel()
        collectJob = null
        animJob?.cancel()
        animJob = null
        activePresses.clear()
    }

    override fun MeasureScope.measure(
        measurable: Measurable,
        constraints: Constraints,
    ): MeasureResult {
        val placeable = measurable.measure(constraints)
        return layout(placeable.width, placeable.height) {
            placeable.placeWithLayer(0, 0) {
                val s = scale.value
                scaleX = s
                scaleY = s
            }
        }
    }
}