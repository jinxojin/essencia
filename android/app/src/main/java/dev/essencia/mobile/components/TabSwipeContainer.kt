package dev.essencia.mobile.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Finger-tracking tab transition state (2026-12-14 rework): during a
 * content swipe the outgoing tab follows the finger 1:1 and the incoming
 * tab slides in tied to the same offset, so the user sees the switch
 * happening instead of a post-release surprise. On release past 20% of
 * the width the transition settles to completion; short of that it snaps
 * back. Dock selects commit instantly with a single-layer slide-in.
 * One offset variable drives both finger-track layers: outgoing at x,
 * incoming at x + dir*width.
 *
 * Rapid-switch handling (2026-12-14 perf pass, reworked same day per
 * maintainer feedback — the first cut debounced selects by 110ms, which
 * read as clunky lag):
 * - Dock selects commit IMMEDIATELY (the pill follows the finger with
 *   zero added delay) and mount ONE screen; the slide-in is a
 *   single-layer offset animation, so no second heavy tab is composed
 *   during dock switches.
 * - Selects coalesce per frame (withFrameMillis): bursts within one
 *   frame mount only the latest tab (<=16ms, imperceptible — no timed
 *   delay anywhere).
 * - Selects arriving during a finger-track settle collapse to the latest
 *   pending tab, chained via the dock commit.
 */
@Stable
internal class TabSwipeState(
    private val scope: CoroutineScope,
) {
    var destination by mutableStateOf(EssenciaDestination.ForYou)
    var selectDestination: (EssenciaDestination) -> Unit = {}
    var tabGapPx by mutableFloatStateOf(0f)

    var dragTarget by mutableStateOf<EssenciaDestination?>(null)
    var dragPx by mutableFloatStateOf(0f)
    var settling by mutableStateOf(false)
    var transitionWidthPx by mutableFloatStateOf(0f)
    val settleAnim = Animatable(0f)
    var pendingTab by mutableStateOf<EssenciaDestination?>(null)
    var dockPendingTab by mutableStateOf<EssenciaDestination?>(null)
    var dockCommitScheduled by mutableStateOf(false)
    var dockSlideActive by mutableStateOf(false)
    val dockSlideAnim = Animatable(0f)

    val highlightDestination: EssenciaDestination
        get() = dragTarget ?: destination

    private val commitDockSelect: (EssenciaDestination) -> Unit = { tab ->
        if (tab != destination) {
            val dir = if (tab.ordinal > destination.ordinal) 1f else -1f
            selectDestination(tab)
            destination = tab
            dockSlideActive = true
            scope.launch {
                dockSlideAnim.snapTo(dir * (transitionWidthPx + tabGapPx))
                dockSlideAnim.animateTo(
                    0f,
                    tween(170, easing = CubicBezierEasing(0.23f, 1f, 0.32f, 1f)),
                )
                dockSlideActive = false
            }
        }
    }

    fun settleTransition(complete: Boolean) {
        val target = dragTarget
        settling = true
        scope.launch {
            val dir =
                if (target != null && target.ordinal > destination.ordinal) {
                    1f
                } else {
                    -1f
                }
            settleAnim.snapTo(dragPx)
            val destX =
                if (complete && target != null && transitionWidthPx > 0f) {
                    // Land the incoming tab exactly at 0 despite
                    // the gutter, so the commit frame does not jump.
                    -dir * (transitionWidthPx + tabGapPx)
                } else {
                    0f
                }
            settleAnim.animateTo(
                destX,
                tween(170, easing = CubicBezierEasing(0.23f, 1f, 0.32f, 1f)),
            )
            if (complete && target != null) {
                selectDestination(target)
                destination = target
            }
            dragTarget = null
            dragPx = 0f
            settling = false
            settleAnim.snapTo(0f)
            // Chain the latest coalesced request, if any, via the
            // instant dock commit.
            val next = pendingTab
            pendingTab = null
            if (next != null && next != destination) {
                commitDockSelect(next)
            }
        }
    }

    // Dock tap/scrub entry: instant commit (frame-coalesced only),
    // never a timed delay.
    fun selectDestinationAnimated(tab: EssenciaDestination) {
        when {
            settling || dragTarget != null -> pendingTab = tab
            tab == destination && dockPendingTab == null -> Unit
            else -> {
                dockPendingTab = tab
                if (!dockCommitScheduled) {
                    dockCommitScheduled = true
                    scope.launch {
                        withFrameMillis { }
                        dockCommitScheduled = false
                        val target = dockPendingTab
                        dockPendingTab = null
                        if (target != null && target != destination) {
                            if (dragTarget == null && !settling) {
                                commitDockSelect(target)
                            } else {
                                pendingTab = target
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun rememberTabSwipeState(
    destination: EssenciaDestination,
    selectDestination: (EssenciaDestination) -> Unit,
): TabSwipeState {
    val scope = rememberCoroutineScope()
    val tabGapPx = with(LocalDensity.current) { 12.dp.toPx() }
    val state = remember(scope) { TabSwipeState(scope) }
    state.destination = destination
    state.selectDestination = selectDestination
    state.tabGapPx = tabGapPx
    return state
}

/**
 * Swipeable tab host: wraps the content slot with horizontal drag
 * detection and renders the outgoing/incoming tab layers tied to one
 * offset. Horizontal child scrollers (pill rows) keep priority in the
 * main pass, and the gesture is disabled while a sheet/full-screen swap
 * or a settle owns the surface ([swipeEnabled]).
 */
@Composable
internal fun TabSwipeContainer(
    state: TabSwipeState,
    destination: EssenciaDestination,
    swipeEnabled: Boolean,
    modifier: Modifier = Modifier,
    tabContent: @Composable (EssenciaDestination) -> Unit,
    overlayContent: @Composable () -> Unit = {},
) {
    Box(
        modifier = modifier
            .pointerInput(
                destination,
                swipeEnabled,
                state.settling,
            ) {
                if (!swipeEnabled || state.settling) {
                    return@pointerInput
                }
                var accumulated = 0f
                // Incoming tab mounts at 27dp of drag (was 40dp;
                // sensitivity +50% per maintainer 2026-12-15 —
                // the 40dp deadzone read as effortful. Earlier
                // mounts paid a second full screen composition
                // for drags that snap back; accepted.)
                val deadzonePx = 27.dp.toPx()
                detectHorizontalDragGestures(
                    onHorizontalDrag = { _, dragAmount ->
                        accumulated += dragAmount
                        val tabs = EssenciaDestination.entries
                        val index = tabs.indexOf(destination)
                        val towardNext =
                            accumulated < 0f && index < tabs.lastIndex
                        val towardPrev =
                            accumulated > 0f && index > 0
                        val candidate =
                            when {
                                accumulated < -deadzonePx && towardNext ->
                                    tabs[index + 1]
                                accumulated > deadzonePx && towardPrev ->
                                    tabs[index - 1]
                                else -> state.dragTarget
                            }
                        state.dragTarget = candidate
                        // Full follow whenever a tab exists in
                        // the drag direction (no jump when the
                        // candidate mounts at the deadzone);
                        // resisted only at the ends, so the
                        // snap-back reads as elasticity.
                        state.dragPx =
                            if (towardNext || towardPrev ||
                                candidate != null
                            ) {
                                accumulated
                            } else {
                                accumulated * 0.35f
                            }
                    },
                    onDragEnd = {
                        val width = state.transitionWidthPx
                        // Commit at 20% of width (was 30%):
                        // sensitivity +50% (maintainer
                        // 2026-12-15) — shorter drags complete
                        // instead of snapping back.
                        val complete =
                            state.dragTarget != null && width > 0f &&
                                kotlin.math.abs(state.dragPx) > width * 0.20f
                        if (state.dragTarget != null || state.dragPx != 0f) {
                            state.settleTransition(complete)
                        }
                        accumulated = 0f
                    },
                    onDragCancel = {
                        state.settleTransition(false)
                        accumulated = 0f
                    },
                )
            },
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .onSizeChanged { size ->
                    state.transitionWidthPx = size.width.toFloat()
                },
        ) {
            val incomingTab = state.dragTarget
            if (incomingTab != null) {
                val dir =
                    if (incomingTab.ordinal > destination.ordinal) 1f else -1f
                // Small gutter between the two tabs mid-transition
                // (maintainer feedback, 2026-12-14): edge-to-edge
                // reads as one glued strip; tabGapPx of canvas
                // shows between the outgoing and incoming edges.
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .offset {
                            val x =
                                if (state.settling) {
                                    state.settleAnim.value
                                } else {
                                    state.dragPx
                                }
                            IntOffset(
                                (x + dir * (state.transitionWidthPx + state.tabGapPx))
                                    .roundToInt(),
                                0,
                            )
                        },
                ) {
                    tabContent(incomingTab)
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .offset {
                        val x = when {
                            state.settling -> state.settleAnim.value
                            state.dragTarget != null -> state.dragPx
                            state.dockSlideActive -> state.dockSlideAnim.value
                            else -> state.dragPx
                        }
                        IntOffset(x.roundToInt(), 0)
                    },
            ) {
                tabContent(destination)
            }
        }
        overlayContent()
    }
}
