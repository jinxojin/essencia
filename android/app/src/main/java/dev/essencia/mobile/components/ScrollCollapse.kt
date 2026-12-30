package dev.essencia.mobile.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.FloatState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt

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
 *
 * 2026-12-23 smoothness handout: the state is handed to
 * [EssenciaCollapsingSection] as a [FloatState] that only layout
 * and draw read — composition never touches `.floatValue`, so a
 * collapsing header triggers zero recompositions per scroll frame.
 */
@Composable
fun rememberScrollCollapseState(
    firstVisibleItemIndex: () -> Int,
    firstVisibleItemScrollOffset: () -> Int,
    range: Dp = DEFAULT_COLLAPSE_RANGE,
): FloatState {
    val density = LocalDensity.current
    val rangePx = remember(range, density) {
        with(density) { range.toPx() }.coerceAtLeast(1f)
    }
    val fraction = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(rangePx) {
        var lastIndex = -1
        var lastOffset = 0
        var lastDelta = 0f
        snapshotFlow {
            firstVisibleItemIndex() to firstVisibleItemScrollOffset()
        }.collect { (index, offset) ->
            if (index == 0 && offset == 0) {
                fraction.floatValue = 0f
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
                else -> lastDelta * abs(index - lastIndex).toFloat()
            }
            // Clamp one frame's contribution so a fling frame
            // cannot slam the fraction in a single step.
            val delta = rawDelta.coerceIn(-rangePx * 0.6f, rangePx * 0.6f)
            if (delta != 0f) {
                lastDelta = delta
                fraction.floatValue =
                    (fraction.floatValue + delta / rangePx).coerceIn(0f, 1f)
            }
            lastIndex = index
            lastOffset = offset
        }
    }
    return fraction
}

private val DEFAULT_COLLAPSE_RANGE = 120.dp

/**
 * Clips [content] to a height that shrinks linearly with the
 * fraction read from [fraction] (see [rememberScrollCollapseState]):
 * fraction 0 shows the section at natural height, 1 clips it to
 * zero. The collapse runs strictly in layout + draw (2026-12-23
 * smoothness handout): the custom [Modifier.layout] measures the
 * content fresh every layout pass (grown content, e.g. the 2-row
 * Collections pill row, re-measures taller — no latched height)
 * and places it through a layer whose alpha fades with the
 * fraction. No `onSizeChanged`, no natural-height state, no
 * per-frame recomposition.
 */
@Composable
fun EssenciaCollapsingSection(
    fraction: () -> Float,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = Modifier
            // Vertical-only clip: the filter rail bleeds to the screen edges
            // (horizontalBleed), so clipping to the column's horizontal width
            // would cut the edge fades/pills. Height still clips the collapse.
            .drawWithContent {
                clipRect(
                    left = -size.width,
                    top = 0f,
                    right = size.width * 2f,
                    bottom = size.height,
                ) {
                    this@drawWithContent.drawContent()
                }
            }
            .layout { measurable, constraints ->
                val placeable = measurable.measure(constraints)
                val clamped = fraction().coerceIn(0f, 1f)
                val height = (placeable.height * (1f - clamped))
                    .roundToInt()
                    .coerceAtLeast(0)
                layout(placeable.width, height) {
                    if (height > 0) {
                        placeable.placeRelativeWithLayer(0, 0) {
                            alpha = 1f - clamped
                        }
                    }
                }
            },
        content = content,
    )
}