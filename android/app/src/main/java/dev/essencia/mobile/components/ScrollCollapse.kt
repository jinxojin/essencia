package dev.essencia.mobile.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Scroll-linked collapse fraction for a pinned header section
 * (the Library / For You filter pills). The fraction *accumulates
 * scroll deltas* (range dp of travel = full collapse/expand), so
 * it responds at any depth: scroll down [range] dp anywhere and
 * the header is gone; scroll back up and it starts expanding
 * immediately — quick filtering never requires returning to the
 * top (maintainer feedback, 2026-12-14; the earlier absolute-
 * offset version only re-expanded near the top). Height tracks
 * the finger 1:1 both ways — no timed flip, no jank.
 *
 * Deltas come from the first-visible (index, offset) pair; when
 * the index changes between frames the per-frame delta is
 * estimated from the previous frame's delta (velocity
 * continuity), and the fraction resyncs to 0 exactly at the top.
 */
@Composable
fun rememberScrollCollapseFraction(
    firstVisibleItemIndex: () -> Int,
    firstVisibleItemScrollOffset: () -> Int,
    range: Dp = DEFAULT_COLLAPSE_RANGE,
): Float {
    val density = LocalDensity.current
    val rangePx = remember(range, density) {
        with(density) { range.toPx() }.coerceAtLeast(1f)
    }
    var fraction by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(rangePx) {
        var lastIndex = -1
        var lastOffset = 0
        var lastDelta = 0f
        snapshotFlow {
            firstVisibleItemIndex() to firstVisibleItemScrollOffset()
        }.collect { (index, offset) ->
            if (index == 0 && offset == 0) {
                fraction = 0f
                lastIndex = index
                lastOffset = offset
                lastDelta = 0f
                return@collect
            }
            val rawDelta = when {
                lastIndex < 0 -> 0f
                index == lastIndex -> (offset - lastOffset).toFloat()
                // Velocity continuity across an item boundary.
                // Sign comes from lastDelta (the motion direction),
                // NOT from the index jump: multiplying by the jump
                // flipped the sign on upward crossings and made
                // the header flicker at moderate+ scroll speeds.
                else -> lastDelta * kotlin.math.abs(index - lastIndex).toFloat()
            }
            // Clamp one frame's contribution so a fling frame
            // cannot slam the fraction in a single step.
            val delta = rawDelta.coerceIn(-rangePx * 0.6f, rangePx * 0.6f)
            if (delta != 0f) {
                lastDelta = delta
                fraction = (fraction + delta / rangePx).coerceIn(0f, 1f)
            }
            lastIndex = index
            lastOffset = offset
        }
    }
    return fraction
}

private val DEFAULT_COLLAPSE_RANGE = 120.dp

/**
 * Clips [content] to a height that shrinks linearly with
 * [fraction] (see [rememberScrollCollapseFraction]): fraction 0
 * shows the section at natural height, 1 clips it to zero. The
 * natural height is measured from the content itself (refreshed
 * whenever fully expanded), so no intrinsic-height guessing and
 * no first-frame flash: before measuring, no height is forced.
 * Content also fades with the fraction so the transit reads as
 * the list reclaiming the space, not a hard clip.
 */
@Composable
fun EssenciaCollapsingSection(
    fraction: Float,
    content: @Composable ColumnScope.() -> Unit,
) {
    val density = LocalDensity.current
    var naturalPx by remember { mutableIntStateOf(0) }
    val clamped = fraction.coerceIn(0f, 1f)
    // Force the height ONLY while actually collapsing (clamped > 0f).
    // Pinning the Box to naturalPx at clamped == 0f would constrain
    // the Column to the stale measurement, so grown content (e.g. the
    // 2-row Collections pill row) could never re-measure taller and
    // naturalPx would latch forever, clipping the section. Free
    // measurement while expanded keeps naturalPx tracking the content.
    val heightModifier = if (naturalPx > 0 && clamped > 0f) {
        Modifier.height(
            with(density) {
                (naturalPx * (1f - clamped)).toDp()
            },
        )
    } else {
        Modifier
    }
    Box(
        modifier = heightModifier.clipToBounds(),
    ) {
        Column(
            modifier = Modifier
                .onSizeChanged { size ->
                    if (clamped == 0f || size.height > naturalPx) {
                        naturalPx = size.height
                    }
                }
                .graphicsLayer { alpha = 1f - clamped },
        ) {
            content()
        }
    }
}
