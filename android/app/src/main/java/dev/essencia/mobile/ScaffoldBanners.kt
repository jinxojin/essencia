package dev.essencia.mobile

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.essencia.mobile.components.AdwBoxedList
import dev.essencia.mobile.components.AdwButton
import dev.essencia.mobile.components.AdwIconButton
import dev.essencia.mobile.components.AdwRowContainer
import dev.essencia.mobile.components.AppToastHost
import dev.essencia.mobile.components.AppToasts
import dev.essencia.mobile.components.EssenciaBanner
import dev.essencia.mobile.components.EssenciaBannerTone
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.capture.ClipboardKind
import dev.essencia.mobile.capture.clipboardPreviewDisplay
import dev.essencia.mobile.components.EssenciaMotion
import dev.essencia.mobile.home.CaptureProcessor
import dev.essencia.mobile.home.formatElapsed
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import dev.essencia.mobile.theme.UiIcon
import androidx.compose.ui.text.font.FontWeight

/** Scaffold errors/notices float as the global toast
 *  (2026-12-15, ADR-0068 semantics preserved): pinned until
 *  dismissed, Dismiss clears the underlying state. Error
 *  keeps precedence over notice, as the inline banner did. */
@Composable
internal fun ScaffoldNoticeToast(session: WorkspaceSession, processor: CaptureProcessor) {
    val scaffoldToast = session.startupError ?: processor.error ?: processor.notice
    LaunchedEffect(scaffoldToast) {
        if (scaffoldToast != null) {
            AppToasts.show(scaffoldToast) {
                session.startupError = null
                processor.error = null
                processor.notice = null
            }
        }
    }
}

/** Hotkey voice recording chrome (ADR-0012/0017): recording is
 *  scaffold-owned, so its dot + timer + Stop render on every tab
 *  while active — there is no in-app capture UI to host them. */
@Composable
internal fun ScaffoldRecordChrome(processor: CaptureProcessor) {
    val colors = EssenciaTheme.colors
    if (processor.recording) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // Signal Red dot: reserved for live recording (design §0.2).
            Box(
                modifier = Modifier
                    .padding(horizontal = EssenciaSpacing.sm)
                    .size(EssenciaSpacing.sm)
                    .clip(CircleShape)
                    .background(colors.error),
            )
            Text(
                text = formatElapsed(
                    processor.recordingElapsedMs,
                ),
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontFamily = FontFamily.Monospace,
                style = TextStyle(fontFeatureSettings = "tnum"),
            )
            AdwButton(
                label = "Stop",
                modifier = Modifier.padding(start = EssenciaSpacing.sm),
                variant = EssenciaButtonVariant.Primary,
                onClick = { processor.stopRecording() },
            )
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
    }
}

/** Orphaned meeting draft recovery (ADR-0111 Phase 1 Slice B): a
 *  killed recording process left the draft on disk. Restyled to the
 *  floating AdwBoxedList card language (2026-12-28 handout): title +
 *  muted subtitle, a subtle × that defers the decision without
 *  deleting audio, and exactly two balanced bottom actions — Save
 *  (Primary, wider) and Discard (Ghost). */
@Composable
internal fun ScaffoldMeetingDraftBanner(
    draftCount: Int,
    onSave: () -> Unit,
    onDiscard: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    AdwBoxedList {
        AdwRowContainer {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (draftCount > 1) {
                            "$draftCount unsaved meetings"
                        } else {
                            "Unsaved meeting"
                        },
                        color = colors.textPrimary,
                        fontSize = EssenciaTypeSizes.body,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "Recovered from an interrupted recording.",
                        color = colors.textSecondary,
                        fontSize = EssenciaTypeSizes.small,
                    )
                }
                AdwIconButton(
                    icon = UiIcon.Close,
                    contentDescription = "Close",
                    onClick = onDismiss,
                )
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
            ) {
                AdwButton(
                    label = "Save",
                    modifier = Modifier.weight(1.5f),
                    variant = EssenciaButtonVariant.Primary,
                    onClick = onSave,
                )
                AdwButton(
                    label = "Discard",
                    modifier = Modifier.weight(1f),
                    variant = EssenciaButtonVariant.Ghost,
                    onClick = onDiscard,
                )
            }
        }
    }
}

/** Floating bottom overlay (2026-12-15): clipboard card +
 *  global toast stacked just above the dock — every banner/
 *  toast in the app floats here, never inline in content.
 *  [isSearchTab] lifts the stack above the Search tab's
 *  floating SearchModeSwitcher (2026-12-24 handout) via a
 *  graphicsLayer translation so tween frames never recompose
 *  or relayout the scaffold or banners. Orphaned meeting drafts
 *  (ADR-0111 Phase 1 Slice B) float above the clipboard card with
 *  the same entrance/exit motion + last-positive-count hold (2026-12-28
 *  handout). */
@Composable
internal fun ScaffoldFloatingBanners(
    processor: CaptureProcessor,
    isSearchTab: Boolean = false,
    orphanDraftCount: Int = 0,
    onSaveOrphanDrafts: () -> Unit = {},
    onDiscardOrphanDrafts: () -> Unit = {},
    onDismissOrphanDrafts: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val colors = EssenciaTheme.colors
    val searchClearance = animateDpAsState(
        targetValue = if (isSearchTab) EssenciaSpacing.xxxl + EssenciaSpacing.sm else 0.dp,
        animationSpec = tween(
            if (isSearchTab) EssenciaMotion.ENTER_MS else EssenciaMotion.EXIT_MS,
            easing = EssenciaMotion.EaseOut,
        ),
        label = "bannerSearchClearance",
    )
    Column(
        modifier = modifier
            .fillMaxWidth()
            .graphicsLayer { translationY = -searchClearance.value.toPx() }
            .padding(
                start = EssenciaSpacing.md,
                end = EssenciaSpacing.md,
                bottom = EssenciaSpacing.xxxl + EssenciaSpacing.md,
            ),
        verticalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
    ) {
        // Orphaned meeting draft recovery (ADR-0111 Phase 1 Slice B):
        // first in the stack, above the clipboard card. Same
        // entrance/exit + last-positive-count pattern as the clipboard
        // card (2026-12-28 handout): the card keeps its content
        // through the exit slide-out instead of popping. SideEffect
        // (2026-12-24 audit contract): the hold lands after
        // composition, never as a mid-composition state write.
        val hasOrphanDrafts = orphanDraftCount > 0
        var renderedOrphanCount by remember { mutableStateOf(orphanDraftCount) }
        SideEffect {
            if (hasOrphanDrafts) renderedOrphanCount = orphanDraftCount
        }
        AnimatedVisibility(
            visible = hasOrphanDrafts,
            enter = fadeIn(tween(EssenciaMotion.ENTER_MS, easing = EssenciaMotion.EaseOut)) +
                slideInVertically(
                    animationSpec = tween(EssenciaMotion.ENTER_MS, easing = EssenciaMotion.EaseOut),
                ) { it / 2 },
            exit = fadeOut(tween(EssenciaMotion.EXIT_MS)) +
                slideOutVertically(animationSpec = tween(EssenciaMotion.EXIT_MS)) { it / 2 },
        ) {
            ScaffoldMeetingDraftBanner(
                draftCount = renderedOrphanCount,
                onSave = onSaveOrphanDrafts,
                onDiscard = onDiscardOrphanDrafts,
                onDismiss = onDismissOrphanDrafts,
            )
        }
        // Clipboard suggestion (ADR-0089): the foreground probe
        // found copied content on opening Essencia. Scaffold-level
        // (like the recording chrome), so it offers capture on
        // whichever tab the user lands on; Capture/Dismiss own
        // the handled-state dedup in the processor.
        val suggestion = processor.clipboardSuggestion
        // Hold the last non-null suggestion (2026-12-24
        // micro-interactions handout): the card keeps its content
        // through the exit slide-out instead of flashing empty.
        // SideEffect (2026-12-24 audit): the hold updates land after
        // composition, never as a mid-composition state write.
        var renderedSuggestion by remember { mutableStateOf(suggestion) }
        SideEffect {
            if (suggestion != null) renderedSuggestion = suggestion
        }
        AnimatedVisibility(
            visible = suggestion != null,
            enter = fadeIn(tween(EssenciaMotion.ENTER_MS, easing = EssenciaMotion.EaseOut)) +
                slideInVertically(
                    animationSpec = tween(EssenciaMotion.ENTER_MS, easing = EssenciaMotion.EaseOut),
                ) { it / 2 },
            exit = fadeOut(tween(EssenciaMotion.EXIT_MS)) +
                slideOutVertically(animationSpec = tween(EssenciaMotion.EXIT_MS)) { it / 2 },
        ) {
            renderedSuggestion?.let { suggestion ->
                // Clipboard card (ADR-0089): no section label
                // (2026-12-15); Capture & Process is the one
                // documented unequal-pair exception — Execute
                // yellow at 1.5 weight, Dismiss ghost smaller.
                AdwBoxedList {
                    AdwRowContainer {
                        SelectionContainer {
                            Text(
                                text = when (suggestion.kind) {
                                    ClipboardKind.TEXT ->
                                        clipboardPreviewDisplay(suggestion.text.orEmpty())
                                    ClipboardKind.IMAGE -> "Copied image"
                                },
                                color = colors.textPrimary,
                                fontSize = EssenciaTypeSizes.small,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
                        ) {
                            AdwButton(
                                label = "Capture & Process",
                                modifier = Modifier.weight(1.5f),
                                variant = EssenciaButtonVariant.Execute,
                                onClick = { processor.captureClipboardSuggestion() },
                            )
                            AdwButton(
                                label = "Close",
                                modifier = Modifier.weight(1f),
                                variant = EssenciaButtonVariant.Ghost,
                                onClick = { processor.dismissClipboardSuggestion() },
                            )
                        }
                    }
                }
            }
        }
        // Experimental LiteRT-LM failure (2026-12-19): the notice +
        // one-tap fallback back to llama.cpp (Stable) float in the
        // bottom overlay above the dock (2026-12-22 maintainer
        // request) — dismissible, with the fallback button inside
        // the same banner, never inline in content.
        // Same entrance/exit + last-non-null pattern as the clipboard
        // card (2026-12-24 micro-interactions handout).
        val fallbackNotice = processor.engineFallbackNotice
        // SideEffect (2026-12-24 audit): same hold-after-composition
        // contract as the clipboard card above.
        var renderedFallback by remember { mutableStateOf(fallbackNotice) }
        SideEffect {
            if (fallbackNotice != null) renderedFallback = fallbackNotice
        }
        AnimatedVisibility(
            visible = fallbackNotice != null,
            enter = fadeIn(tween(EssenciaMotion.ENTER_MS, easing = EssenciaMotion.EaseOut)) +
                slideInVertically(
                    animationSpec = tween(EssenciaMotion.ENTER_MS, easing = EssenciaMotion.EaseOut),
                ) { it / 2 },
            exit = fadeOut(tween(EssenciaMotion.EXIT_MS)) +
                slideOutVertically(animationSpec = tween(EssenciaMotion.EXIT_MS)) { it / 2 },
        ) {
            renderedFallback?.let { renderedNotice ->
                // Side-by-side text actions (2026-12-22 maintainer
                // spec): llama.cpp wider (weight 1.5), the close
                // action thinner (1.0) — the documented unequal-pair
                // exception, mirroring the clipboard card. The
                // banner's × is replaced by the text button.
                EssenciaBanner(
                    message = renderedNotice,
                    tone = EssenciaBannerTone.Error,
                    action = {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
                        ) {
                            AdwButton(
                                label = "Use llama.cpp (Stable)",
                                modifier = Modifier.weight(1.5f),
                                variant = EssenciaButtonVariant.Primary,
                                // Guard (2026-12-24 audit): during the
                                // exit slide the banner still shows the
                                // held notice after the engine already
                                // switched — a second tap must not fire
                                // the fallback twice.
                                onClick = {
                                    if (processor.engineFallbackNotice != null) {
                                        processor.fallbackToStableEngine()
                                    }
                                },
                            )
                            AdwButton(
                                label = "Close",
                                modifier = Modifier.weight(1f),
                                variant = EssenciaButtonVariant.Ghost,
                                onClick = { processor.engineFallbackNotice = null },
                            )
                        }
                    },
                )
            }
        }
        AppToastHost()
    }
}
