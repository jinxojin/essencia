package dev.essencia.mobile.search

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.Text
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.essencia.mobile.capture.formatMeetingTimestamp
import dev.essencia.mobile.components.AdwButton
import dev.essencia.mobile.components.AdwStatusChip
import dev.essencia.mobile.components.EssenciaBanner
import dev.essencia.mobile.components.EssenciaBannerTone
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaEmptyState
import dev.essencia.mobile.components.EssenciaHaptic
import dev.essencia.mobile.components.EssenciaPill
import dev.essencia.mobile.components.PicaMascotPose
import dev.essencia.mobile.components.horizontalBleed
import dev.essencia.mobile.components.horizontalScrollEdgeFade
import dev.essencia.mobile.components.rememberEssenciaHaptics
import dev.essencia.mobile.theme.EssenciaIcons
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import dev.essencia.mobile.theme.UiIcon
import kotlinx.coroutines.delay
import uniffi.essencia_core.CaptureFfi
import uniffi.essencia_core.TaskFfi

/** Example questions of the Ask Vault idle state (ADR-0109 §5, 2026-12-30
 *  Pass 1.3 vocabulary): short, vault-shaped prompts that demonstrate
 *  grounded retrieval — one tap submits, no typing needed. Plain sentence
 *  case, no jargon. */
private val ASK_EXAMPLE_QUESTIONS = listOf(
    "Summarize my recent notes",
    "What is due this week?",
    "What came up in my latest tape?",
)

/** Source pill label (ADR-0113): "[n] Title", plus " · MM:SS" when a
 *  matched tape excerpt anchored a seek offset for this capture. Pure
 *  function — JVM-tested without Compose. */
internal fun askCaptureSourceLabel(index: Int, title: String, seekMs: Long?): String {
    val base = "[${index + 1}] ${title.ifBlank { "(untitled)" }}"
    return if (seekMs == null) base else "$base · ${formatMeetingTimestamp(seekMs)}"
}

/** Bottom clearance for the floating dock overlay (ADR-0015) plus the
 *  Search | Ask Vault switcher above it, shared by idle, no-model, and
 *  active conversation states so content always clears the capsule. */
private val AskDockBottomClearance =
    EssenciaSpacing.xxxl + EssenciaSpacing.xxxl + EssenciaSpacing.lg

/**
 * Ask Vault conversation view (ADR-0109 §5, phase 5): the ephemeral,
 * local-only grounded Q&A rendered on the Search tab while the dock is
 * in Ask mode. Monochrome token chrome only (no accent fills, no
 * effects): honest states — NoModel with the Settings > Local Models CTA,
 * Idle with three tappable example pills, a minimal chat conversation
 * (right-aligned user bubble + frameless assistant reply), a copyable
 * Failed banner — and a single-row horizontally scrolling citation rail
 * (compact cited pills highlighted) that opens the exact capture in the
 * inspector. The "Ask Vault" header and "Sources" heading were removed
 * 2026-12-30 Pass 1.3 (the switcher above the dock names the mode; the
 * rail attaches directly below the newest answer).
 */
@Composable
fun AskVaultView(
    state: AskVaultUiState,
    /** Example pill tap: submits the example as the next question. */
    onExampleQuestion: (String) -> Unit,
    /** Capture citation pill tap: opens that capture's inspector, with
      *  the tape seek offset when a matched excerpt anchored one
      *  (ADR-0113; null = no seek). */
    onOpenSourceCapture: (CaptureFfi, Long?) -> Unit,
    /** Task citation pill tap: opens the task's linked capture when it
      *  has one (tasks have no inspector of their own). */
    onOpenSourceTask: (TaskFfi) -> Unit,
    /** NoModel CTA: Settings > Local Models. */
    onOpenLocalModels: () -> Unit,
) {
    // Pure top canvas (2026-12-30 Pass 1.6): the old top-right Clear row
    // is gone. Resetting the session now lives in the floating [New]
    // pill beside Search | Ask Vault, so the conversation starts at the
    // top of the screen with zero chrome.
    Column(modifier = Modifier.fillMaxSize()) {
        when (state.phase) {
            // Honest no-model state: nothing retrieved, nothing
            // generated — one tap to the install page.
            AskVaultPhase.NoModel -> Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(
                        top = EssenciaSpacing.xl,
                        bottom = AskDockBottomClearance,
                    ),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Top,
            ) {
                ImeAwareAskEmptyState(
                    title = "No text model installed",
                    body = "Ask Vault answers only from your vault, " +
                        "on-device. Install a text model to start asking.",
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                AdwButton(
                    label = "Open Local Models",
                    onClick = onOpenLocalModels,
                    variant = EssenciaButtonVariant.Primary,
                )
            }
            // Fresh session: top-aligned, scrollable invitation +
            // example pills with clearance for the floating switcher
            // and dock (IME padding is already applied by ScaffoldScreen).
            AskVaultPhase.Idle -> Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(
                        top = EssenciaSpacing.md,
                        bottom = AskDockBottomClearance,
                    ),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Top,
            ) {
                ImeAwareAskEmptyState(
                    title = "Ask anything in your library",
                    body = "Answers come straight from your notes, tapes, and tasks \u2014 completely offline.",
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    // Center each row of example pills beneath the
                    // centered idle heading — a wrapped full-width
                    // FlowRow left-aligns rows by default.
                    horizontalArrangement = Arrangement.spacedBy(
                        EssenciaSpacing.sm,
                        Alignment.CenterHorizontally,
                    ),
                    verticalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                ) {
                    ASK_EXAMPLE_QUESTIONS.forEach { question ->
                        EssenciaPill(
                            label = question,
                            selected = false,
                            onClick = { onExampleQuestion(question) },
                        )
                    }
                }
            }
            // Generating / Answered / Stopped / Failed: the conversation.
            else -> AskConversation(
                state = state,
                onOpenSourceCapture = onOpenSourceCapture,
                onOpenSourceTask = onOpenSourceTask,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/**
 * Under-answer Copy / Share action row (2026-12-30 Pass 1.6): shared by
 * the Ask Vault conversation and the inspector's Ask tab so both surfaces
 * offer identical quiet icon actions. Renders nothing for a blank answer
 * (never on empty/thinking/streaming turns). Copy writes the answer text
 * to the clipboard and swaps to `UiIcon.Check` for 1.5 s with a Tap
 * haptic; Share opens the platform chooser defensively (a device with no
 * handler must not crash).
 */
@Composable
internal fun AskAnswerActions(
    answer: String,
    modifier: Modifier = Modifier,
) {
    if (answer.isBlank()) return
    val colors = EssenciaTheme.colors
    val haptics = rememberEssenciaHaptics()
    val context = LocalContext.current
    var copied by remember(answer) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1_500L)
            copied = false
        }
    }
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(width = 28.dp, height = 32.dp)
                .clip(CircleShape)
                .clickable {
                    val clipboard =
                        context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    clipboard?.setPrimaryClip(
                        ClipData.newPlainText("Essencia answer", answer),
                    )
                    haptics.perform(EssenciaHaptic.Tap)
                    copied = true
                }
                .semantics { contentDescription = "Copy answer" },
            contentAlignment = Alignment.CenterStart,
        ) {
            Icon(
                painter = EssenciaIcons.painter(if (copied) UiIcon.Check else UiIcon.Copy),
                contentDescription = null,
                tint = if (copied) colors.textPrimary else colors.textMuted,
                modifier = Modifier.size(16.dp),
            )
        }
        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(CircleShape)
                .clickable {
                    haptics.perform(EssenciaHaptic.Tap)
                    try {
                        context.startActivity(
                            Intent.createChooser(
                                Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_TEXT, answer)
                                },
                                null,
                            ),
                        )
                    } catch (_: Exception) {
                        // No share handler on this device: never crash.
                    }
                }
                .semantics { contentDescription = "Share answer" },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = EssenciaIcons.painter(UiIcon.ShareUpload),
                contentDescription = null,
                tint = colors.textMuted,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

/**
 * Answer-action gate (2026-12-30 Pass 1.6): never shown on Idle, NoModel,
 * or a streaming/thinking turn. Pure — JVM-tested.
 */
internal fun askAnswerActionsAllowed(phase: AskVaultPhase): Boolean =
    phase != AskVaultPhase.Idle &&
        phase != AskVaultPhase.NoModel &&
        phase != AskVaultPhase.Generating

/**
 * Newest settled answer eligible for under-citation Copy/Share
 * (2026-12-30 Pass 1.6): null while generating (never on a streaming
 * turn), otherwise the live-card answer when the live card owns the
 * newest turn, else the newest remembered turn's answer. Blank answers
 * never yield actions. Pure — JVM-tested.
 */
internal fun askVaultLatestSettledAnswer(
    state: AskVaultUiState,
    showLiveCard: Boolean,
): String? {
    if (!askAnswerActionsAllowed(state.phase)) return null
    return if (showLiveCard) {
        state.answer.takeIf { it.isNotBlank() }
    } else {
        state.turns.lastOrNull()?.answer?.takeIf { it.isNotBlank() }
    }
}

/**
 * Isolated IME-aware empty-state wrapper for Ask Vault. Reads
 * `WindowInsets.ime` in a leaf scope via `derivedStateOf` so only
 * the open/closed boolean transition triggers recomposition (never
 * per-frame inset animation ticks), and omits the mascot while the
 * soft keyboard is open so all example prompt chips sit above the
 * floating Search | Ask Vault capsule without scrolling.
 */
@Composable
private fun ImeAwareAskEmptyState(
    title: String,
    body: String,
) {
    val density = LocalDensity.current
    val ime = WindowInsets.ime
    val imeVisible by remember(density, ime) {
        derivedStateOf { ime.getBottom(density) > 0 }
    }
    EssenciaEmptyState(
        title = title,
        body = body,
        mascot = if (imeVisible) null else PicaMascotPose.Ask,
    )
}

/**
 * Turn bubbles + failure banner + citation rail. The current turn renders
 * live while it generates (or failed mid-flight); completed turns come
 * from the session memory, which always ends with the newest answer.
 * Inter-turn spacing is lg (2026-12-30 Pass 1.3 chat rhythm); the
 * citation rail attaches closely (sm) below the newest answer.
 */
@Composable
private fun AskConversation(
    state: AskVaultUiState,
    onOpenSourceCapture: (CaptureFfi, Long?) -> Unit,
    onOpenSourceTask: (TaskFfi) -> Unit,
    modifier: Modifier = Modifier,
) {
    val showLiveCard = state.phase == AskVaultPhase.Generating ||
        state.phase == AskVaultPhase.Failed ||
        // Stopped before token 1: never entered turns, so render its
        // question card here instead of orphaned source chips.
        (state.phase == AskVaultPhase.Stopped &&
            state.question.isNotBlank() &&
            state.answer.isBlank()) ||
        // Review bug 1: the empty-retrieval refusal lands as an
        // Answered turn that never enters the session memory — render
        // it as the live card so the refusal is never a blank screen.
        (state.phase == AskVaultPhase.Answered &&
            state.question.isNotBlank() &&
            state.turns.lastOrNull()?.let {
                it.question == state.question && it.answer == state.answer
            } != true)
    val hasTrailingRail = state.captureSources.isNotEmpty() || state.taskSources.isNotEmpty()
    val latestSettledAnswer = askVaultLatestSettledAnswer(state, showLiveCard)
    val actionsAllowed = askAnswerActionsAllowed(state.phase)
    val listState = rememberLazyListState()
    // Review nit 5: follow the stream — keep the newest card, its
    // growing tokens, and any trailing rail/Failed banner in view.
    val itemCount = state.turns.size +
        (if (showLiveCard) 1 else 0) +
        (if (state.phase == AskVaultPhase.Failed && state.error != null) 1 else 0) +
        (if (hasTrailingRail) 1 else 0)
    LaunchedEffect(itemCount, state.answer.length) {
        if (itemCount > 0) listState.scrollToItem(itemCount - 1)
    }
    LazyColumn(
        state = listState,
        modifier = modifier,
        // Bottom clearance for the floating dock overlay (ADR-0015) +
        // the Search | Ask Vault switcher above it (2026-12-24
        // handout), same rhythm as the search result list: the citation
        // pills scroll completely clear of both.
        contentPadding = PaddingValues(
            top = EssenciaSpacing.sm,
            bottom = AskDockBottomClearance,
        ),
    ) {
        // No key lambda: the session memory is capped at 3 turns and a
        // repeated question/answer pair would collide on a content key.
        itemsIndexed(state.turns) { index, turn ->
            AskChatTurn(question = turn.question, answer = turn.answer)
            // While the live card owns the newest reply, every remembered
            // turn is an older settled turn (never the rail owner).
            val isNewestTurn = !showLiveCard && index == state.turns.lastIndex
            val attachRail = hasTrailingRail &&
                !(state.phase == AskVaultPhase.Failed && state.error != null) &&
                isNewestTurn
            if (!isNewestTurn) {
                // Older settled turns (2026-12-30 Pass 1.6): quiet
                // Copy/Share directly under the reply, then the lg
                // inter-turn gap.
                if (actionsAllowed && turn.answer.isNotBlank()) {
                    Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                    AskAnswerActions(answer = turn.answer)
                }
                Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
            } else if (attachRail) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            } else {
                // Newest settled turn with no citation rail: Copy/Share
                // directly under the answer (xs). With a rail present the
                // actions render under the citation strip below.
                val settled = latestSettledAnswer
                if (!showLiveCard && settled != null && !hasTrailingRail) {
                    Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                    AskAnswerActions(answer = settled)
                }
                Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
            }
        }
        if (showLiveCard) {
            item(key = "live_turn") {
                AskChatTurn(
                    question = state.question,
                    answer = state.answer,
                    thinking = state.phase == AskVaultPhase.Generating,
                    waitingForProcessing = state.waitingForProcessing,
                )
                val settled = latestSettledAnswer
                if (settled != null && !hasTrailingRail) {
                    Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                    AskAnswerActions(answer = settled)
                }
                Spacer(
                    modifier = Modifier.height(
                        if (hasTrailingRail) EssenciaSpacing.sm else EssenciaSpacing.lg,
                    ),
                )
            }
        }
        if (state.phase == AskVaultPhase.Failed && state.error != null) {
            // Copyable error banner (docs/COMPONENTS.md §4): the engine's
            // honest message, never a fabricated answer.
            item(key = "failed_banner") {
                EssenciaBanner(
                    message = state.error,
                    tone = EssenciaBannerTone.Error,
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
            }
        }
        if (hasTrailingRail) {
            item(key = "sources") {
                AskSources(
                    state = state,
                    onOpenSourceCapture = onOpenSourceCapture,
                    onOpenSourceTask = onOpenSourceTask,
                )
                val settled = latestSettledAnswer
                if (settled != null) {
                    Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                    AskAnswerActions(answer = settled)
                }
            }
        }
    }
}

/** One minimal chat turn (2026-12-30 Pass 1.3 Option A): a right-aligned
 *  user bubble (rounded, hairline border, max 290.dp — full question
 *  text, never truncated) above a frameless left-aligned assistant reply.
 *  [thinking] shows the calm animated 3-dot pulse + the quiet mono status
 *  line while a generating answer is still blank; [waitingForProcessing]
 *  swaps it for the honest engine-busy line (ADR-0109 §4). [onSheet]
 *  switches the bubble fill/border to the sheet's surface tiers (the
 *  inspector's Ask tab). Shared with the inspector (Pass 1.2 parity). */
@Composable
internal fun AskChatTurn(
    question: String,
    answer: String,
    thinking: Boolean = false,
    waitingForProcessing: Boolean = false,
    onSheet: Boolean = false,
) {
    val colors = EssenciaTheme.colors
    Column(modifier = Modifier.fillMaxWidth()) {
        if (question.isNotBlank()) {
            val bubbleShape = RoundedCornerShape(
                topStart = 18.dp,
                topEnd = 18.dp,
                bottomStart = 18.dp,
                bottomEnd = 4.dp,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                Text(
                    text = question,
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.body,
                    lineHeight = EssenciaTypeSizes.body * 1.4f,
                    modifier = Modifier
                        .widthIn(max = 290.dp)
                        .clip(bubbleShape)
                        .background(
                            // Elevated on-sheet bubble (2026-12-30 Pass 1.5):
                            // the modal sheet container is already
                            // surfaceRaised, so a textPrimary 8% tint lifts
                            // the bubble in every palette; off-sheet keeps
                            // the solid raised tier.
                            if (onSheet) colors.textPrimary.copy(alpha = 0.08f) else colors.surfaceRaised,
                            bubbleShape,
                        )
                        .border(
                            1.dp,
                            // Soft hairline (2026-12-30 Pass 1.5): lighter
                            // dividerStrong tint on the sheet.
                            if (onSheet) colors.dividerStrong.copy(alpha = 0.35f) else colors.dividerSubtle,
                            bubbleShape,
                        )
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                )
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        }
        if (answer.isNotBlank()) {
            SelectionContainer {
                Text(
                    text = answer,
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.body,
                    lineHeight = EssenciaTypeSizes.body * 1.48f,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(end = EssenciaSpacing.sm),
                )
            }
        } else if (thinking) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
            ) {
                AskThinkingDots()
                AnimatedThinkingLabel(
                    text = if (waitingForProcessing) {
                        "Waiting for capture processing…"
                    } else {
                        "Thinking…"
                    },
                )
            }
        }
    }
}

/** Draw-phase shimmer on the waiting label (2026-12-30 Pass 1.4): a
 *  textMuted -> textPrimary -> textMuted band sweeps across the text on
 *  an offscreen compositing layer while models prefill or the capture
 *  queue drains. The animated progress is read strictly in the draw
 *  phase (`drawWithContent`), never in composition (frame-rate
 *  invariant shared with [AskThinkingDots]). */
@Composable
private fun AnimatedThinkingLabel(text: String) {
    val colors = EssenciaTheme.colors
    val transition = rememberInfiniteTransition(label = "askThinkingLabelShimmer")
    val shimmerProgress = transition.animateFloat(
        initialValue = -0.4f,
        targetValue = 1.4f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1500, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "askThinkingShimmer",
    )
    Text(
        text = text,
        color = colors.textSecondary,
        fontSize = EssenciaTypeSizes.small,
        fontFamily = FontFamily.Monospace,
        modifier = Modifier
            .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
            .drawWithContent {
                drawContent()
                if (size.width <= 0f) return@drawWithContent
                val p = shimmerProgress.value
                val band = size.width * 0.45f
                val startX = (p * size.width) - band
                val endX = startX + (band * 2f)
                drawRect(
                    brush = Brush.horizontalGradient(
                        colors = listOf(
                            colors.textMuted,
                            colors.textPrimary,
                            colors.textMuted,
                        ),
                        startX = startX,
                        endX = endX,
                    ),
                    blendMode = BlendMode.SrcIn,
                )
            },
    )
}

/** Calm animated 3-dot pulse for a generating answer (2026-12-30 Pass
 *  1.3): monochrome textSecondary dots breathing in sequence. The
 *  animated alpha is read strictly in the draw phase
 *  (`Modifier.graphicsLayer`), never in a composition-phase color
 *  (compose-design frame-rate invariant). */
@Composable
private fun AskThinkingDots() {
    val colors = EssenciaTheme.colors
    val transition = rememberInfiniteTransition(label = "askThinkingPulse")
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.xs),
    ) {
        repeat(3) { index ->
            val alpha = transition.animateFloat(
                initialValue = 0.25f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 900, delayMillis = index * 150),
                    repeatMode = RepeatMode.Reverse,
                ),
                label = "askThinkingDot$index",
            )
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(colors.textSecondary, CircleShape)
                    .graphicsLayer { this.alpha = alpha.value },
            )
        }
    }
}

/** Single-row horizontal citation rail (2026-12-30 Pass 1.3, full-bleed
 *  Pass 1.4): `[n]` capture and `[Tn]` task citations of the newest
 *  answer scroll horizontally instead of wrapping. The bleed (the
 *  scaffold's md horizontal inset) lets overflowing pills sweep to the
 *  screen edges edge-to-edge; the inner md padding keeps the first pill
 *  flush with the answer text. Cited indices highlight the pill
 *  (selected = highlightFill); tapping opens the source's capture — a
 *  tape capture also carries its matched seek offset (ADR-0113). The
 *  "Sources" heading is gone: the rail attaches directly below the
 *  newest answer. */
@Composable
private fun AskSources(
    state: AskVaultUiState,
    onOpenSourceCapture: (CaptureFfi, Long?) -> Unit,
    onOpenSourceTask: (TaskFfi) -> Unit,
) {
    // Scroll-aware edge fade (2026-12-30 Pass 1.5): the fade sits after
    // the bleed and before the scroll so its mask covers the viewport.
    val citationScrollState = rememberScrollState()
    CompositionLocalProvider(
        LocalMinimumInteractiveComponentSize provides Dp.Unspecified,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalBleed(EssenciaSpacing.md)
                .horizontalScrollEdgeFade(citationScrollState)
                .horizontalScroll(citationScrollState)
                .padding(horizontal = EssenciaSpacing.md),
            horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            state.captureSources.forEachIndexed { index, capture ->
                val seekMs = state.captureAnchors
                    .firstOrNull { it.captureId == capture.id }
                    ?.seekMs
                EssenciaPill(
                    label = askCaptureSourceLabel(index, capture.title, seekMs),
                    selected = (index + 1) in state.citedIndices,
                    onClick = { onOpenSourceCapture(capture, seekMs) },
                    // Dense metadata row: the compact filter-pill form
                    // (tightHeight strips the 44.dp envelope), the same
                    // pattern as the Library/For You filter rows.
                    compact = true,
                    tightHeight = true,
                )
            }
            state.taskSources.forEachIndexed { index, task ->
                val label = "[T${index + 1}] ${task.title.ifBlank { "(untitled)" }}"
                if (task.captureId != null) {
                    EssenciaPill(
                        label = label,
                        selected = (index + 1) in state.citedTaskIndices,
                        onClick = { onOpenSourceTask(task) },
                        compact = true,
                        tightHeight = true,
                    )
                } else {
                    // Standalone task (no linked capture): a quiet
                    // non-clickable chip cites it honestly — the old
                    // tappable pill did nothing when tapped (2026-12-23
                    // handout).
                    AdwStatusChip(label = label)
                }
            }
        }
    }
}