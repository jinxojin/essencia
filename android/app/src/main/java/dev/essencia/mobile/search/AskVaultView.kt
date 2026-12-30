package dev.essencia.mobile.search

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import dev.essencia.mobile.capture.formatMeetingTimestamp
import dev.essencia.mobile.components.AdwBoxedList
import dev.essencia.mobile.components.AdwButton
import dev.essencia.mobile.components.AdwRowContainer
import dev.essencia.mobile.components.AdwStatusChip
import dev.essencia.mobile.components.EssenciaBanner
import dev.essencia.mobile.components.EssenciaBannerTone
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaEmptyState
import dev.essencia.mobile.components.EssenciaPill
import dev.essencia.mobile.components.PicaMascotPose
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import uniffi.essencia_core.CaptureFfi
import uniffi.essencia_core.TaskFfi

/** Example questions of the Ask Vault idle state (ADR-0109 §5): short,
 *  vault-shaped prompts that demonstrate grounded retrieval — one tap
 *  submits, no typing needed. Plain sentence case, no jargon. */
private val ASK_EXAMPLE_QUESTIONS = listOf(
    "Summarize my recent notes",
    "What is due this week?",
    "Summarize my latest voice memo",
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
 * effects): a quiet `ASK VAULT` label (the New/Find header buttons were
 * removed 2026-12-22 per capture — the switcher above the dock owns
 * mode switching), honest states — NoModel with the Settings > Local Models CTA,
 * Idle with three tappable example pills, streamed turn cards with
 * prior turns, a copyable Failed banner — and tappable source citation
 * pills (compact, cited ones highlighted) that open the exact capture
 * in the inspector.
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
    Column(modifier = Modifier.fillMaxSize()) {
        // Quiet header: mono section label only (2026-12-22 capture —
        // the New/Find ghost buttons are gone). The floating switcher
        // above the dock switches modes (2026-12-24 handout); the dock's
        // back arrow closes search.
        Text(
            text = "Ask Vault",
            color = EssenciaTheme.colors.textPrimary,
            fontSize = EssenciaTypeSizes.small,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = EssenciaSpacing.xs),
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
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
                    title = "Ask your vault",
                    body = "Get a grounded answer from your captures " +
                        "and tasks. Everything stays on this device.",
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    // Center each row of example pills beneath the
                    // centered "Ask your vault" heading — a wrapped
                    // full-width FlowRow left-aligns rows by default.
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

/** Turn cards + failure banner + source pills. The current turn renders
 *  live while it generates (or failed mid-flight); completed turns come
 *  from the session memory, which always ends with the newest answer. */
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
    val listState = rememberLazyListState()
    // Review nit 5: follow the stream — keep the newest card, its
    // growing tokens, and any trailing SOURCES/Failed banner in view.
    val itemCount = state.turns.size +
        (if (showLiveCard) 1 else 0) +
        (if (state.phase == AskVaultPhase.Failed && state.error != null) 1 else 0) +
        (if (state.captureSources.isNotEmpty() || state.taskSources.isNotEmpty()) 1 else 0)
    LaunchedEffect(itemCount, state.answer.length) {
        if (itemCount > 0) listState.scrollToItem(itemCount - 1)
    }
    LazyColumn(
        state = listState,
        modifier = modifier,
        // Bottom clearance for the floating dock overlay (ADR-0015) +
        // the Search | Ask Vault switcher above it (2026-12-24
        // handout), same rhythm as the search result list: the SOURCES
        // pills scroll completely clear of both.
        contentPadding = PaddingValues(
            top = EssenciaSpacing.sm,
            bottom = AskDockBottomClearance,
        ),
        verticalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
    ) {
        // No key lambda: the session memory is capped at 3 turns and a
        // repeated question/answer pair would collide on a content key.
        items(state.turns) { turn ->
            AskTurnCard(question = turn.question, answer = turn.answer)
        }
        if (showLiveCard) {
            item(key = "live_turn") {
                AskTurnCard(
                    question = state.question,
                    answer = state.answer,
                    thinking = state.phase == AskVaultPhase.Generating,
                    waitingForProcessing = state.waitingForProcessing,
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
            }
        }
        if (state.captureSources.isNotEmpty() || state.taskSources.isNotEmpty()) {
            item(key = "sources") {
                AskSources(
                    state = state,
                    onOpenSourceCapture = onOpenSourceCapture,
                    onOpenSourceTask = onOpenSourceTask,
                )
            }
        }
    }
}

/** One question/answer card: question SemiBold at the title tier, the
 *  (streamed) answer selectable below it. [thinking] shows the quiet
 *  mono status line while a generating answer is still blank (review
 *  nit 5); [waitingForProcessing] swaps it for the honest engine-busy
 *  line (ADR-0109 §4). */
@Composable
private fun AskTurnCard(
    question: String,
    answer: String,
    thinking: Boolean = false,
    waitingForProcessing: Boolean = false,
) {
    val colors = EssenciaTheme.colors
    AdwBoxedList {
        AdwRowContainer {
            Text(
                text = question,
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (answer.isNotBlank()) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                SelectionContainer {
                    Text(
                        text = answer,
                        color = colors.textPrimary,
                        fontSize = EssenciaTypeSizes.body,
                    )
                }
            } else if (thinking) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                Text(
                    text = if (waitingForProcessing) {
                        "Waiting for capture processing…"
                    } else {
                        "Thinking…"
                    },
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.small,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
    }
}

/** Tappable Sources chips (ADR-0109 §5): `[n]` capture and `[Tn]` task
 *  citations of the newest answer. Cited indices highlight the pill
 *  (selected = highlightFill); tapping opens the source's capture — a
 *  tape capture also carries its matched seek offset (ADR-0113). */
@Composable
private fun AskSources(
    state: AskVaultUiState,
    onOpenSourceCapture: (CaptureFfi, Long?) -> Unit,
    onOpenSourceTask: (TaskFfi) -> Unit,
) {
    Text(
        text = "Sources",
        color = EssenciaTheme.colors.textPrimary,
        fontSize = EssenciaTypeSizes.small,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(horizontal = EssenciaSpacing.xs),
    )
    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
        verticalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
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
                // (44.dp hit area, sm spacing keeps targets distinct),
                // the same pattern as the Library/For You filter rows.
                compact = true,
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
                )
            } else {
                // Standalone task (no linked capture): a quiet
                // non-clickable chip cites it honestly — the old
                // tappable pill did nothing when tapped (2026-12-23
                // handout). Session lifecycle unchanged: the ASK VAULT
                // header stays button-free and concludeSearch keeps the
                // conversation alive across tab switches.
                AdwStatusChip(label = label)
            }
        }
    }
}