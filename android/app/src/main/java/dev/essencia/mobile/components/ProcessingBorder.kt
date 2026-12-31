package dev.essencia.mobile.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.dp
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
// ADW_CARD_RADIUS lives in the same package (components/AdwPrimitives.kt).
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/**
 * AI-processing indicator (ADR-0066, replaces the "AI PROCESSING"
 * badge): a yellow comet with a fading tail circles the capture
 * card's border clockwise, layered strokes giving it a glow. The
 * speed is warped by position — it crawls along the top, hurries
 * down the falling (right) flank and around the bottom, then
 * climbs the left side back to slow at the top — like a bead
 * sliding under gravity. The warp's derivative (speed) is
 * `1 − k·cos(2πu)`: `1−k` at the top, `1+k` at the bottom.
 */

/** One orbit per loop. */
const val PROCESSING_ORBIT_DURATION_MS = 3000

/** Speed-warp depth: top speed `1−k`, bottom speed `1+k` (k < 1 keeps it monotonic). */
const val PROCESSING_ORBIT_SPEED_WARP = 0.62f

/** Comet tail length as a perimeter fraction. */
const val PROCESSING_ORBIT_TAIL_FRACTION = 0.17f

/**
 * Warped orbit fraction for a linear time phase: slow at the top
 * (phase 0), fastest at the bottom (phase 0.5). Pure math.
 */
fun processingOrbitWarpedFraction(linearPhase: Float): Float {
    val u = ((linearPhase % 1f) + 1f) % 1f
    val s = (u -
        (PROCESSING_ORBIT_SPEED_WARP / (2.0 * PI)) *
        sin(2.0 * PI * u)).toFloat()
    return ((s % 1f) + 1f) % 1f
}

/**
 * Point at perimeter [fraction] (0 = top edge just right of the
 * top-left corner, increasing clockwise) of the rounded rect
 * `[0,width] × [0,height]` with corner [cornerRadius] (clamped to
 * half the smaller side). Arc-length parameterized. Pure math.
 */
fun roundedRectPerimeterPoint(
    width: Float,
    height: Float,
    cornerRadius: Float,
    fraction: Float,
): Offset {
    val w = width.coerceAtLeast(0f)
    val h = height.coerceAtLeast(0f)
    val r = cornerRadius.coerceIn(0f, minOf(w, h) / 2f)
    val straightW = (w - 2f * r).coerceAtLeast(0f)
    val straightH = (h - 2f * r).coerceAtLeast(0f)
    val arc = (PI / 2.0 * r).toFloat()
    val total = 2f * straightW + 2f * straightH + 4f * arc
    if (total <= 0f) return Offset(w / 2f, h / 2f)
    var rem = (((fraction % 1f) + 1f) % 1f) * total

    // Top straight, left → right.
    if (rem < straightW) return Offset(r + rem, 0f)
    rem -= straightW
    // Top-right arc.
    if (arc > 0f) {
        if (rem < arc) {
            val t = -PI / 2.0 + (rem / arc) * (PI / 2.0)
            return Offset(
                (w - r + r * cos(t)).toFloat(),
                (r + r * sin(t)).toFloat(),
            )
        }
        rem -= arc
    }
    // Right straight, top → bottom (the falling flank).
    if (rem < straightH) return Offset(w, r + rem)
    rem -= straightH
    // Bottom-right arc.
    if (arc > 0f) {
        if (rem < arc) {
            val t = (rem / arc) * (PI / 2.0)
            return Offset(
                (w - r + r * cos(t)).toFloat(),
                (h - r + r * sin(t)).toFloat(),
            )
        }
        rem -= arc
    }
    // Bottom straight, right → left.
    if (rem < straightW) return Offset(w - r - rem, h)
    rem -= straightW
    // Bottom-left arc.
    if (arc > 0f) {
        if (rem < arc) {
            val t = PI / 2.0 + (rem / arc) * (PI / 2.0)
            return Offset(
                (r + r * cos(t)).toFloat(),
                (h - r + r * sin(t)).toFloat(),
            )
        }
        rem -= arc
    }
    // Left straight, bottom → top.
    if (rem < straightH) return Offset(0f, h - r - rem)
    rem -= straightH
    // Top-left arc (wraps to the start).
    val t = if (arc > 0f) PI + (rem / arc) * (PI / 2.0) else PI
    return Offset(
        (r + r * cos(t)).toFloat(),
        (r + r * sin(t)).toFloat(),
    )
}

/**
 * Draws the orbiting comet over the element's border once its
 * content has drawn (draw phase — the phase state is read here,
 * never in composition, so frames cost no recomposition). The
 * glow is layered strokes of decreasing alpha/width rather than
 * shadow/blur/gradient APIs (ADR-0066 records this maintainer-
 * requested exception to the flat-effects law, confined to this
 * one transient indicator).
 */
private fun DrawScope.drawProcessingOrbit(linearPhase: Float, yellow: Color) {
    val inset = EssenciaSpacing.xs.toPx() / 2f
    val w = size.width - inset * 2f
    val h = size.height - inset * 2f
    if (w <= 0f || h <= 0f) return
    // Traces the card outline, so it follows the AdwBoxedList surface radius.
    val radius = (ADW_CARD_RADIUS.toPx() - inset).coerceAtLeast(0f)
    fun point(fraction: Float): Offset {
        val p = roundedRectPerimeterPoint(w, h, radius, fraction)
        return Offset(p.x + inset, p.y + inset)
    }
    val head = processingOrbitWarpedFraction(linearPhase)
    val tail = PROCESSING_ORBIT_TAIL_FRACTION
    // Dense sampling: segment length stays well under the core
    // stroke width, so round caps overlap into a smooth tail
    // instead of a scalloped dotted line.
    val steps = 72
    val outerW = 6.dp.toPx()
    val midW = 3.5.dp.toPx()
    val coreW = 1.75.dp.toPx()
    for (i in 0 until steps) {
        val f0 = head - tail + tail * i / steps
        val f1 = head - tail + tail * (i + 1) / steps
        // Tail fades out behind the head (power curve, bright at head).
        val a = ((i + 1f) / steps).pow(1.6f)
        val start = point(f0)
        val end = point(f1)
        drawLine(
            color = yellow.copy(alpha = 0.14f * a),
            start = start, end = end,
            strokeWidth = outerW, cap = StrokeCap.Round,
        )
        drawLine(
            color = yellow.copy(alpha = 0.32f * a),
            start = start, end = end,
            strokeWidth = midW, cap = StrokeCap.Round,
        )
        drawLine(
            color = yellow.copy(alpha = 0.95f * a),
            start = start, end = end,
            strokeWidth = coreW, cap = StrokeCap.Round,
        )
    }
    val headPoint = point(head)
    drawCircle(
        color = yellow.copy(alpha = 0.28f),
        radius = 6.dp.toPx(),
        center = headPoint,
    )
    drawCircle(color = yellow, radius = 2.25.dp.toPx(), center = headPoint)
}

/**
 * Modifier adding the circling yellow processing border (ADR-0066)
 * on top of the element's own border when [active]; a no-op
 * otherwise. [fixedPhase] pins the comet for screenshot goldens
 * (infinite transitions render nondeterministically there).
 */
@Composable
fun Modifier.processingOrbitBorder(
    active: Boolean,
    fixedPhase: Float? = null,
): Modifier {
    if (!active) return this
    val yellow = EssenciaTheme.colors.essentialYellow
    val phaseState: State<Float> = if (fixedPhase != null) {
        remember(fixedPhase) { mutableFloatStateOf(fixedPhase) }
    } else {
        val transition = rememberInfiniteTransition(
            label = "processingBorderOrbit",
        )
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(
                    durationMillis = PROCESSING_ORBIT_DURATION_MS,
                    easing = LinearEasing,
                ),
                repeatMode = RepeatMode.Restart,
            ),
            label = "processingBorderPhase",
        )
    }
    return this.drawWithContent {
        drawContent()
        drawProcessingOrbit(phaseState.value, yellow)
    }
}
