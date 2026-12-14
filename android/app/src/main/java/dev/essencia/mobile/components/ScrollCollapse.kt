package dev.essencia.mobile.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment

/**
 * Scroll-direction visibility for a pinned header section (the
 * Library / For You filter pills, 2026-12-14): the section hides
 * while the list scrolls down and returns as soon as the user
 * scrolls up or reaches the top. Direction is tracked from the
 * list's first-visible (index, offset) pair with a small dead
 * zone so jitter at rest never flickers it. Near the top
 * (index 0, offset under 120px) it always shows.
 */
@Composable
fun rememberScrollCollapseVisible(
    firstVisibleItemIndex: () -> Int,
    firstVisibleItemScrollOffset: () -> Int,
): Boolean {
    var visible by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        var lastTotal = 0
        snapshotFlow {
            firstVisibleItemIndex() to firstVisibleItemScrollOffset()
        }.collect { (index, offset) ->
            val total = index * 100_000 + offset
            when {
                index == 0 && offset < 120 -> visible = true
                total > lastTotal + 24 -> visible = false
                total < lastTotal - 24 -> visible = true
            }
            lastTotal = total
        }
    }
    return visible
}

private val CollapseEaseOut = CubicBezierEasing(0.23f, 1f, 0.32f, 1f)

/**
 * Height-collapsing wrapper for [rememberScrollCollapseVisible]
 * sections: fades + grows from / shrinks toward the top edge over
 * 160ms so the list below reclaims the space smoothly. Content
 * is a [ColumnScope]: `AnimatedVisibility` would otherwise stack
 * multiple children in a plain Box (on-device: the Library kind
 * and collection pill rows rendered overlapped).
 */
@Composable
fun EssenciaCollapsingSection(
    visible: Boolean,
    content: @Composable ColumnScope.() -> Unit,
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(160, easing = CollapseEaseOut)) +
            expandVertically(
                tween(160, easing = CollapseEaseOut),
                expandFrom = Alignment.Top,
            ),
        exit = fadeOut(tween(120, easing = CollapseEaseOut)) +
            shrinkVertically(
                tween(160, easing = CollapseEaseOut),
                shrinkTowards = Alignment.Top,
            ),
    ) {
        Column { content() }
    }
}
