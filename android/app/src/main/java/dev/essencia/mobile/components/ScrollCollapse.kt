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
 * (the Library / For You filter pills): 0 at the top, 1 once the
 * list has scrolled [range] dp, linear in between. Because the
 * fraction is a pure function of absolute scroll offset, the
 * header shrinks 1:1 with the finger on the way down and grows
 * back the same way on the way up — no timed flip, no jank
 * (2026-12-14 rework of the first timed AnimatedVisibility cut,
 * which read as sudden on device).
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
        snapshotFlow {
            firstVisibleItemIndex() * 100_000 + firstVisibleItemScrollOffset()
        }.collect { totalPx ->
            fraction = (totalPx / rangePx).coerceIn(0f, 1f)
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
    val heightModifier = if (naturalPx == 0) {
        Modifier
    } else {
        Modifier.height(
            with(density) {
                (naturalPx * (1f - clamped)).toDp()
            },
        )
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
