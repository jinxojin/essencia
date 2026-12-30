package dev.essencia.mobile.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import dev.essencia.mobile.theme.EssenciaIcons
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import dev.essencia.mobile.theme.UiIcon

/** Top-level destinations in the bottom bar (desktop IA: For you /
 *  Library / Search / Settings). */
enum class EssenciaDestination(val label: String, val icon: UiIcon) {
    ForYou("For You", UiIcon.ForYou),
    Library("Library", UiIcon.Library),
    Search("Search", UiIcon.Search),
    Settings("Settings", UiIcon.Settings),
}

/** Floating bottom navigation: a stadium-shaped dock on `surfaceRaised`
 *  with a `1.dp` hairline border, detached from the screen edges by token
 *  margins (sides aligned with the content margins). No shadow — depth is
 *  the surface tier + border only. The scaffold overlays this dock on the
 *  content (transparent outside the dock, so scrolling content shows
 *  behind/around it) pinned to the bottom: it deliberately ignores IME
 *  insets and does not rise when the keyboard comes up. Selection works by
 *  tap or by pressing and dragging across the dock — finger position
 *  scrubs across the equal quarters, selecting live.
 *
 *  Search exception (ADR-0016): while [searchActive] is true (the user
 *  has entered the Search tab — by tap, or by a drag that *ends* on the
 *  Search quarter, never by scrubbing through it), the same stadium dock
 *  transforms into the search input and the tab row is replaced by
 *  back-arrow + the shared [searchQuery] field + clear affordance; the
 *  scaffold groups this dock with [SearchModeSwitcher] in one
 *  bottom-aligned Column and adds `imePadding` to that Column in this
 *  mode only, so the switcher + dock rise with the keyboard as one
 *  locked unit. Everywhere else (all other tabs, all other text entry)
 *  the dock stays pinned and ignores the IME, exactly as before. The
 *  scaffold owns the query: this composable only renders/edits it via
 *  [onSearchQueryChange]; the dock's back arrow calls [onCloseSearch]
 *  in both Find and Ask modes (the scaffold closes the dock back to
 *  the tab row and clears the query; the Ask mode itself is the
 *  switcher's, not this dock's).
 *
 *  Ask Vault mode (ADR-0109 §5, phase 5): [askMode] is owned by the
 *  scaffold's floating [SearchModeSwitcher] (the Search tab's two-pill
 *  capsule above this dock), never by a dock affordance. Ask mode swaps
 *  the field to the "Ask a question…" input (IME Send) and
 *  trails one Send/Stop slot ([onSubmitAsk]/[onStopAsk], [askGenerating]
 *  selects the icon); Find mode trails only the conditional Clear slot.
 *  The dock's back arrow always concludes search in both modes. The
 *  inner dock height stays locked at 64.dp in both modes (ADR-0019). */
@Composable
fun EssenciaBottomBar(
    destination: EssenciaDestination,
    onSelect: (EssenciaDestination) -> Unit,
    // Visual highlight destination (2026-12-15 touch-up): during a
    // content tab-swipe the scaffold passes its drag target so the
    // pill anticipates the destination and settles on it when the
    // gesture concludes, instead of jumping only at settle. Actual
    // selection semantics stay on [destination].
    highlightDestination: EssenciaDestination = destination,
    modifier: Modifier = Modifier,
    searchActive: Boolean = false,
    searchQuery: String = "",
    onSearchQueryChange: (String) -> Unit = {},
    onCloseSearch: () -> Unit = {},
    onActivateSearch: () -> Unit = {},
    // The scaffold owns the requester and requests focus when search
    // activates (real window only); this dock never requests focus
    // itself, so host screenshot renders stay input-pipeline-free.
    searchFocusRequester: FocusRequester = remember { FocusRequester() },
    // Screenshot tests unfocus the field (Paparazzi grants text-field
    // focus nondeterministically, and requesting it crashes the host
    // input pipeline — see BottomBarScreenshotTest). Always true on
    // device.
    searchFieldCanFocus: Boolean = true,
    // Ask Vault dock mode (ADR-0109 §5, phase 5): the scaffold's floating
    // SearchModeSwitcher owns the mode; all defaulted so existing callers
    // (tab dock, search goldens) are untouched.
    askMode: Boolean = false,
    /** True while a grounded answer streams — selects the dock's Stop
      *  affordance in Ask mode. */
    askGenerating: Boolean = false,
    onSubmitAsk: () -> Unit = {},
    onStopAsk: () -> Unit = {},
) {
    val colors = EssenciaTheme.colors
    // Tiered haptics (2026-12-24 interactions handout): tab taps are
    // crisp Taps, quarter-crossing scrubs are light Ticks. The dock's
    // own settle spring owns the pill motion — no press scale stacks
    // here (maintainer constraint).
    val haptics = rememberEssenciaHaptics()
    // Drag-to-select reads the latest values without restarting the gesture
    // detector when the selection changes mid-drag.
    val currentDestination by rememberUpdatedState(destination)
    val currentOnSelect by rememberUpdatedState(onSelect)
    val currentOnActivateSearch by rememberUpdatedState(onActivateSearch)
    val currentHaptics by rememberUpdatedState(haptics)
    Column(
        modifier = modifier
            .fillMaxWidth()
            // Floating margins: background shows on all sides of the dock.
            .padding(
                start = EssenciaSpacing.md,
                end = EssenciaSpacing.md,
                top = EssenciaSpacing.sm,
                bottom = EssenciaSpacing.sm,
            )
            .clip(CircleShape)
            .background(colors.surfaceRaised, CircleShape)
            .border(1.dp, colors.dividerSubtle, CircleShape),
    ) {
        if (searchActive) {
            SearchDockInput(
                query = searchQuery,
                onQueryChange = onSearchQueryChange,
                onClose = onCloseSearch,
                focusRequester = searchFocusRequester,
                canFocus = searchFieldCanFocus,
                askMode = askMode,
                askGenerating = askGenerating,
                onSubmitAsk = onSubmitAsk,
                onStopAsk = onStopAsk,
            )
            return@Column
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = EssenciaSpacing.sm,
                    vertical = EssenciaSpacing.sm,
                )
                // Drag-to-select (in addition to tapping a tab): pressing
                // anywhere on the dock and sliding selects whichever
                // quarter the finger is over, live as it crosses quarters.
                // Taps below touch slop still reach each tab's clickable.
                .pointerInput(Unit) {
                    detectHorizontalDragGestures(
                        // A drag only activates search-input mode when it
                        // *ends* on the Search quarter (ADR-0016). Scrubbing
                        // through Search on the way elsewhere selects it
                        // transiently like any tab, but must not transform
                        // the dock mid-gesture (that would kill the drag).
                        onDragEnd = {
                            if (currentDestination == EssenciaDestination.Search) {
                                currentOnActivateSearch()
                            }
                        },
                    ) { change, _ ->
                        if (size.width > 0) {
                            val index = (
                                change.position.x / size.width.toFloat() *
                                    EssenciaDestination.entries.size
                                ).toInt().coerceIn(
                                0,
                                EssenciaDestination.entries.lastIndex,
                            )
                            val tab = EssenciaDestination.entries[index]
                            if (tab != currentDestination) {
                                // Scrub detent: crossing a quarter fires a
                                // light Tick, like a dial clicking over.
                                currentHaptics.perform(EssenciaHaptic.Tick)
                                currentOnSelect(tab)
                            }
                            change.consume()
                        }
                    }
                },
        ) {
            for (tab in EssenciaDestination.entries) {
                val selected = tab == destination
                val visualSelected = tab == highlightDestination
                // Settle bounce (2026-12-15): the incoming highlight
                // springs 0.96 → 1.0 with a slight overshoot, the
                // outgoing eases back — the pill lands with a touch.
                val highlightScale = animateFloatAsState(
                    targetValue = if (visualSelected) 1f else 0.96f,
                    animationSpec = spring(
                        dampingRatio = 0.65f,
                        stiffness = Spring.StiffnessMedium,
                    ),
                    label = "dockHighlightSettle",
                )
                Column(
                    modifier = Modifier
                        // Equal quarters: the four tabs together cover the
                        // full bar width instead of clustering in the middle.
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .clip(CircleShape)
                        .graphicsLayer {
                            val s = highlightScale.value
                            scaleX = s
                            scaleY = s
                        }
                        .background(
                            // Highlight fill marks the active tab
                            // (ADR-0071: grey in Light, light fill in
                            // Dark/ExtraDark — never accent, never a
                            // black block in Light).
                            if (visualSelected) colors.highlightFill else Color.Transparent,
                            CircleShape,
                        )
                        .clickable {
                            // Re-tapping the current tab is silent, except
                            // Search: re-tapping it re-activates the dock
                            // input (ADR-0016), so it always confirms.
                            if (tab != destination || tab == EssenciaDestination.Search) {
                                haptics.perform(EssenciaHaptic.Tap)
                            }
                            onSelect(tab)
                            // Tap-to-Search activates the dock search input
                            // (ADR-0016); re-tapping Search while it is the
                            // current tab re-activates it after a close.
                            if (tab == EssenciaDestination.Search) {
                                onActivateSearch()
                            }
                        }
                        .semantics {
                            role = Role.Tab
                            this.selected = selected
                        }
                        .padding(horizontal = EssenciaSpacing.md, vertical = EssenciaSpacing.xs),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        // Active (filled/bold) vs inactive (outlined/hollow)
                        // twin in lockstep with the pill highlight (2026-12-24
                        // dock-pair handout); both twins share one footprint.
                        painter = EssenciaIcons.painter(tab.icon, selected = visualSelected),
                        contentDescription = tab.label,
                        tint = if (visualSelected) colors.highlightInk else colors.textMuted,
                        modifier = Modifier.size(24.dp),
                    )
                    Text(
                        text = tab.label,
                        color = if (visualSelected) colors.highlightInk else colors.textMuted,
                        fontSize = EssenciaTypeSizes.caption,
                    )
                }
            }
        }
    }
}

/** Search-input mode of the dock (ADR-0016): the same stadium chrome,
 *  with the tab row replaced by a close affordance, the shared query
 *  field ([EssenciaTextField] — the one search field, bound to the
 *  scaffold-owned query), and a clear affordance while the query is
 *  non-empty. The back arrow always concludes search ([onClose]) and
 *  restores the tab row in both modes; mode switching lives in the
 *  scaffold's floating [SearchModeSwitcher]. Clearing the text does not
 *  conclude search.
 *
 *  Ask mode (ADR-0109 §5, phase 5): [askMode] keeps the same 64.dp row
 *  (ADR-0019) but swaps the field to the "Ask a question…" input
 *  (IME Send submits via [onSubmitAsk]) and replaces the clear
 *  slot with one Send/Stop slot — Stop while [askGenerating], Send
 *  otherwise (highlightFill/highlightInk when actionable). */
@Composable
private fun SearchDockInput(
    query: String,
    onQueryChange: (String) -> Unit,
    onClose: () -> Unit,
    focusRequester: FocusRequester,
    canFocus: Boolean,
    askMode: Boolean = false,
    askGenerating: Boolean = false,
    onSubmitAsk: () -> Unit = {},
    onStopAsk: () -> Unit = {},
) {
    val colors = EssenciaTheme.colors
    val haptics = rememberEssenciaHaptics()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                horizontal = EssenciaSpacing.sm,
                // xs (not the tab row's sm): with the field's internal
                // 56.dp this makes the search dock's inner height 64.dp,
                // matching the regular dock's ~64.8.dp (48.dp content +
                // sm padding) so both stadiums occupy the same bounds
                // (ADR-0019). Shrinking the field itself to 48.dp clips
                // its text — Material's decoration lays out for 56.dp.
                vertical = EssenciaSpacing.xs,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .clickable {
                    haptics.perform(EssenciaHaptic.Tap)
                    onClose()
                }
                .semantics {
                    // Mode switching belongs to SearchModeSwitcher: the
                    // back arrow always concludes search and restores the
                    // 4-tab bar (ADR-0016, 2026-12-24 switcher handout).
                    contentDescription = "Close search"
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = EssenciaIcons.painter(UiIcon.ArrowBack),
                contentDescription = null,
                tint = colors.textMuted,
                modifier = Modifier.size(24.dp),
            )
        }
        EssenciaTextField(
            value = query,
            onValueChange = onQueryChange,
            placeholder = if (askMode) "Ask a question\u2026" else "Find notes, tapes, or tasks\u2026",
            singleLine = true,
            // Ask mode submits through the IME send key (ADR-0109 §5);
            // Find mode keeps the plain search keyboard.
            keyboardOptions = if (askMode) {
                KeyboardOptions.Default.copy(imeAction = ImeAction.Send)
            } else {
                KeyboardOptions.Default
            },
            keyboardActions = if (askMode) {
                KeyboardActions(onSend = { onSubmitAsk() })
            } else {
                KeyboardActions.Default
            },
            // Blend into the dock: same fill as the tab bar surface and
            // borderless — no focus-ring outline around the search input;
            // the dock's own hairline is the only chrome.
            containerColor = colors.surfaceRaised,
            focusedBorderColor = colors.surfaceRaised,
            unfocusedBorderColor = colors.surfaceRaised,
            modifier = Modifier
                .weight(1f)
                // Capped at the field's natural 56.dp: the placeholder's
                // line height otherwise measures a few dp taller than
                // typed text, shifting the dock between empty and typed
                // states. (Dock-height parity with the tab dock comes
                // from the row padding above, not from shrinking this
                // field — ADR-0019.)
                .heightIn(max = 56.dp)
                .focusRequester(focusRequester)
                .focusProperties { this.canFocus = canFocus }
                .semantics {
                    contentDescription = if (askMode) "Ask a question" else "Find notes, tapes, or tasks"
                },
        )
        if (askMode) {
            // One Send/Stop slot (ADR-0109 §5): Stop while the answer
            // streams, Send otherwise. Send is Essential Yellow while
            // the question is actionable (2026-12-22 capture: yellow
            // background when the field has content); Stop keeps the
            // quiet highlight fill. Muted chrome (no fill) when the
            // question is blank and nothing is generating. Always a
            // 48.dp circle so the weighted field never resizes.
            AskDockActionButton(
                sendEnabled = !askGenerating && query.isNotBlank(),
                askGenerating = askGenerating,
                onSubmitAsk = onSubmitAsk,
                onStopAsk = onStopAsk,
            )
        } else {
            // The Clear slot appears only while the query is non-empty:
            // with the Ask bubble removed (2026-12-24 switcher handout —
            // mode switching lives in SearchModeSwitcher) the field keeps
            // its full trailing width. The dock's locked 64.dp inner
            // height is untouched — it comes from the field's 56.dp cap +
            // the xs vertical row padding (ADR-0019), not these slots.
            // Entrance/exit scales the circle in and out cleanly
            // (2026-12-24 micro-interactions handout); the press
            // compression shares this interaction source.
            val clearInteraction = remember { MutableInteractionSource() }
            AnimatedVisibility(
                visible = query.isNotEmpty(),
                enter = fadeIn(tween(140, easing = EssenciaMotion.EaseOut)) +
                    scaleIn(
                        animationSpec = tween(160, easing = EssenciaMotion.EaseOut),
                        initialScale = 0.78f,
                    ),
                exit = fadeOut(tween(110)) +
                    scaleOut(animationSpec = tween(110), targetScale = 0.78f),
            ) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .essenciaPressScale(clearInteraction, pressedScale = 0.92f)
                        .clip(CircleShape)
                        .clickable(interactionSource = clearInteraction) {
                            haptics.perform(EssenciaHaptic.Tap)
                            onQueryChange("")
                        }
                        .semantics { contentDescription = "Clear search" },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = EssenciaIcons.painter(UiIcon.Close),
                        contentDescription = null,
                        tint = colors.textMuted,
                        modifier = Modifier.size(24.dp),
                    )
                }
            }
        }
    }
}

/** Leaf composable for the Ask-mode Send/Stop button so typing the
 *  first character or clearing the query never recomposes the field.
 *  Shared with the inspector's Ask input dock (2026-12-30 Pass 1.2). */
@Composable
internal fun AskDockActionButton(
    sendEnabled: Boolean,
    askGenerating: Boolean,
    onSubmitAsk: () -> Unit,
    onStopAsk: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    val haptics = rememberEssenciaHaptics()
    // Send/Stop morph (2026-12-24 micro-interactions handout):
    // the fill and tint tween between the three states and the
    // glyph twists 90 degrees into the Stop cross — one
    // continuous morph, never a snap. The press compression
    // shares this interaction source.
    val sendInteraction = remember { MutableInteractionSource() }
    val actionFill = animateColorAsState(
        targetValue = when {
            sendEnabled -> colors.essentialYellow
            askGenerating -> colors.highlightFill
            else -> Color.Transparent
        },
        animationSpec = tween(EssenciaMotion.MORPH_MS, easing = EssenciaMotion.EaseOut),
        label = "askActionFill",
    )
    val actionTint = animateColorAsState(
        targetValue = when {
            sendEnabled -> colors.essentialYellowInk
            askGenerating -> colors.highlightInk
            else -> colors.textMuted
        },
        animationSpec = tween(EssenciaMotion.MORPH_MS, easing = EssenciaMotion.EaseOut),
        label = "askActionTint",
    )
    val actionTwist = animateFloatAsState(
        targetValue = if (askGenerating) 90f else 0f,
        animationSpec = tween(EssenciaMotion.MORPH_MS, easing = EssenciaMotion.EaseOut),
        label = "askActionTwist",
    )
    Box(
        modifier = Modifier
            .size(48.dp)
            .essenciaPressScale(
                sendInteraction,
                enabled = askGenerating || sendEnabled,
                pressedScale = 0.92f,
            )
            .clip(CircleShape)
            .drawBehind { drawCircle(color = actionFill.value) }
            .then(
                if (askGenerating || sendEnabled) {
                    Modifier.clickable(interactionSource = sendInteraction) {
                        // Send confirms the question; Stop is a
                        // plain tap (2026-12-24 interactions handout).
                        if (askGenerating) {
                            haptics.perform(EssenciaHaptic.Tap)
                            onStopAsk()
                        } else {
                            haptics.perform(EssenciaHaptic.Confirm)
                            onSubmitAsk()
                        }
                    }
                } else {
                    Modifier
                },
            )
            .semantics {
                contentDescription = if (askGenerating) "Stop generating" else "Send question"
            },
        contentAlignment = Alignment.Center,
    ) {
        AnimatedContent(
            targetState = askGenerating,
            transitionSpec = {
                (fadeIn(tween(150, easing = EssenciaMotion.EaseOut)) +
                    scaleIn(
                        animationSpec = tween(160, easing = EssenciaMotion.EaseOut),
                        initialScale = 0.72f,
                    )) togetherWith
                    (fadeOut(tween(110)) +
                        scaleOut(
                            animationSpec = tween(110),
                            targetScale = 0.72f,
                        ))
            },
            label = "askActionIcon",
        ) { generating ->
            Icon(
                painter = EssenciaIcons.painter(
                    // Stop while the answer streams, otherwise the
                    // composer's send glyph (ADR-0094).
                    if (generating) UiIcon.Close else UiIcon.ArrowForward,
                ),
                contentDescription = null,
                tint = actionTint.value,
                modifier = Modifier
                    .size(24.dp)
                    .graphicsLayer { rotationZ = actionTwist.value },
            )
        }
    }
}

/** Two-pill segmented capsule (2026-12-30 Pass 1.2): the shared
 *  Overview | Ask / Search | Ask Vault detent chrome. The dock variant
 *  (`onSheet = false`) keeps the floating switcher's exact look —
 *  `surfaceRaised` fill + `1.dp` `dividerSubtle` hairline; the sheet
 *  variant (`onSheet = true`) blends into the sheet surface — `surface`
 *  fill + `1.dp` `dividerStrong` hairline. Both: `xs` capsule padding,
 *  40.dp pills, `highlightFill` + `highlightInk` selection with the
 *  dock's settle spring (ADR-0071 semantics, never an accent block in
 *  Light), `EssenciaHaptic.Tick` on a real switch, `Role.Tab`
 *  semantics. Re-tapping the selected pill stays silent. */
@Composable
fun EssenciaSegmentedCapsule(
    firstLabel: String,
    secondLabel: String,
    secondSelected: Boolean,
    onSelectSecond: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    onSheet: Boolean = false,
) {
    val colors = EssenciaTheme.colors
    val haptics = rememberEssenciaHaptics()
    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(
                if (onSheet) colors.surface else colors.surfaceRaised,
                CircleShape,
            )
            .border(
                1.dp,
                if (onSheet) colors.dividerStrong else colors.dividerSubtle,
                CircleShape,
            )
            .padding(EssenciaSpacing.xs)
            .selectableGroup(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (isSecond in listOf(false, true)) {
            val selected = isSecond == secondSelected
            // Settle scale matching EssenciaBottomBar's tab pills: the
            // incoming highlight springs 0.96 -> 1.0, the outgoing eases
            // back.
            val scale = animateFloatAsState(
                targetValue = if (selected) 1f else 0.96f,
                animationSpec = spring(
                    dampingRatio = 0.65f,
                    stiffness = Spring.StiffnessMedium,
                ),
                label = "segmentedCapsuleSettle",
            )
            Box(
                modifier = Modifier
                    // 40.dp pill + xs capsule padding = ~48.dp capsule:
                    // compact above the 64.dp dock.
                    .heightIn(min = 40.dp)
                    .clip(CircleShape)
                    .graphicsLayer {
                        val s = scale.value
                        scaleX = s
                        scaleY = s
                    }
                    .background(
                        if (selected) colors.highlightFill else Color.Transparent,
                        CircleShape,
                    )
                    .clickable {
                        // Mode detent: only a real switch fires (re-tap of
                        // the selected pill is silent).
                        if (isSecond != secondSelected) {
                            haptics.perform(EssenciaHaptic.Tick)
                        }
                        onSelectSecond(isSecond)
                    }
                    .semantics {
                        role = Role.Tab
                        this.selected = selected
                    }
                    .padding(horizontal = EssenciaSpacing.md, vertical = EssenciaSpacing.xs),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (isSecond) secondLabel else firstLabel,
                    color = if (selected) colors.highlightInk else colors.textMuted,
                    fontSize = EssenciaTypeSizes.small,
                    fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                    maxLines = 1,
                )
            }
        }
    }
}

/** Shared `New` vocabulary (2026-12-30 Pass 1.6): the floating Search
 *  `[New]` pill and the inspector Ask row use the same compact verb, so
 *  resetting a chat is never called "Clear" anywhere. */
internal const val NEW_CHAT_LABEL = "New"
internal const val NEW_CHAT_CONTENT_DESCRIPTION = "New chat"

/** Pure gate for the floating `[New]` pill (2026-12-30 Pass 1.6):
 *  visible only when a chat exists AND the caller wired the reset. */
internal fun showNewChatPill(showNewChat: Boolean, onNewChat: (() -> Unit)?): Boolean =
    showNewChat && onNewChat != null

/** Floating Search | Ask Vault mode switcher (2026-12-24 switcher
 *  handout, `[New]` pill Pass 1.6): the dock variant of
 *  [EssenciaSegmentedCapsule], grouped with [EssenciaBottomBar] in the
 *  scaffold's bottom-aligned Column. When the Ask session holds a chat,
 *  a matching stadium `[New]` pill floats to the left of the capsule and
 *  resets the session; it animates horizontally from the capsule's end
 *  edge with the inter-pill gap inside the animated block, so no
 *  phantom shift remains while hidden. Switching modes keeps the typed
 *  query intact and never auto-submits (the user submits with Send /
 *  IME Send). */
@Composable
fun SearchModeSwitcher(
    askMode: Boolean,
    onSelectAskMode: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    showNewChat: Boolean = false,
    onNewChat: (() -> Unit)? = null,
) {
    val colors = EssenciaTheme.colors
    val haptics = rememberEssenciaHaptics()
    val newInteraction = remember { MutableInteractionSource() }
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AnimatedVisibility(
            visible = showNewChatPill(showNewChat, onNewChat),
            enter = fadeIn(tween(150, easing = EssenciaMotion.EaseOut)) +
                expandHorizontally(
                    animationSpec = tween(170, easing = EssenciaMotion.EaseOut),
                    expandFrom = Alignment.End,
                ),
            exit = fadeOut(tween(110)) +
                shrinkHorizontally(
                    animationSpec = tween(130),
                    shrinkTowards = Alignment.End,
                ),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        // Matches the capsule's 40.dp pill + xs padding.
                        .heightIn(min = 48.dp)
                        .essenciaPressScale(newInteraction, pressedScale = 0.94f)
                        .clip(CircleShape)
                        .background(colors.surfaceRaised, CircleShape)
                        .border(1.dp, colors.dividerSubtle, CircleShape)
                        .clickable(interactionSource = newInteraction) {
                            haptics.perform(EssenciaHaptic.Tap)
                            onNewChat?.invoke()
                        }
                        .semantics { contentDescription = NEW_CHAT_CONTENT_DESCRIPTION }
                        .padding(horizontal = EssenciaSpacing.md),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = NEW_CHAT_LABEL,
                        color = colors.textPrimary,
                        fontSize = EssenciaTypeSizes.small,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                    )
                }
                // Inside the animated block so the gap disappears cleanly
                // when the pill is hidden (no outer spacedBy shift).
                Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
            }
        }
        EssenciaSegmentedCapsule(
            firstLabel = "Search",
            secondLabel = "Ask Vault",
            secondSelected = askMode,
            onSelectSecond = onSelectAskMode,
        )
    }
}

