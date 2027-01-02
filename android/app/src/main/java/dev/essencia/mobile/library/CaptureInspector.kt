package dev.essencia.mobile.library

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.essencia.mobile.components.ADW_CONTROL_RADIUS
import dev.essencia.mobile.components.ADW_INNER_RADIUS
import dev.essencia.mobile.components.ADW_ROW_PAD_H
import dev.essencia.mobile.components.ADW_ROW_PAD_V
import dev.essencia.mobile.components.AdwActionRow
import dev.essencia.mobile.components.AdwBoxedList
import dev.essencia.mobile.components.AdwButton
import dev.essencia.mobile.components.AdwIconButton
import dev.essencia.mobile.components.AdwPreferencesGroup
import dev.essencia.mobile.components.AdwSplitButton
import dev.essencia.mobile.components.AskDockActionButton
import dev.essencia.mobile.components.EssenciaBanner
import dev.essencia.mobile.components.EssenciaBannerTone
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.EssenciaEmptyState
import dev.essencia.mobile.components.EssenciaModalSheet
import dev.essencia.mobile.components.EssenciaMotion
import dev.essencia.mobile.components.EssenciaPill
import dev.essencia.mobile.components.EssenciaProcessingCard
import dev.essencia.mobile.components.EssenciaSectionLabel
import dev.essencia.mobile.components.EssenciaSegmentedCapsule
import dev.essencia.mobile.components.EssenciaStatusChip
import dev.essencia.mobile.components.EssenciaSwitch
import dev.essencia.mobile.components.EssenciaTextField
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.essencia.mobile.components.NEW_CHAT_CONTENT_DESCRIPTION
import dev.essencia.mobile.components.NEW_CHAT_LABEL
import dev.essencia.mobile.components.horizontalBleed
import dev.essencia.mobile.components.horizontalScrollEdgeFade
import dev.essencia.mobile.components.PicaMascotPose
import dev.essencia.mobile.components.sanitizeTransportError
import dev.essencia.mobile.capture.TapeMarker
import dev.essencia.mobile.capture.TapeSpeakerDiarizer
import dev.essencia.mobile.capture.bodyWithoutMarkerLines
import dev.essencia.mobile.capture.encodeEmbeddingBytes
import dev.essencia.mobile.capture.formatTapeTimestamp
import dev.essencia.mobile.capture.parseTimestampMarkers
import dev.essencia.mobile.home.ProcessEngineAvailability
import dev.essencia.mobile.home.ProcessOverride
import dev.essencia.mobile.home.ProcessingStage
import dev.essencia.mobile.home.taskDueLabel
import dev.essencia.mobile.home.taskIsOverdue
import dev.essencia.mobile.models.InferenceEngine
import dev.essencia.mobile.models.TapeKindPreference
import dev.essencia.mobile.models.resolveSpeakerModelPaths
import dev.essencia.mobile.search.AskAnswerActions
import dev.essencia.mobile.search.AskChatTurn
import dev.essencia.mobile.search.AskTurn
import dev.essencia.mobile.search.TapeAskHandoff
import dev.essencia.mobile.sync.AutoSync
import dev.essencia.mobile.theme.EssenciaIcons
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import dev.essencia.mobile.theme.UiIcon
import uniffi.essencia_core.CaptureFfi
import uniffi.essencia_core.CollectionFfi
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_core.SpeakerTurnFfi
import uniffi.essencia_core.TapeSegmentFfi
import uniffi.essencia_core.TaskFfi
import uniffi.essencia_core.resolveMarkerSeekMs
import uniffi.essencia_core.updateMarkerLabelInBody
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Capture inspector sheet (desktop `inspector.rs`, mobile form):
 * title with the date stamp at its right (no kind header), image,
 * summary, voice player (below summary), body or transcript,
 * extracted links, tags (tap = search), linked tasks (toggle /
 * delete — ADR-0086), manual
 * collection pills, derived smart-collection rows, and the bottom
 * action bar: a leading Process / Reprocess split button beside
 * compact Edit, Share, and Move to Trash icon buttons. Inline
 * title/body editing mirrors desktop `StartEditCapture` (Save =
 * Primary, Cancel = Secondary; blank title keeps the stored one via
 * `set_capture_text`). No section headers for the meta/body blocks,
 * no HLC id line, and no standing AI-status chip (ADR-0020).
 * Incomplete captures spend the sheet's single Execute on Process;
 * completed captures demote to Secondary Reprocess (see
 * [inspectorProcessMode] and [inspectorProcessVariant]). Voice memos
 * with a locally playable file get the inline player (see
 * [VoiceMemoPlayer]). Auto-hidden screenshots show the
 * "Screenshot hidden · Restore image" pill (non-destructive discard,
 * 2026-12-18). Opened from Library, Search, and For You rows.
 */

internal enum class InspectorProcessMode {
    Process,
    Reprocess,
}

internal fun inspectorProcessMode(aiStatus: String): InspectorProcessMode =
    if (aiStatus.equals("completed", ignoreCase = true)) {
        InspectorProcessMode.Reprocess
    } else {
        InspectorProcessMode.Process
    }

internal fun inspectorProcessVariant(mode: InspectorProcessMode): EssenciaButtonVariant =
    when (mode) {
        InspectorProcessMode.Process -> EssenciaButtonVariant.Execute
        InspectorProcessMode.Reprocess -> EssenciaButtonVariant.Secondary
    }

internal fun inspectorShowsRetranscribeToggle(hasAudio: Boolean, transcript: String?): Boolean =
    hasAudio && !transcript.isNullOrBlank()

internal fun inspectorEngineDisplayLabel(engine: InferenceEngine): String = when (engine) {
    InferenceEngine.LLAMA_STABLE -> "llama.cpp (Stable)"
    InferenceEngine.LITERT_EXPERIMENTAL -> "LiteRT-LM"
    InferenceEngine.CUSTOM_ENDPOINT -> "Custom endpoint"
}

internal fun initialProcessEngineSelection(
    engineAvailability: ProcessEngineAvailability,
): InferenceEngine =
    if (engineAvailability.isReady(engineAvailability.activeEngine)) {
        engineAvailability.activeEngine
    } else {
        InferenceEngine.entries.firstOrNull { engineAvailability.isReady(it) }
            ?: engineAvailability.activeEngine
    }

internal fun buildInspectorProcessOverride(
    selectedEngine: InferenceEngine,
    activeEngine: InferenceEngine,
    retranscribeAudio: Boolean,
    showRetranscribeToggle: Boolean,
    isTape: Boolean,
    selectedTapeKind: TapeKindPreference,
    defaultTapeKind: TapeKindPreference,
): ProcessOverride = ProcessOverride(
    engine = selectedEngine.takeIf { it != activeEngine },
    retranscribeAudio = showRetranscribeToggle && retranscribeAudio,
    tapeKindOverride = selectedTapeKind.takeIf { isTape && it != defaultTapeKind },
)

/**
 * Restore-pill visibility (non-destructive auto-discard, 2026-12-18):
 * shown only while the capture is marked discarded AND its preserved
 * blob file is still on disk — a missing file means nothing to
 * restore, so the pill stays hidden and the capture simply reads as
 * image-less.
 */
internal fun inspectorShowsRestorePill(aiDiscarded: Boolean, blobFile: File?): Boolean =
    aiDiscarded && blobFile != null

/**
 * Marker-row visibility (ADR-0111 Phase 1, Tape Mode slice 3): tappable
 * `[MM:SS]` rows render only for a tape capture (the invariant `tape`
 * tag, legacy `meeting` read-compat, case-insensitive) whose body
 * carries parsed marker lines AND whose audio is locally playable
 * (a marker with no player to jump it would be a dead affordance).
 */
internal fun inspectorShowsMarkers(
    tags: List<String>,
    body: String,
    hasPlayableAudio: Boolean,
): Boolean =
    hasPlayableAudio &&
        tags.any { it.equals("tape", ignoreCase = true) ||
            it.equals("meeting", ignoreCase = true) } &&
        parseTimestampMarkers(body).isNotEmpty()

/**
 * Display-only marker list (2026-12-30 handout): legacy pre-patch tapes
 * can carry twin `[MM:SS]` lines in the same formatted second — the
 * inspector shows one pill per timestamp (first wins) so the pair never
 * renders as twins, while the saved body keeps every line untouched
 * (ADR-0111 invariant 1). Mirrors the duplicate-second guard both repos
 * apply at record time. Pure — JVM-tested.
 */
internal fun inspectorDisplayMarkers(body: String): List<TapeMarker> =
    parseTimestampMarkers(body).distinctBy { formatTapeTimestamp(it.timestampMs) }

/**
 * Pure display contract for the inspector processing telemetry strip
 * (2027-01-01 parity; desktop `inspector_processing_display`): the
 * same stage table on both shells. Counts and stage labels only —
 * never transcript content. Determinate progress renders ONLY when the
 * real fraction is known (`total > 1`); single-step stages
 * (`diarize`, `classify`, `reduce`) and not-yet-polled runs hide the
 * counter and render an honest indeterminate hairline — never a
 * fabricated "1 / 1" or a lone trailing ellipsis. Pure — JVM-tested.
 */
internal data class InspectorProcessingDisplay(
    val label: String,
    val counter: String?,
    val progress: Float?,
)

internal fun inspectorProcessingDisplay(
    processing: Boolean,
    queued: Boolean,
    stage: ProcessingStage?,
): InspectorProcessingDisplay {
    if (queued && !processing) {
        // Queued but not started: quiet label, static empty track.
        return InspectorProcessingDisplay("Queued", null, null)
    }
    val current = stage
        ?: return InspectorProcessingDisplay("Processing", null, null)
    val normalized = current.stage.lowercase()
    val label = when (normalized) {
        "transcribe" -> "Transcribing"
        "processing" -> "Processing"
        "diarize" -> "Identifying speakers"
        "classify" -> "Classifying"
        "map" -> "Summarizing"
        "reduce" -> "Finalizing summary"
        else -> current.stage.replaceFirstChar { it.uppercase() }
    }
    // Single-step stages (processing, diarize, classify, reduce)
    // never carry a counter; every other stage shows the real
    // fraction only when the total is known (total > 1) — never a
    // fabricated "1 / 1".
    val singleStep = normalized == "processing" ||
        normalized == "diarize" ||
        normalized == "classify" ||
        normalized == "reduce"
    return if (!singleStep && current.total > 1) {
        val completed = current.completed.coerceIn(0L, current.total)
        InspectorProcessingDisplay(
            label = label,
            counter = "$completed / ${current.total}",
            progress = completed.toFloat() / current.total.toFloat(),
        )
    } else {
        // Indeterminate: honest scanning hairline, no numbers.
        InspectorProcessingDisplay(label, null, null)
    }
}

/**
 * One structured block of a capture summary (2026-12-30 inspector
 * handout): Tape Mode summaries carry `Key decisions:`-style headings
 * and `- `/`• `/`* ` bullets; plain prose summaries are paragraphs.
 * Parsing is pure (no android.text.*) so JVM unit tests cover it
 * directly.
 */
internal sealed interface InspectorSummaryBlock {
    data class Paragraph(val text: String) : InspectorSummaryBlock
    data class Heading(val text: String) : InspectorSummaryBlock
    data class Bullet(val text: String) : InspectorSummaryBlock
}

internal fun parseInspectorSummaryBlocks(summary: String): List<InspectorSummaryBlock> {
    val trimmedLines = summary.split('\n').map { it.trim() }
    val blocks = mutableListOf<InspectorSummaryBlock>()
    val paragraph = mutableListOf<String>()
    fun flushParagraph() {
        if (paragraph.isNotEmpty()) {
            blocks += InspectorSummaryBlock.Paragraph(paragraph.joinToString("\n"))
            paragraph.clear()
        }
    }
    trimmedLines.forEachIndexed { index, line ->
        val nextNonBlank = trimmedLines.drop(index + 1).firstOrNull { it.isNotEmpty() }
        when {
            line.isEmpty() -> flushParagraph()
            isStructuredSummaryHeading(line, nextNonBlank) -> {
                flushParagraph()
                blocks += InspectorSummaryBlock.Heading(line)
            }
            isSummaryBulletLine(line) -> {
                flushParagraph()
                val text = when {
                    line.startsWith("- ") -> line.removePrefix("- ")
                    line.startsWith("• ") -> line.removePrefix("• ")
                    line.startsWith("* ") -> line.removePrefix("* ")
                    else -> line
                }
                blocks += InspectorSummaryBlock.Bullet(text)
            }
            else -> paragraph += line
        }
    }
    flushParagraph()
    return blocks
}

/**
 * User notes for the inspector body block (2026-12-30): marker lines
 * the pill row already shows are stripped (display dedup, ADR-0111
 * invariant 1), then the embedded transcript duplicate compose_body
 * appended is stripped so the spoken text renders once, under the
 * collapsible transcript. Pure — JVM-tested.
 */
internal fun inspectorUserNotes(body: String, transcript: String?, hasMarkers: Boolean): String {
    val withoutMarkers = if (hasMarkers) bodyWithoutMarkerLines(body) else body
    return stripEmbeddedTranscript(withoutMarkers, transcript)
}

/**
 * Ask tab guard (2026-12-30 Pass 1 follow-up): one predicate gates both
 * the pinned Overview | Ask pill bar and the Ask body branch, so the bar
 * can never hide while its body renders (or the reverse). Pure — JVM-tested.
 */
internal fun shouldShowInspectorAskTab(showAskTab: Boolean, editing: Boolean, trashed: Boolean): Boolean =
    showAskTab && !editing && !trashed

/**
 * Ask body display fragments (2026-12-30 Pass 1 follow-up): derived from
 * the controller state so a settled answer already stored in
 * [TapeAskUiState.turns] never renders a second copy under its turn,
 * while the in-flight question stays visible above the streaming answer
 * and an unrecorded failure or stop. [hasModel] (and the NoModel phase)
 * suppress the idle hint — the no-model state owns the body instead.
 * Pure — JVM-tested.
 */
internal data class TapeAskDisplayState(
    val showEmptyHint: Boolean,
    val inFlightQuestion: String?,
    val standaloneAnswer: String?,
    val showThinking: Boolean,
)

internal fun deriveTapeAskDisplayState(
    state: TapeAskUiState,
    hasModel: Boolean = true,
): TapeAskDisplayState {
    val lastTurn = state.turns.lastOrNull()
    val answerRecordedInTurns = state.answer.isNotBlank() &&
        lastTurn?.answer == state.answer &&
        (state.question.isBlank() || lastTurn?.question == state.question)
    val isGenerating = state.phase == TapeAskPhase.Generating
    val showInFlightQuestion = state.question.isNotBlank() &&
        (isGenerating ||
            (state.phase == TapeAskPhase.Failed && lastTurn?.question != state.question) ||
            // Stopped before any token (2026-12-30 Pass 1.2): the question
            // card must survive the stop instead of vanishing blank.
            (state.phase == TapeAskPhase.Stopped &&
                state.answer.isBlank() &&
                lastTurn?.question != state.question) ||
            (state.answer.isNotBlank() && !answerRecordedInTurns))
    val inFlightQuestion = state.question.takeIf { showInFlightQuestion }
    val standaloneAnswer = state.answer.takeIf {
        it.isNotBlank() && (isGenerating || !answerRecordedInTurns)
    }
    val showThinking = isGenerating && state.answer.isBlank() && !state.waitingForProcessing
    val showEmptyHint = hasModel &&
        state.phase != TapeAskPhase.NoModel &&
        state.turns.isEmpty() &&
        inFlightQuestion == null &&
        standaloneAnswer == null &&
        !isGenerating &&
        state.error == null
    return TapeAskDisplayState(
        showEmptyHint = showEmptyHint,
        inFlightQuestion = inFlightQuestion,
        standaloneAnswer = standaloneAnswer,
        showThinking = showThinking,
    )
}

/**
 * Session-non-empty gate for the inspector row's `New` pill (2026-12-30
 * Pass 1.6): hidden until a turn, answer, or error exists. Pure — JVM-tested.
 */
internal fun tapeAskHasChat(state: TapeAskUiState): Boolean =
    state.turns.isNotEmpty() || state.answer.isNotBlank() || state.error != null

/**
 * Under-answer action gate for the inspector Ask tab (2026-12-30 Pass
 * 1.6): completely hidden when no model is installed, on the important
 * idle hint, or while a turn streams/thinks. Pure — JVM-tested.
 */
internal fun tapeAskAnswerActionsAllowed(
    state: TapeAskUiState,
    display: TapeAskDisplayState,
    hasModel: Boolean,
): Boolean = hasModel &&
    state.phase != TapeAskPhase.NoModel &&
    state.phase != TapeAskPhase.Idle &&
    state.phase != TapeAskPhase.Generating &&
    !display.showEmptyHint

/**
 * Newest settled answer eligible for under-citation Copy/Share in the
 * inspector Ask tab (2026-12-30 Pass 1.6): null while generating (never
 * on a streaming turn), otherwise the live card's standalone answer when
 * a live turn owns the newest card, else the newest remembered turn's
 * answer. Blank answers never yield actions. Pure — JVM-tested.
 */
internal fun tapeAskLatestSettledAnswer(
    state: TapeAskUiState,
    display: TapeAskDisplayState,
): String? {
    if (state.phase == TapeAskPhase.Idle ||
        state.phase == TapeAskPhase.NoModel ||
        state.phase == TapeAskPhase.Generating
    ) {
        return null
    }
    val hasLiveTurn = display.inFlightQuestion != null || display.standaloneAnswer != null
    return if (hasLiveTurn) {
        display.standaloneAnswer?.takeIf { it.isNotBlank() }
    } else {
        state.turns.lastOrNull()?.answer?.takeIf { it.isNotBlank() }
    }
}

/**
 * Structured summary typography (2026-12-30 inspector handout): bold
 * headings, primary-ink paragraphs (1.45x), and hanging-indent bullets
 * (14.dp marker slot, 1.42x) — the summary reads as a document, not a
 * wall of muted text. A heading's trailing xs is its bullet's gap, so
 * Heading -> Bullet never double-spaces.
 */
@Composable
private fun InspectorSummaryBody(summary: String) {
    val colors = EssenciaTheme.colors
    val blocks = remember(summary) { parseInspectorSummaryBlocks(summary) }
    blocks.forEachIndexed { index, block ->
        when (block) {
            is InspectorSummaryBlock.Paragraph -> {
                if (index > 0) Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                Text(
                    text = block.text,
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.body,
                    lineHeight = EssenciaTypeSizes.body * 1.45f,
                )
            }
            is InspectorSummaryBlock.Heading -> {
                if (index > 0) Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                Text(
                    text = block.text,
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.body,
                    fontWeight = FontWeight.Bold,
                    lineHeight = EssenciaTypeSizes.body * 1.4f,
                )
                if (index < blocks.lastIndex) Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
            }
            is InspectorSummaryBlock.Bullet -> {
                if (index > 0 && blocks[index - 1] !is InspectorSummaryBlock.Heading) {
                    Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top,
                ) {
                    Box(modifier = Modifier.width(14.dp)) {
                        Text(
                            text = "•",
                            color = colors.textMuted,
                            fontSize = EssenciaTypeSizes.body,
                            lineHeight = EssenciaTypeSizes.body * 1.42f,
                        )
                    }
                    Text(
                        text = block.text,
                        modifier = Modifier.weight(1f),
                        color = colors.textPrimary,
                        fontSize = EssenciaTypeSizes.body,
                        lineHeight = EssenciaTypeSizes.body * 1.42f,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CaptureInspectorSheet(
    note: CaptureFfi,
    processing: Boolean,
    processEnabled: Boolean,
    imageFile: File?,
    audioFile: File?,
    // Live processing stage (ADR-0111 Phase 1): polled by the scaffold
    // while this capture runs; null between runs. Feeds the telemetry
    // strip card (`inspectorProcessingDisplay`).
    processingStage: ProcessingStage? = null,
    // Non-destructive auto-discard (2026-12-18): the preserved blob
    // of an AI-hidden screenshot (null = nothing hidden/available)
    // and the one-tap restore action (null disables the pill, e.g.
    // the trash-mode inspector).
    discardedImageFile: File? = null,
    onRestoreDiscardedImage: (() -> Unit)? = null,
    onProcess: () -> Unit,
    onProcessWithOverride: ((ProcessOverride) -> Unit)? = null,
    engineAvailability: ProcessEngineAvailability = ProcessEngineAvailability(),
    // Inspector Stop (2027-01-01 telemetry strip): while this capture
    // is queued or processing, the telemetry strip card carries a calm
    // monochrome Stop (the sheet's one Execute stays spent at rest);
    // null hides the Stop affordance entirely (trash-mode inspector).
    queued: Boolean = false,
    stopProcessing: (() -> Unit)? = null,
    onTrash: (() -> Unit)?,
    // Trash-mode actions (2026-12-14): when the capture is
    // trashed these replace Trash/Process/Edit — Restore, or
    // Delete permanently behind a confirm sheet.
    onRestore: (() -> Unit)? = null,
    onDeleteForever: (() -> Unit)? = null,
    onClose: () -> Unit,
    // Collections (ADR-0079): manual memberships toggle as pills,
    // smart collections show read-only (membership is derived).
    collections: List<CollectionFfi> = emptyList(),
    onToggleCollection: (CollectionFfi, Boolean) -> Unit = { _, _ -> },
    // Inspector parity (ADR-0086, desktop `inspector.rs` content in
    // mobile form): tasks extracted from this capture and derived
    // smart-collection state — resolved over the whole workspace
    // by `inspectorContext` (core derive). Related captures are
    // deliberately NOT shown (maintainer call: sheet bloat; the
    // same captures are a tag-tap away in Search).
    tasks: List<TaskFfi> = emptyList(),
    smartCollections: List<CollectionFfi> = emptyList(),
    smartCounts: Map<String, Int> = emptyMap(),
    smartMembershipIds: Set<String> = emptySet(),
    onToggleTask: (TaskFfi) -> Unit = {},
    onDeleteTask: (TaskFfi) -> Unit = {},
    // Manual due-date/time editing (desktop Quick Capture parity):
    // null hides the per-task due affordance (e.g. the trash-mode
    // inspector). Set writes a floating-local stamp + label snapshot
    // through CoreHandle.saveTask; clear nulls both.
    onSetTaskDue: ((TaskFfi, LocalDate, LocalTime?) -> Unit)? = null,
    onClearTaskDue: ((TaskFfi) -> Unit)? = null,
    onOpenCapture: (String) -> Unit = {},
    onSaveEdit: ((String, String) -> Unit)? = null,
    onTagClick: ((String) -> Unit)? = null,
    // Markdown render for the share sheet (core
    // `renderCaptureMarkdown` via the scaffold); null disables
    // the Markdown tile's core rendering (fallback in sheet).
    shareMarkdown: (() -> String?)? = null,
    // Tape speaker chips (ADR-0112 Slice 3): the core handle for
    // rename/remember/merge writes and the cluster extractor for
    // "Remember this voice". Null core hides the strip entirely
    // (non-tape captures). The embedding path resolves through the
    // shared Pass 1.7 speaker-model helper below.
    tapeSpeakerCore: CoreHandle? = null,
    tapeSpeakerDiarizer: TapeSpeakerDiarizer? = null,
    // Live transcript callback (ADR-0112 Slice 3.1): fired after
    // rename/remember/merge writes so the scaffold updates its note copy
    // and refreshes Library/Search immediately.
    onTapeTranscriptUpdated: ((String) -> Unit)? = null,
    // Tape-aware Ask seek (ADR-0113): a "[n] Title · MM:SS" citation tap
    // opens this sheet with a pending seek offset. The first audio load
    // applies it through the existing marker-seek path and hands it back
    // via [onInitialSeekConsumed] so a later open never re-seeks.
    initialSeekMs: Long? = null,
    onInitialSeekConsumed: (() -> Unit)? = null,
    // Inline "Ask this tape" backend (ADR-0113 Slice 2).
    tapeAskBackend: TapeAskBackend? = null,
    // Ask Vault handoff (2026-12-30 Pass 1.3): the slim right-aligned
    // action row's "Open in Ask Vault" carries the inline tape
    // conversation (turns, seek anchor, draft) into the vault session;
    // null hides the row (e.g. trash-mode inspector). The NoModel CTA
    // opens Settings > Local Models.
    onOpenInAskVault: ((TapeAskHandoff) -> Unit)? = null,
    onOpenLocalModels: (() -> Unit)? = null,
    // Speaker-model availability key from ScaffoldScreen so "Save voice"
    // refreshes immediately when models are installed or removed.
    speakerModelsKey: Any? = null,
    // Monotonic tick bumped by InspectorState when inbound peer sync
    // applies changes, so Tape speaker chips refresh live.
    inboundSyncTick: Int = 0,
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var speakerResumeTick by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                speakerResumeTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    // Pass 1.7: resolve the active speaker embedding model (custom ONNX
    // or built-in fallback) through the shared helper, never a hardcoded
    // catalog filename.
    val speakerEmbeddingModelFile = remember(context, note.id, speakerModelsKey, speakerResumeTick) {
        resolveSpeakerModelPaths(context)?.embeddingPath?.let(::File)
    }
    val bitmap = rememberCaptureBitmap(imageFile)
    var showImageViewer by remember { mutableStateOf(false) }
    // Inline title/body editing (desktop StartEditCapture parity):
    // drafts seed from the capture and reset per capture; Save goes
    // through `set_capture_text` (blank title keeps the stored one).
    var editing by remember(note.id) { mutableStateOf(false) }
    var titleDraft by remember(note.id) { mutableStateOf(note.title) }
    var bodyDraft by remember(note.id) { mutableStateOf(note.body) }
    // Draft resync while the read view shows (2026-12-23 handout):
    // background enrichment can update note.title/note.body while the
    // sheet is open, and remember(note.id) would otherwise hold stale
    // drafts that snap back on the first Save.
    LaunchedEffect(note.id, note.title, note.body, editing) {
        if (!editing) {
            titleDraft = note.title
            bodyDraft = note.body
        }
    }
    val trashed = note.trashedAt != null
    var showDeleteForeverConfirm by remember(note.id) { mutableStateOf(false) }
    // Linked-task delete confirmation (2026-12-23 Bucket 2): the × on
    // a linked task tombstones across paired devices, so it confirms
    // first — never a one-tap cross-device delete.
    var pendingDeleteTask by remember(note.id) { mutableStateOf<TaskFfi?>(null) }
    var showShare by remember(note.id) { mutableStateOf(false) }
    var showProcessOptions by remember(note.id) { mutableStateOf(false) }
    var selectedEngine by remember(note.id, engineAvailability.activeEngine) {
        mutableStateOf(initialProcessEngineSelection(engineAvailability))
    }
    var retranscribeAudio by remember(note.id) { mutableStateOf(false) }
    var selectedTapeKind by remember(note.id, engineAvailability.defaultTapeKind) {
        mutableStateOf(engineAvailability.defaultTapeKind)
    }
    // Linked task whose due-date/time editor sheet is open (null = closed).
    var dueEditTask by remember(note.id) { mutableStateOf<TaskFfi?>(null) }
    // Meeting marker seek (ADR-0111 Phase 1): tapping a `[MM:SS]` row
    // seeks the voice player; the nonce changes on every tap so a
    // re-tap of the same marker re-seeks.
    var seekRequest by remember(note.id) { mutableStateOf<Pair<Long, Int>?>(null) }
    var seekNonce by remember(note.id) { mutableIntStateOf(0) }
    var playbackPositionMs by remember(note.id) { mutableIntStateOf(0) }
    var playbackPlaying by remember(note.id) { mutableStateOf(false) }
    // ADR-0113: apply a pending Ask-citation seek once per open (the
    // scaffold hands it back through [onInitialSeekConsumed]); a capture
    // without audio simply consumes it.
    LaunchedEffect(note.id, initialSeekMs) {
        val seekMs = initialSeekMs ?: return@LaunchedEffect
        onInitialSeekConsumed?.invoke()
        if (audioFile == null) return@LaunchedEffect
        seekNonce++
        seekRequest = seekMs to seekNonce
    }
    // Collapsible transcript (2026-12-30 inspector handout): closed by
    // default so a long transcript never crowds the summary/notes; the
    // chevron rotates with the shared motion tokens and the rotation is
    // read in the draw phase only (ADR-0056). Resets per note.
    var transcriptExpanded by remember(note.id) { mutableStateOf(false) }
    val chevronRotation = animateFloatAsState(
        targetValue = if (transcriptExpanded) 180f else 0f,
        animationSpec = tween(EssenciaMotion.MORPH_MS, easing = EssenciaMotion.EaseOut),
    )
    // Option A inspector (2026-12-30 Pass 1 handout): the Overview | Ask
    // tab resets to Overview on every capture switch; the active marker
    // stamp drives the seek-only pill highlight; the long-press 'Label
    // marker' sheet keeps its marker + draft label per capture.
    var inspectorTab by remember(note.id) { mutableStateOf(InspectorTab.Overview) }
    // Stable body floor (2026-12-30 Pass 1.2): the tallest measured
    // Overview height keeps the Ask tab from jumping when switching;
    // the Ask body floors at 380.dp before Overview ever measures.
    var stableBodyHeightPx by remember(note.id) { mutableIntStateOf(0) }
    var activeMarkerStamp by remember(note.id) { mutableStateOf<String?>(null) }
    var labelMarker by remember(note.id) { mutableStateOf<TapeMarker?>(null) }
    var labelDraft by remember(note.id) { mutableStateOf("") }
    var askDraft by remember(note.id) { mutableStateOf("") }
    // Tape speaker strip (ADR-0112 Slice 3): segments load per note from
    // the database; every rename/remember/merge write bumps [tapeTick] so
    // the strip re-reads immediately — no stale labels after an action.
    // The transcript/aiStatus/processing keys re-run the load when a
    // background pass or sync lands while the sheet is open, so the
    // Speakers strip and turn snapping never sit stale (2026-12-31).
    val tapeScope = rememberCoroutineScope()
    val tapeAskController = remember(note.id, tapeAskBackend) {
        tapeAskBackend?.let { backend ->
            TapeAskController(scope = tapeScope, captureId = note.id, backend = backend)
        }
    }
    DisposableEffect(note.id, tapeAskController) {
        onDispose { tapeAskController?.reset() }
    }
    var tapeSegments by remember(note.id) { mutableStateOf<List<TapeSegmentFfi>>(emptyList()) }
    var tapeTick by remember(note.id) { mutableIntStateOf(0) }
    var speakerMenuCluster by remember(note.id) { mutableStateOf<UInt?>(null) }
    var speakerBusy by remember(note.id) { mutableStateOf(false) }
    var speakerError by remember(note.id) { mutableStateOf<String?>(null) }
    var speakerRenameDraft by remember(note.id) { mutableStateOf("") }
    // Live transcript synced with the capture prop so speaker edits update
    // "Show transcript", userNotes deduplication, and Share immediately
    // without closing the sheet (ADR-0112 Slice 3.1).
    var liveTranscript by remember(note.id) { mutableStateOf(note.transcript) }
    LaunchedEffect(note.id, note.transcript) {
        liveTranscript = note.transcript
    }

    LaunchedEffect(
        tapeSpeakerCore,
        note.id,
        tapeTick,
        note.transcript,
        note.aiStatus,
        processing,
        inboundSyncTick,
    ) {
        tapeSegments = withContext(Dispatchers.IO) {
            runCatching { tapeSpeakerCore?.listTapeSegments(note.id).orEmpty() }
                .getOrDefault(emptyList())
        }
    }

    val tapeClusters = remember(tapeSegments) {
        tapeSegments.groupBy { it.clusterId }
            .map { (clusterId, segs) ->
                TapeSpeakerCluster(
                    clusterId = clusterId,
                    label = segs.first().speakerLabel,
                    profileId = segs.first().speakerProfileId,
                )
            }
            .sortedBy { it.clusterId }
    }
    val speakerCluster = tapeClusters.firstOrNull { it.clusterId == speakerMenuCluster }
    // Transcript gate for the body sections and the Option A tab bar
    // (hoisted 2026-12-30: the pinned tab bar needs it before the body).
    val transcript = liveTranscript?.takeIf { it.isNotBlank() }
    val isTape = isTapeCapture(note.kind, note.tags)
    val hasAudio = audioFile != null
    val processMode = inspectorProcessMode(note.aiStatus)
    val showRetranscribeToggle = inspectorShowsRetranscribeToggle(
        hasAudio = hasAudio,
        transcript = transcript,
    )
    // Option A tab bar (2026-12-30 Pass 1 handout): Tape captures with
    // spoken content get the pinned Overview | Ask bar; it hides while
    // editing or in trash, and the body falls back to Overview whenever
    // the bar is hidden. The controller stays scoped to note.id, so tab
    // switching never drops the Ask session.
    val showAskTab = isTape &&
        (tapeSegments.isNotEmpty() || !transcript.isNullOrBlank()) &&
        tapeAskController != null
    // One guard for the pill bar and the Ask body (2026-12-30 follow-up):
    // both branches read the same predicate, so they can never disagree.
    val canShowAskTab = shouldShowInspectorAskTab(showAskTab, editing, trashed)

    fun renameTapeSpeaker(label: String) {
        val core = tapeSpeakerCore ?: return
        val cluster = speakerCluster ?: return
        val trimmed = label.trim()
        if (trimmed.isEmpty()) return
        speakerBusy = true
        speakerError = null
        tapeScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    core.renameTapeSpeaker(note.id, cluster.clusterId, trimmed, null)
                }
            }
            speakerBusy = false
            result.fold(
                onSuccess = { updated ->
                    liveTranscript = updated
                    speakerMenuCluster = null
                    tapeTick++
                    onTapeTranscriptUpdated?.invoke(updated)
                    AutoSync.schedule(context)
                },
                onFailure = {
                    speakerError = "Rename failed. Try again."
                },
            )
        }
    }

    fun rememberTapeVoice() {
        val core = tapeSpeakerCore ?: return
        val diarizer = tapeSpeakerDiarizer ?: return
        val audio = audioFile ?: return
        val cluster = speakerCluster ?: return
        val targetName = speakerRenameDraft.trim().ifBlank { cluster.label }
        speakerBusy = true
        speakerError = null
        tapeScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val modelFile = resolveSpeakerModelPaths(context)
                        ?.embeddingPath
                        ?.let(::File)
                        ?: throw IllegalStateException("Speaker embedding model missing")
                    val turns = tapeSegments
                        .filter { it.clusterId == cluster.clusterId }
                        .map { seg ->
                            SpeakerTurnFfi(
                                startMs = seg.startMs,
                                endMs = seg.endMs,
                                clusterId = seg.clusterId,
                            )
                        }
                    val vector = diarizer.extractClusterEmbedding(
                        modelFile.absolutePath,
                        audio.absolutePath,
                        turns,
                        Runtime.getRuntime().availableProcessors().coerceIn(1, 4),
                    )
                    val profileId = core.rememberSpeakerVoice(
                        existingProfileId = cluster.profileId,
                        displayName = targetName,
                        isSelf = false,
                        embeddingBytes = encodeEmbeddingBytes(vector.toList()),
                        now = Instant.now().toString(),
                    )
                    core.renameTapeSpeaker(note.id, cluster.clusterId, targetName, profileId)
                }
            }
            speakerBusy = false
            result.fold(
                onSuccess = { updated ->
                    liveTranscript = updated
                    speakerMenuCluster = null
                    tapeTick++
                    onTapeTranscriptUpdated?.invoke(updated)
                    AutoSync.schedule(context)
                },
                onFailure = {
                    speakerError = "Could not save this voice. Try again."
                },
            )
        }
    }

    fun mergeTapeSpeaker(targetClusterId: UInt) {
        val core = tapeSpeakerCore ?: return
        val cluster = speakerCluster ?: return
        speakerBusy = true
        speakerError = null
        tapeScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    core.mergeTapeSpeakers(note.id, cluster.clusterId, targetClusterId)
                }
            }
            speakerBusy = false
            result.fold(
                onSuccess = { updated ->
                    liveTranscript = updated
                    speakerMenuCluster = null
                    tapeTick++
                    onTapeTranscriptUpdated?.invoke(updated)
                    AutoSync.schedule(context)
                },
                onFailure = {
                    speakerError = "Merge failed. Try again."
                },
            )
        }
    }
    // Marker rows only for meeting captures whose body carries parsed
    // `[MM:SS] label` lines (the invariant marker block, §5 ADR-0111).
    // Keys cover every input of inspectorShowsMarkers — tags, body, and
    // the audio presence — so a body/tags/audio change never leaves a
    // stale marker list behind.
    val meetingMarkers = remember(note.id, note.body, note.tags, audioFile) {
        if (inspectorShowsMarkers(note.tags, note.body, audioFile != null)) {
            inspectorDisplayMarkers(note.body)
        } else {
            emptyList()
        }
    }
    // Section rhythm (2026-12-30 inspector handout): a section that ends
    // with a small (sm) bottom pad — the transcript header — hands the
    // next section sm so the visual gap stays an exact 16.dp; every
    // other section gap is md.
    var prevSectionHasSmBottomPad = false
    fun sectionGap(): Dp {
        val gap = if (prevSectionHasSmBottomPad) EssenciaSpacing.sm else EssenciaSpacing.md
        prevSectionHasSmBottomPad = false
        return gap
    }

    EssenciaModalSheet(onDismiss = onClose) {
        // No inner padding: EssenciaModalSheet already insets content
        // (lg horizontal / md vertical) for every sheet — the old
        // double padding put inspector content 40dp from the edge
        // while every other sheet sits at 24dp (2026-12-14 audit).
        // Option A (2026-12-30 Pass 1 handout): the header, the voice
        // player, and the Overview | Ask tab bar stay pinned above the
        // body region; only the body scrolls (weight(1f, fill = false)).
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = note.title.ifBlank { "(untitled)" },
                    modifier = Modifier.weight(1f),
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.md,
                    fontWeight = FontWeight.SemiBold,
                    // Ask-tab clamp (2026-12-30 Pass 1.4): a long Tape
                    // title never pushes the chat down while typing;
                    // Overview keeps the full multi-line title.
                    maxLines = if (canShowAskTab && inspectorTab == InspectorTab.Ask) {
                        1
                    } else {
                        Int.MAX_VALUE
                    },
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = captureMetaDate(note.createdAt, note.hlc),
                    modifier = Modifier.padding(top = EssenciaSpacing.xs),
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.caption,
                    fontFamily = FontFamily.Monospace,
                    style = TextStyle(fontFeatureSettings = "tnum"),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            // Any capture with locally playable audio shows the player
            // (ADR-0052): screenshot+voice combos are kind "screenshot"
            // with attached audio — gating on kind=="voice" hid their
            // player entirely.
            if (audioFile != null) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
                VoiceMemoPlayer(
                    file = audioFile,
                    fallbackDurationLabel = note.audioDuration,
                    seekRequest = seekRequest,
                    // Auto-compact mini-player on the Ask tab (2026-12-30
                    // Pass 1.4): the controller is remember(file)-scoped
                    // inside the player, so switching Overview <-> Ask
                    // never interrupts playback or resets the seek.
                    compact = canShowAskTab && inspectorTab == InspectorTab.Ask,
                    onPlaybackProgress = { pos, playing ->
                        playbackPositionMs = pos
                        playbackPlaying = playing
                    },
                )
            }
            // Hoisted session state (2026-12-30 Pass 1.5): read once above
            // the shared capsule row so the switcher and the Ask action
            // pills live on one persistent row.
            val askState = if (canShowAskTab) {
                tapeAskController?.state?.collectAsState()?.value
            } else {
                null
            }
            if (canShowAskTab) {
                // Tightened rhythm (2026-12-30 Pass 1.4): sm on the Ask
                // tab (the chat owns the height), smd elsewhere.
                Spacer(
                    modifier = Modifier.height(
                        if (inspectorTab == InspectorTab.Ask) {
                            EssenciaSpacing.sm
                        } else {
                            EssenciaSpacing.smd
                        },
                    ),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // ONE shared capsule (2026-12-30 Pass 1.5): hoisted
                    // out of the per-tab branches so switching Overview
                    // <-> Ask keeps the same node and its spring settle,
                    // and the Ask action pills share this row.
                    EssenciaSegmentedCapsule(
                        firstLabel = "Overview",
                        secondLabel = "Ask",
                        secondSelected = inspectorTab == InspectorTab.Ask,
                        onSelectSecond = { isAsk ->
                            inspectorTab = if (isAsk) InspectorTab.Ask else InspectorTab.Overview
                        },
                        onSheet = true,
                    )
                    Spacer(modifier = Modifier.weight(1f))
                    if (inspectorTab == InspectorTab.Ask && askState != null) {
                        tapeAskController?.let { controller ->
                            val hasChat = tapeAskHasChat(askState)
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (hasChat) {
                                    // Compact text pill (Pass 1.4), unified
                                    // to "New" (2026-12-30 Pass 1.6) so
                                    // both Ask Vault and the inspector reset
                                    // a chat with the same verb; hidden
                                    // while the session is empty.
                                    Box(
                                        modifier = Modifier
                                            .clip(CircleShape)
                                            .heightIn(min = 36.dp)
                                            .clickable {
                                                askDraft = ""
                                                controller.reset()
                                            }
                                            .padding(horizontal = EssenciaSpacing.xs)
                                            .semantics {
                                                contentDescription = NEW_CHAT_CONTENT_DESCRIPTION
                                            },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = NEW_CHAT_LABEL,
                                            color = colors.textSecondary,
                                            fontSize = EssenciaTypeSizes.caption,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                        )
                                    }
                                }
                                if (hasChat && onOpenInAskVault != null) {
                                    // Subtle divider (Pass 1.5): with the
                                    // sm arrangement it makes ~17.dp
                                    // between New and Ask Vault so a reach
                                    // for the handoff never clears the
                                    // session by accident.
                                    Box(
                                        modifier = Modifier
                                            .width(1.dp)
                                            .height(12.dp)
                                            .background(colors.dividerStrong.copy(alpha = 0.6f)),
                                    )
                                }
                                onOpenInAskVault?.let { openInAskVault ->
                                    // Full conversation handoff (2026-12-30
                                    // Pass 1.3): stop any active tape stream
                                    // first so its partial answer lands in
                                    // the carried turns, then hand the
                                    // snapshot (live transcript, seek anchor,
                                    // draft) to the vault session.
                                    Box(
                                        modifier = Modifier
                                            .clip(CircleShape)
                                            .heightIn(min = 36.dp)
                                            .clickable {
                                                // Safe no-op outside Generating; avoids
                                                // reading a frame-stale askState snapshot.
                                                controller.stop()
                                                val snapshot = controller.state.value
                                                val carriedTurns = buildList {
                                                    addAll(snapshot.turns)
                                                    val pending = AskTurn(
                                                        snapshot.question,
                                                        snapshot.answer,
                                                    )
                                                    if (snapshot.answer.isNotBlank() &&
                                                        snapshot.turns.lastOrNull() != pending
                                                    ) {
                                                        add(pending)
                                                    }
                                                }
                                                openInAskVault(
                                                    TapeAskHandoff(
                                                        capture = note.copy(transcript = liveTranscript),
                                                        turns = carriedTurns,
                                                        latestCitedTimestampMs = snapshot.citedTimestampsMs.firstOrNull(),
                                                        draftQuestion = askDraft,
                                                    ),
                                                )
                                            }
                                            .padding(horizontal = EssenciaSpacing.xs)
                                            .semantics { contentDescription = "Open in Ask Vault" },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.xs),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text(
                                                text = "Ask Vault",
                                                color = colors.textSecondary,
                                                fontSize = EssenciaTypeSizes.caption,
                                                fontWeight = FontWeight.Medium,
                                                maxLines = 1,
                                                softWrap = false,
                                            )
                                            Icon(
                                                painter = EssenciaIcons.painter(UiIcon.ArrowForward),
                                                contentDescription = null,
                                                tint = colors.textSecondary,
                                                modifier = Modifier.size(14.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (inspectorTab == InspectorTab.Ask) {
                    Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
                }
            }
            if (canShowAskTab && inspectorTab == InspectorTab.Ask && askState != null) {
                tapeAskController?.let { controller ->
                    val citationChips = remember(askState.citedTimestampsMs, tapeSegments) {
                        resolveTapeCitationChips(askState.citedTimestampsMs, tapeSegments)
                    }
                    // Ask Vault parity (2026-12-30 Pass 1.2): the same honest
                    // states as the vault — NoModel installs first, Idle invites
                    // with example pills, then the conversation streams.
                    val hasTapeModel = tapeAskBackend?.hasModel == true
                    val noModel = !hasTapeModel || askState.phase == TapeAskPhase.NoModel
                    val display = deriveTapeAskDisplayState(askState, hasTapeModel)
                    fun submitDraft() {
                        val question = askDraft.trim()
                        if (question.isNotEmpty()) {
                            askDraft = ""
                            controller.ask(question)
                        }
                    }
                    val density = LocalDensity.current
                    val stableBodyMinHeight = with(density) { stableBodyHeightPx.toDp() }
                        .coerceAtLeast(380.dp)
                    // Auto-scroll-to-bottom (2026-12-30 Pass 1.3 nit): the
                    // conversation column follows new turns, streaming
                    // tokens, and phase changes. Idle/NoModel stay pinned
                    // at the top (the guard skips the empty states), and
                    // maxValue rides the keys so a taller stream keeps
                    // scrolling to the true bottom.
                    val askScrollState = rememberScrollState()
                    LaunchedEffect(
                        askState.turns.size,
                        askState.answer.length,
                        askState.phase,
                        askScrollState.maxValue,
                    ) {
                        if (!noModel && !display.showEmptyHint) {
                            askScrollState.scrollTo(askScrollState.maxValue)
                        }
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            // Stable body floor (2026-12-30 Pass 1.2): the
                            // tallest Overview height, never below 380.dp, so
                            // switching tabs never jumps the sheet.
                            .heightIn(min = stableBodyMinHeight)
                            .weight(1f, fill = false),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                .verticalScroll(askScrollState),
                        ) {
                            when {
                                noModel -> {
                                    // Honest no-model state (ADR-0109 §5
                                    // parity): nothing installed, nothing
                                    // generated — one tap to the install
                                    // page. No input dock below.
                                    TapeAskImeAwareEmptyState(
                                        title = "No text model installed",
                                        body = "Ask this tape answers only from this recording, on-device. Install a text model to start asking.",
                                    )
                                    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                                    AdwButton(
                                        label = "Open Local Models",
                                        onClick = { onOpenLocalModels?.invoke() },
                                        variant = EssenciaButtonVariant.Primary,
                                        modifier = Modifier.align(Alignment.CenterHorizontally),
                                    )
                                }
                                display.showEmptyHint -> {
                                    // Idle invitation: the example pills
                                    // submit immediately (2026-12-30 Pass 1.2).
                                    TapeAskImeAwareEmptyState(
                                        title = "Ask about this recording",
                                        body = "Answers come straight from this tape\u2019s transcript and summary \u2014 completely offline.",
                                    )
                                    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                                    FlowRow(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(
                                            EssenciaSpacing.sm,
                                            Alignment.CenterHorizontally,
                                        ),
                                        verticalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                                    ) {
                                        listOf(
                                            "Summarize the key points",
                                            "What action items came up?",
                                            "Who spoke the most?",
                                        ).forEach { example ->
                                            EssenciaPill(
                                                label = example,
                                                selected = false,
                                                onClick = { controller.ask(example) },
                                                compact = true,
                                                onSheet = true,
                                            )
                                        }
                                    }
                                }
                                else -> {
                                    // Conversation (Ask Vault parity): settled
                                    // turns as chat bubbles, the live turn
                                    // streaming under its in-flight question,
                                    // the honest error banner, then the
                                    // seek-only citation rail (single row,
                                    // closely attached below the answer).
                                    val hasLiveTurn = display.inFlightQuestion != null ||
                                        display.standaloneAnswer != null
                                    val showAnswerActions = tapeAskAnswerActionsAllowed(
                                        state = askState,
                                        display = display,
                                        hasModel = hasTapeModel,
                                    )
                                    val latestSettledAnswer = tapeAskLatestSettledAnswer(
                                        state = askState,
                                        display = display,
                                    )
                                    askState.turns.forEachIndexed { index, turn ->
                                        AskChatTurn(
                                            question = turn.question,
                                            answer = turn.answer,
                                            onSheet = true,
                                        )
                                        // While a live card owns the newest
                                        // reply, every remembered turn is
                                        // an older settled turn.
                                        val isNewestTurn = !hasLiveTurn &&
                                            index == askState.turns.lastIndex
                                        val attachRail = askState.error == null &&
                                            citationChips.isNotEmpty() &&
                                            isNewestTurn
                                        if (!isNewestTurn) {
                                            // Older settled turns (2026-12-30
                                            // Pass 1.6): quiet Copy/Share
                                            // directly under the reply, then
                                            // the lg inter-turn gap.
                                            if (showAnswerActions && turn.answer.isNotBlank()) {
                                                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                                                AskAnswerActions(answer = turn.answer)
                                            }
                                            Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
                                        } else if (attachRail) {
                                            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                                        } else {
                                            // Newest settled turn with no
                                            // citation rail: Copy/Share
                                            // directly under the answer.
                                            // With a rail the actions render
                                            // under the citation strip below.
                                            val settled = latestSettledAnswer
                                            if (!hasLiveTurn &&
                                                citationChips.isEmpty() &&
                                                showAnswerActions &&
                                                settled != null
                                            ) {
                                                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                                                AskAnswerActions(answer = settled)
                                            }
                                            Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
                                        }
                                    }
                                    if (hasLiveTurn) {
                                        AskChatTurn(
                                            question = display.inFlightQuestion.orEmpty(),
                                            answer = display.standaloneAnswer.orEmpty(),
                                            // Generating (not display.showThinking):
                                            // AskChatTurn renders waitingForProcessing
                                            // only inside its thinking branch.
                                            thinking = askState.phase == TapeAskPhase.Generating,
                                            waitingForProcessing = askState.waitingForProcessing,
                                            onSheet = true,
                                        )
                                        val settled = latestSettledAnswer
                                        if (showAnswerActions &&
                                            settled != null &&
                                            citationChips.isEmpty()
                                        ) {
                                            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                                            AskAnswerActions(answer = settled)
                                        }
                                        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                                    }
                                    askState.error?.let { err ->
                                        val cleanErr = sanitizeTransportError(err).ifBlank { err }
                                        EssenciaBanner(
                                            message = cleanErr,
                                            tone = EssenciaBannerTone.Error,
                                            copyText = cleanErr,
                                            onDismiss = { tapeAskController?.clearError() },
                                        )
                                        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                                    }
                                    if (citationChips.isNotEmpty()) {
                                        // Single-row horizontal citation rail
                                        // (2026-12-30 Pass 1.3, full-bleed
                                        // Pass 1.4, scroll-aware edge fade
                                        // Pass 1.5): no "Moments" heading —
                                        // the pills sit directly under the
                                        // answer; the bleed (sheet's lg
                                        // horizontal inset) lets overflowing
                                        // pills sweep to the sheet edges with
                                        // zero mid-word clip wall, while the
                                        // inner padding keeps the first pill
                                        // flush with the reply text. The
                                        // fade sits after the bleed and
                                        // before the scroll so its mask
                                        // covers the viewport, not the
                                        // scrolled content's virtual width.
                                        val citationScrollState = rememberScrollState()
                                        CompositionLocalProvider(
                                            LocalMinimumInteractiveComponentSize provides Dp.Unspecified,
                                        ) {
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .horizontalBleed(EssenciaSpacing.lg)
                                                    .horizontalScrollEdgeFade(citationScrollState)
                                                    .horizontalScroll(citationScrollState)
                                                    .padding(horizontal = EssenciaSpacing.lg),
                                                horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                citationChips.forEach { chip ->
                                                    EssenciaPill(
                                                        label = chip.label,
                                                        selected = false,
                                                        onClick = {
                                                            if (audioFile != null) {
                                                                seekNonce++
                                                                seekRequest = chip.timestampMs to seekNonce
                                                            }
                                                        },
                                                        enabled = audioFile != null,
                                                        compact = true,
                                                        onSheet = true,
                                                        tightHeight = true,
                                                    )
                                                }
                                            }
                                        }
                                        // Under-citation Copy/Share
                                        // (2026-12-30 Pass 1.6): directly
                                        // beneath the citation strip.
                                        val settled = latestSettledAnswer
                                        if (showAnswerActions && settled != null) {
                                            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                                            AskAnswerActions(answer = settled)
                                        }
                                    }
                                }
                            }
                            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                        }
                        // Pinned stadium input dock (2026-12-30 Pass 1.2):
                        // Ask Vault parity chrome; NoModel hides it (nothing
                        // to ask until a model is installed).
                        if (!noModel) {
                            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(CircleShape)
                                    .background(colors.surface, CircleShape)
                                    .border(1.dp, colors.dividerStrong, CircleShape)
                                    .padding(
                                        horizontal = EssenciaSpacing.sm,
                                        vertical = EssenciaSpacing.xs,
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                EssenciaTextField(
                                    value = askDraft,
                                    onValueChange = { askDraft = it },
                                    placeholder = if (askState.turns.isEmpty()) {
                                        "Ask about this recording\u2026"
                                    } else {
                                        "Ask a follow-up\u2026"
                                    },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions.Default.copy(imeAction = ImeAction.Send),
                                    keyboardActions = KeyboardActions(onSend = { submitDraft() }),
                                    containerColor = colors.surface,
                                    focusedBorderColor = colors.surface,
                                    unfocusedBorderColor = colors.surface,
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(max = 56.dp)
                                        .semantics {
                                            contentDescription = if (askState.turns.isEmpty()) {
                                                "Ask about this recording"
                                            } else {
                                                "Ask a follow-up"
                                            }
                                        },
                                )
                                Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                                AskDockActionButton(
                                    sendEnabled = askState.phase != TapeAskPhase.Generating &&
                                        askDraft.isNotBlank(),
                                    askGenerating = askState.phase == TapeAskPhase.Generating,
                                    onSubmitAsk = { submitDraft() },
                                    onStopAsk = { controller.stop() },
                                )
                            }
                        }
                    }
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState())
                        // Stable Ask-tab floor (2026-12-30 Pass 1.2): track
                        // the tallest Overview height for the Ask body's
                        // min-height floor.
                        .onSizeChanged {
                            stableBodyHeightPx = maxOf(stableBodyHeightPx, it.height)
                        },
                ) {
                    // No "AI PROCESSING" label (ADR-0066): while processing,
                    // the busy Process button label below carries the state;
                    // the Library card shows the orbiting yellow border.
                    if (note.summary.isNotBlank() && note.summary != note.title) {
                        Spacer(modifier = Modifier.height(sectionGap()))
                        InspectorSummaryBody(note.summary)
                    }
                    // Quiet honest fallback (2026-12-30 Pass 1 handout): the
                    // capture claims audio but the local file is gone — no
                    // pinned player, no fabricated playback.
                    if (audioFile == null && !note.audioDuration.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(sectionGap()))
                        Text(
                            text = "Audio file unavailable",
                            color = colors.textMuted,
                            fontSize = EssenciaTypeSizes.caption,
                        )
                    }
                    if (!editing && !trashed &&
                        inspectorShowsRestorePill(note.aiDiscardedImage, discardedImageFile) &&
                        onRestoreDiscardedImage != null
                    ) {
                        // Subtle inline notice where the image would sit: the
                        // whole pill is the one-tap restore (re-attaches the
                        // preserved blob, clears the discard flag).
                        Spacer(modifier = Modifier.height(sectionGap()))
                        EssenciaPill(
                            label = "Screenshot hidden · Restore image",
                            selected = false,
                            compact = true,
                            onSheet = true,
                            onClick = onRestoreDiscardedImage,
                        )
                    }
                    if (bitmap != null) {
                        Spacer(modifier = Modifier.height(sectionGap()))
                        Image(
                            bitmap = bitmap,
                            contentDescription = "Capture image, tap to view full screen",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(200.dp)
                                .clip(RoundedCornerShape(ADW_CONTROL_RADIUS))
                                .clickable { showImageViewer = true },
                        )
                    }
                    // Meeting highlight markers (ADR-0111 Phase 1, 2026-12-28
                    // on-device handout): one bold "Markers" label over a wrapping
                    // row of time-only pills — the boxed [MM:SS] label rows plus the
                    // body's plain marker lines were redundant mentions of the same
                    // takes. A long take wraps to as many rows as it needs instead
                    // of hiding pills off-screen. Tapping a pill jumps the player to
                    // the timestamp.
                    if (meetingMarkers.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(sectionGap()))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                        ) {
                            Text(
                                text = "Markers",
                                color = colors.textPrimary,
                                fontSize = EssenciaTypeSizes.small,
                                fontWeight = FontWeight.SemiBold,
                            )
                            // Subtle hold hint (2026-12-30 handout): shown
                            // only when a long-press label can actually save.
                            if (onSaveEdit != null && !trashed) {
                                Text(
                                    text = "Hold to label",
                                    color = colors.textMuted,
                                    fontSize = EssenciaTypeSizes.caption,
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                        // Exact sm x sm 1:1 grid (2026-12-30 handout): the 44.dp
                        // interactive minimum is lifted (tightHeight pills are
                        // exactly their visual 32.dp height) so wrapped rows sit
                        // 8.dp apart on both axes.
                        CompositionLocalProvider(
                            LocalMinimumInteractiveComponentSize provides Dp.Unspecified,
                        ) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                                verticalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                            ) {
                                meetingMarkers.forEach { marker ->
                                    val stamp = formatTapeTimestamp(marker.timestampMs)
                                    EssenciaPill(
                                        // Bare marker reads '00:29', labeled
                                        // marker reads '00:29 · Callback'
                                        // (2026-12-30 handout).
                                        label = if (marker.label.isBlank()) {
                                            stamp
                                        } else {
                                            "$stamp · ${marker.label}"
                                        },
                                        selected = activeMarkerStamp == stamp,
                                        compact = true,
                                        onSheet = true,
                                        tightHeight = true,
                                        // Seek-only (ADR-0111): tap highlights
                                        // the pill and requests the player
                                        // seek — never toggles playback.
                                        onClick = {
                                            activeMarkerStamp = stamp
                                            val targetMs = resolveMarkerSeekMs(
                                                markerMs = marker.timestampMs.toULong(),
                                                hasLabel = marker.label.isNotBlank(),
                                                segments = tapeSegments,
                                            ).toLong()
                                            seekNonce++
                                            seekRequest = targetMs to seekNonce
                                        },
                                        onLongClick = if (onSaveEdit != null && !trashed) {
                                            {
                                                labelMarker = marker
                                                labelDraft = marker.label
                                            }
                                        } else {
                                            null
                                        },
                                    )
                                }
                            }
                        }
                    }
                    if (editing) {
                        Spacer(modifier = Modifier.height(sectionGap()))
                        EssenciaTextField(
                            value = titleDraft,
                            onValueChange = { titleDraft = it },
                            placeholder = "Title",
                            label = "Title",
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                        EssenciaTextField(
                            value = bodyDraft,
                            onValueChange = { bodyDraft = it },
                            // Transcript present + body blank: the field adds
                            // notes alongside the transcript, never replaces it.
                            placeholder = if (transcript != null && note.body.isBlank()) {
                                "Add notes"
                            } else {
                                "Body"
                            },
                            label = "Body",
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        // Notes + transcript, not transcript-only (2026-12-23
                        // handout): a voice capture's transcript must never hide
                        // a non-blank saved body — inspectorUserNotes strips the
                        // marker lines and the embedded transcript duplicate, so
                        // both render once. The transcript is a collapsible
                        // section (closed by default, 2026-12-30 handout): one
                        // header row + animated reveal instead of a second static
                        // wall of text under the notes.
                        val userNotes = remember(note.body, transcript, meetingMarkers) {
                            inspectorUserNotes(note.body, transcript, meetingMarkers.isNotEmpty())
                        }
                        if (userNotes.isNotBlank()) {
                            Spacer(modifier = Modifier.height(sectionGap()))
                            Text(
                                text = userNotes,
                                color = colors.textSecondary,
                                fontSize = EssenciaTypeSizes.body,
                                lineHeight = EssenciaTypeSizes.body * 1.45f,
                            )
                        }
                        // Independent sections (Desktop parity): Speakers and
                        // Show transcript each gate on their own condition
                        // (Ask lives in the Option A tab bar, 2026-12-30).
                        if (tapeClusters.isNotEmpty() && tapeSpeakerCore != null) {
                            Spacer(modifier = Modifier.height(sectionGap()))
                            Text(
                                text = "Speakers",
                                color = colors.textPrimary,
                                fontSize = EssenciaTypeSizes.small,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                            CompositionLocalProvider(
                                LocalMinimumInteractiveComponentSize provides Dp.Unspecified,
                            ) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                                    verticalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                                ) {
                                    tapeClusters.forEach { cluster ->
                                        EssenciaPill(
                                            label = cluster.label,
                                            selected = cluster.profileId != null,
                                            onClick = {
                                                speakerMenuCluster = cluster.clusterId
                                                speakerError = null
                                                speakerRenameDraft = cluster.label
                                            },
                                            compact = true,
                                            onSheet = true,
                                            tightHeight = true,
                                        )
                                    }
                                }
                            }
                            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                        }
                        if (transcript != null) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(ADW_CONTROL_RADIUS))
                                    .clickable { transcriptExpanded = !transcriptExpanded }
                                    .padding(vertical = EssenciaSpacing.sm),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = if (transcriptExpanded) "Hide transcript" else "Show transcript",
                                    color = colors.textPrimary,
                                    fontSize = EssenciaTypeSizes.small,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Icon(
                                    painter = EssenciaIcons.painter(UiIcon.ChevronDown),
                                    contentDescription = null,
                                    tint = colors.textMuted,
                                    modifier = Modifier
                                        .size(20.dp)
                                        .graphicsLayer { rotationZ = chevronRotation.value },
                                )
                            }
                            AnimatedVisibility(
                                visible = transcriptExpanded,
                                enter = expandVertically(tween(EssenciaMotion.MORPH_MS, easing = EssenciaMotion.EaseOut)) +
                                    fadeIn(tween(EssenciaMotion.MORPH_MS, easing = EssenciaMotion.EaseOut)),
                                exit = shrinkVertically(tween(EssenciaMotion.MORPH_MS, easing = EssenciaMotion.EaseOut)) +
                                    fadeOut(tween(EssenciaMotion.MORPH_MS, easing = EssenciaMotion.EaseOut)),
                            ) {
                                Column {
                                    val parsedTurns = remember(transcript) {
                                        parseTranscriptTurns(transcript.orEmpty())
                                    }
                                    if (audioFile != null && parsedTurns.isNotEmpty()) {
                                        val activeIdx = if (playbackPlaying || playbackPositionMs > 0) {
                                            activeTranscriptTurnIndex(parsedTurns, playbackPositionMs.toLong())
                                        } else {
                                            null
                                        }
                                        parsedTurns.forEachIndexed { idx, turn ->
                                            val isActive = idx == activeIdx
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .heightIn(min = 48.dp)
                                                    .background(
                                                        if (isActive) colors.surfaceRaised else colors.surface,
                                                    )
                                                    .clickable {
                                                        seekNonce++
                                                        seekRequest = turn.timestampMs to seekNonce
                                                    }
                                                    .padding(
                                                        vertical = EssenciaSpacing.xs,
                                                        horizontal = EssenciaSpacing.xs,
                                                    ),
                                                verticalAlignment = Alignment.Top,
                                            ) {
                                                Box(
                                                    modifier = Modifier
                                                        .width(2.dp)
                                                        .heightIn(min = 24.dp)
                                                        .background(
                                                            if (isActive) {
                                                                colors.essentialYellow
                                                            } else {
                                                                colors.surface
                                                            },
                                                        ),
                                                )
                                                Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                                                Text(
                                                    text = "[${turn.timestampLabel}]",
                                                    color = if (isActive) {
                                                        colors.textPrimary
                                                    } else {
                                                        colors.textMuted
                                                    },
                                                    fontSize = EssenciaTypeSizes.caption,
                                                    fontFamily = FontFamily.Monospace,
                                                    style = TextStyle(fontFeatureSettings = "tnum"),
                                                    maxLines = 1,
                                                    modifier = Modifier.padding(top = 2.dp),
                                                )
                                                Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                                                Column(modifier = Modifier.weight(1f)) {
                                                    if (!turn.speaker.isNullOrBlank()) {
                                                        Text(
                                                            text = turn.speaker,
                                                            color = colors.textPrimary,
                                                            fontSize = EssenciaTypeSizes.small,
                                                            fontWeight = FontWeight.SemiBold,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis,
                                                        )
                                                    }
                                                    if (turn.text.isNotEmpty()) {
                                                        Text(
                                                            text = turn.text,
                                                            color = if (isActive) {
                                                                colors.textPrimary
                                                            } else {
                                                                colors.textSecondary
                                                            },
                                                            fontSize = EssenciaTypeSizes.body,
                                                            lineHeight = EssenciaTypeSizes.body * 1.45f,
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    } else {
                                        Text(
                                            text = transcript.orEmpty(),
                                            color = colors.textSecondary,
                                            fontSize = EssenciaTypeSizes.body,
                                            lineHeight = EssenciaTypeSizes.body * 1.45f,
                                        )
                                    }
                                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                                }
                            }
                            prevSectionHasSmBottomPad = true
                        }
                    }
                    // Extracted links (desktop web-capture parity): mono
                    // `domain — title` over the URL; http(s) rows open.
                    if (note.links.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(sectionGap()))
                        AdwBoxedList {
                            note.links.forEachIndexed { index, link ->
                                if (index > 0) EssenciaDivider()
                                val heading = listOf(link.domain, link.title)
                                    .filter { it.isNotBlank() }
                                    .joinToString(" · ")
                                    .ifBlank { link.url }
                                val openable = link.url.startsWith("http://") ||
                                    link.url.startsWith("https://")
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .then(
                                            if (openable) {
                                                Modifier.clickable {
                                                    try {
                                                        context.startActivity(
                                                            Intent(
                                                                Intent.ACTION_VIEW,
                                                                Uri.parse(link.url),
                                                            ),
                                                        )
                                                    } catch (e: ActivityNotFoundException) {
                                                        // No handler — row stays readable text.
                                                    }
                                                }
                                            } else {
                                                Modifier
                                            },
                                        )
                                        .padding(horizontal = ADW_ROW_PAD_H, vertical = ADW_ROW_PAD_V),
                                ) {
                                    Text(
                                        text = heading,
                                        color = colors.textPrimary,
                                        fontSize = EssenciaTypeSizes.small,
                                        fontFamily = FontFamily.Monospace,
                                        style = TextStyle(fontFeatureSettings = "tnum"),
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (link.url.isNotBlank() && link.url != heading) {
                                        Text(
                                            text = link.url,
                                            color = colors.textSecondary,
                                            fontSize = EssenciaTypeSizes.caption,
                                            fontFamily = FontFamily.Monospace,
                                            style = TextStyle(fontFeatureSettings = "tnum"),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    if (note.tags.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(sectionGap()))
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.xs),
                            verticalArrangement = Arrangement.spacedBy(EssenciaSpacing.xs),
                        ) {
                            note.tags.take(8).forEach { tag ->
                                // Desktop parity: tapping a tag searches it.
                                val chipModifier = if (onTagClick != null) {
                                    Modifier
                                        .semantics { contentDescription = "Search tag $tag" }
                                        .clickable { onTagClick(tag) }
                                } else {
                                    Modifier
                                }
                                EssenciaStatusChip(label = tag, modifier = chipModifier)
                            }
                        }
                    }
                    // Tasks extracted from this capture: tap checkbox to
                    // toggle complete/reopen (live-derived due label, ADR-0069),
                    // tap row to edit due date, delete icon tombstones (ADR-0086).
                    if (tasks.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(sectionGap()))
                        // One snapshot per block: the due labels and overdue
                        // tint all derive from the same instant.
                        val now = remember(note.id, tasks) { LocalDateTime.now() }
                        AdwPreferencesGroup(title = "Tasks") {
                            tasks.forEachIndexed { index, task ->
                                if (index > 0) EssenciaDivider()
                                key(task.id) {
                                    val completed = task.status == "completed"
                                    val overdue = !completed && taskIsOverdue(task, now)
                                    val dueLabel = taskDueLabel(task, now)
                                    val taskTitle = task.title.ifBlank { "(untitled task)" }
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = EssenciaSpacing.xs),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(48.dp)
                                                .clip(CircleShape)
                                                .semantics {
                                                    contentDescription =
                                                        (if (completed) "Reopen task: " else "Complete task: ") +
                                                            taskTitle
                                                }
                                                .clickable { onToggleTask(task) },
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .size(24.dp)
                                                    .clip(RoundedCornerShape(ADW_INNER_RADIUS))
                                                    .background(
                                                        if (completed) colors.highlightFill else colors.surfaceRaised,
                                                    )
                                                    .border(
                                                        1.dp,
                                                        colors.dividerStrong,
                                                        RoundedCornerShape(ADW_INNER_RADIUS),
                                                    ),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                if (completed) {
                                                    Icon(
                                                        painter = EssenciaIcons.painter(UiIcon.Check),
                                                        contentDescription = null,
                                                        tint = colors.highlightInk,
                                                        modifier = Modifier.size(16.dp),
                                                    )
                                                }
                                            }
                                        }
                                        Column(
                                            modifier = Modifier
                                                .weight(1f)
                                                .heightIn(min = 52.dp)
                                                .clip(RoundedCornerShape(ADW_CONTROL_RADIUS))
                                                .then(
                                                    if (onSetTaskDue != null) {
                                                        Modifier
                                                            .semantics {
                                                                contentDescription =
                                                                    "Edit due date for $taskTitle"
                                                            }
                                                            .clickable { dueEditTask = task }
                                                    } else {
                                                        Modifier
                                                    },
                                                )
                                                .padding(
                                                    horizontal = EssenciaSpacing.xs,
                                                    vertical = ADW_ROW_PAD_V,
                                                ),
                                            verticalArrangement = Arrangement.spacedBy(
                                                EssenciaSpacing.xs,
                                                Alignment.CenterVertically,
                                            ),
                                        ) {
                                            Text(
                                                text = taskTitle,
                                                color = if (completed) colors.textMuted else colors.textPrimary,
                                                fontSize = EssenciaTypeSizes.body,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                                textDecoration = if (completed) {
                                                    TextDecoration.LineThrough
                                                } else {
                                                    TextDecoration.None
                                                },
                                            )
                                            if (dueLabel.isNotBlank() || onSetTaskDue != null) {
                                                val dueTint = when {
                                                    overdue -> colors.error
                                                    dueLabel.isNotBlank() -> colors.textSecondary
                                                    else -> colors.textMuted
                                                }
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(
                                                        EssenciaSpacing.xs,
                                                    ),
                                                ) {
                                                    Icon(
                                                        painter = EssenciaIcons.painter(UiIcon.Calendar),
                                                        contentDescription = null,
                                                        tint = dueTint,
                                                        modifier = Modifier.size(13.dp),
                                                    )
                                                    Text(
                                                        text = dueLabel.ifBlank { "Set due date" },
                                                        color = dueTint,
                                                        fontSize = EssenciaTypeSizes.caption,
                                                        fontFamily = if (dueLabel.isNotBlank()) {
                                                            FontFamily.Monospace
                                                        } else {
                                                            FontFamily.Default
                                                        },
                                                        style = if (dueLabel.isNotBlank()) {
                                                            TextStyle(fontFeatureSettings = "tnum")
                                                        } else {
                                                            TextStyle.Default
                                                        },
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                }
                                            }
                                        }
                                        Spacer(modifier = Modifier.width(EssenciaSpacing.xs))
                                        AdwIconButton(
                                            icon = UiIcon.Delete,
                                            contentDescription = "Delete task: $taskTitle",
                                            onClick = { pendingDeleteTask = task },
                                        )
                                    }
                                }
                            }
                        }
                    }
                    if (collections.any { it.kind != "smart" }) {
                        Spacer(modifier = Modifier.height(sectionGap()))
                        // Discoverability label (2026-12-14): the pills toggle
                        // membership directly, but nothing said so — a small
                        // muted label above them, unlike the removed DETAIL /
                        // BODY meta headers (ADR-0020).
                        Text(
                            text = "Add to a collection",
                            color = colors.textPrimary,
                            fontSize = EssenciaTypeSizes.small,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                        // Exact sm x sm 1:1 grid — same lift as the Markers grid.
                        CompositionLocalProvider(
                            LocalMinimumInteractiveComponentSize provides Dp.Unspecified,
                        ) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                                verticalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                            ) {
                                // Manual memberships only: smart membership is
                                // derived from rules (desktop-side) and is not
                                // stored in collectionIds, so a chip here would
                                // mislabel membership (ADR-0079).
                                collections.filter { it.kind != "smart" }.forEach { collection ->
                                    val member = note.collectionIds.contains(collection.id)
                                    EssenciaPill(
                                        label = collection.name,
                                        selected = member,
                                        compact = true,
                                        onSheet = true,
                                        tightHeight = true,
                                        onClick = {
                                            onToggleCollection(collection, member)
                                        },
                                    )
                                }
                            }
                        }
                    }
                    // Smart collections (ADR-0086): read-only rows with the
                    // rule and live workspace count; the capture's name is
                    // SemiBold when derived membership includes it. Counts
                    // and membership come from core `derive` over the whole
                    // workspace (inspectorContext), never a loaded page.
                    if (smartCollections.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(sectionGap()))
                        AdwBoxedList {
                            smartCollections.forEachIndexed { index, collection ->
                                if (index > 0) EssenciaDivider()
                                val member = smartMembershipIds.contains(collection.id)
                                val count = smartCounts[collection.id] ?: 0
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .padding(horizontal = ADW_ROW_PAD_H),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = collection.name,
                                        color = colors.textPrimary,
                                        fontSize = EssenciaTypeSizes.body,
                                        fontWeight = if (member) {
                                            FontWeight.SemiBold
                                        } else {
                                            FontWeight.Normal
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        text = "${collection.rule?.takeIf { it.isNotBlank() } ?: "auto"} · $count live",
                                        color = colors.textSecondary,
                                        fontSize = EssenciaTypeSizes.caption,
                                        fontFamily = FontFamily.Monospace,
                                        style = TextStyle(fontFeatureSettings = "tnum"),
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(sectionGap()))
                    // Root button-pair rule (2026-12-14): spacedBy(md)
                    // between equal-weight modal pairs.
                    if (editing) {
                        // Equal-weight pair (2026-12-14): Cancel/Save each take
                        // half the sheet width across the md button-pair gap.
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(
                                EssenciaSpacing.md,
                            ),
                        ) {
                            // Desktop editor actions: routine saves are
                            // monochrome Primary, never a second Execute.
                            AdwButton(
                                label = "Cancel",
                                modifier = Modifier.weight(1f),
                                variant = EssenciaButtonVariant.Secondary,
                                onClick = {
                                    editing = false
                                    titleDraft = note.title
                                    bodyDraft = note.body
                                },
                            )
                            AdwButton(
                                label = "Save",
                                modifier = Modifier.weight(1f),
                                variant = EssenciaButtonVariant.Primary,
                                onClick = {
                                    onSaveEdit?.invoke(titleDraft.trim(), bodyDraft)
                                    editing = false
                                },
                            )
                        }
                    } else if (trashed) {
                        // Trash-tailored actions: restore, or delete
                        // permanently behind the confirm sheet below.
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
                        ) {
                            if (onRestore != null) {
                                AdwButton(
                                    modifier = Modifier.weight(1f),
                                    label = "Restore",
                                    variant = EssenciaButtonVariant.Primary,
                                    enabled = !processing,
                                    onClick = onRestore,
                                )
                            }
                            if (onDeleteForever != null) {
                                AdwButton(
                                    modifier = Modifier.weight(1f),
                                    label = "Delete permanently",
                                    variant = EssenciaButtonVariant.Destructive,
                                    enabled = !processing,
                                    onClick = { showDeleteForeverConfirm = true },
                                )
                            }
                        }
                    } else {
                        CaptureInspectorActionBar(
                            mode = processMode,
                            processing = processing,
                            queued = queued,
                            processEnabled = processEnabled,
                            processingStage = processingStage,
                            onProcess = onProcess,
                            onOpenProcessOptions = {
                                selectedEngine = initialProcessEngineSelection(engineAvailability)
                                retranscribeAudio = false
                                selectedTapeKind = engineAvailability.defaultTapeKind
                                showProcessOptions = true
                            },
                            stopProcessing = stopProcessing,
                            onShare = { showShare = true },
                            onEdit = if (onSaveEdit != null) {
                                { editing = true }
                            } else {
                                null
                            },
                            onTrash = onTrash,
                        )
                    }
                }
            }
        }
        if (showDeleteForeverConfirm) {
            EssenciaModalSheet(onDismiss = { showDeleteForeverConfirm = false }) {
                Text(
                    "Delete permanently?",
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.body,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                Text(
                    "\"${note.title.ifBlank { "(untitled)" }}\" will be " +
                        "permanently deleted on this phone and every " +
                        "paired device. This cannot be undone.",
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.small,
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
                ) {
                    AdwButton(
                        modifier = Modifier.weight(1f),
                        label = "Cancel",
                        variant = EssenciaButtonVariant.Ghost,
                        onClick = { showDeleteForeverConfirm = false },
                    )
                    AdwButton(
                        modifier = Modifier.weight(1f),
                        label = "Delete permanently",
                        variant = EssenciaButtonVariant.Destructive,
                        onClick = {
                            showDeleteForeverConfirm = false
                            onDeleteForever?.invoke()
                        },
                    )
                }
            }
        }
        pendingDeleteTask?.let { target ->
            EssenciaModalSheet(onDismiss = { pendingDeleteTask = null }) {
                Text(
                    "Delete task?",
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.body,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                Text(
                    "Remove \"${target.title.ifBlank { "(untitled)" }}\" from " +
                        "this phone and every paired device? You cannot " +
                        "undo this action.",
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.small,
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
                ) {
                    AdwButton(
                        modifier = Modifier.weight(1f),
                        label = "Cancel",
                        variant = EssenciaButtonVariant.Ghost,
                        onClick = { pendingDeleteTask = null },
                    )
                    AdwButton(
                        modifier = Modifier.weight(1f),
                        label = "Delete",
                        variant = EssenciaButtonVariant.Destructive,
                        onClick = {
                            pendingDeleteTask = null
                            onDeleteTask(target)
                        },
                    )
                }
            }
        }
        if (showProcessOptions && !editing && !trashed && !processing && !queued) {
            val actionLabel = if (processMode == InspectorProcessMode.Reprocess) {
                "Reprocess"
            } else {
                "Process"
            }
            val actionVariant = if (processMode == InspectorProcessMode.Reprocess) {
                EssenciaButtonVariant.Primary
            } else {
                EssenciaButtonVariant.Execute
            }
            EssenciaModalSheet(onDismiss = { showProcessOptions = false }) {
                Text(
                    text = "Processing options",
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.body,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                Text(
                    text = "Applies to this run only.",
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.small,
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                EssenciaSectionLabel("ENGINE")
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                AdwBoxedList {
                    InferenceEngine.entries.forEachIndexed { index, engine ->
                        if (index > 0) {
                            EssenciaDivider()
                        }
                        val ready = engineAvailability.isReady(engine)
                        AdwActionRow(
                            title = inspectorEngineDisplayLabel(engine),
                            subtitle = engineAvailability.summary(engine),
                            enabled = ready,
                            onClick = { selectedEngine = engine },
                            trailing = if (ready && selectedEngine == engine) {
                                {
                                    Icon(
                                        painter = EssenciaIcons.painter(UiIcon.Check),
                                        contentDescription = "Selected",
                                        tint = colors.textPrimary,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            } else {
                                null
                            },
                        )
                    }
                }
                if (showRetranscribeToggle) {
                    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                    AdwBoxedList {
                        AdwActionRow(
                            title = "Re-transcribe audio",
                            subtitle = "Run speech and speaker detection again.",
                            onClick = { retranscribeAudio = !retranscribeAudio },
                            trailing = {
                                EssenciaSwitch(
                                    checked = retranscribeAudio,
                                    onCheckedChange = { retranscribeAudio = it },
                                    contentDescription = "Re-transcribe audio",
                                )
                            },
                        )
                    }
                }
                if (isTape) {
                    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                    EssenciaSectionLabel("TAPE TYPE")
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    CompositionLocalProvider(
                        LocalMinimumInteractiveComponentSize provides Dp.Unspecified,
                    ) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                            verticalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                        ) {
                            TapeKindPreference.entries.forEach { option ->
                                EssenciaPill(
                                    label = option.label,
                                    selected = option == selectedTapeKind,
                                    onClick = { selectedTapeKind = option },
                                    compact = true,
                                    onSheet = true,
                                    tightHeight = true,
                                )
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
                ) {
                    AdwButton(
                        label = "Cancel",
                        modifier = Modifier.weight(1f),
                        variant = EssenciaButtonVariant.Secondary,
                        onClick = { showProcessOptions = false },
                    )
                    AdwButton(
                        label = actionLabel,
                        modifier = Modifier.weight(1f),
                        variant = actionVariant,
                        enabled = processEnabled && engineAvailability.isReady(selectedEngine),
                        onClick = {
                            val override = buildInspectorProcessOverride(
                                selectedEngine = selectedEngine,
                                activeEngine = engineAvailability.activeEngine,
                                retranscribeAudio = retranscribeAudio,
                                showRetranscribeToggle = showRetranscribeToggle,
                                isTape = isTape,
                                selectedTapeKind = selectedTapeKind,
                                defaultTapeKind = engineAvailability.defaultTapeKind,
                            )
                            showProcessOptions = false
                            onProcessWithOverride?.invoke(override) ?: onProcess()
                        },
                    )
                }
            }
        }
        if (showShare) {
            CaptureShareSheet(
                note = note.copy(transcript = liveTranscript),
                tasks = tasks,
                imageFile = imageFile,
                markdown = { shareMarkdown?.invoke() },
                onDismiss = { showShare = false },
                tapeSegments = tapeSegments,
            )
        }
        val dueTarget = dueEditTask
        if (dueTarget != null) {
            TaskDueSheet(
                task = dueTarget,
                onDismiss = { dueEditTask = null },
                onSave = { date, time ->
                    onSetTaskDue?.invoke(dueTarget, date, time)
                    dueEditTask = null
                },
                onClear = {
                    onClearTaskDue?.invoke(dueTarget)
                    dueEditTask = null
                },
            )
        }
        speakerCluster?.let { cluster ->
            EssenciaModalSheet(
                onDismiss = {
                    if (!speakerBusy) speakerMenuCluster = null
                },
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    // Trimmed sheet (2026-12-30 Pass 1.2): the field's own
                    // label carries the context — no duplicate cluster
                    // title or subtitle above it.
                    EssenciaTextField(
                        value = speakerRenameDraft,
                        onValueChange = { speakerRenameDraft = it },
                        placeholder = "Speaker name",
                        label = "Name for this speaker",
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                    ) {
                        AdwButton(
                            modifier = Modifier.weight(1f),
                            label = "Save name",
                            variant = EssenciaButtonVariant.Primary,
                            enabled = !speakerBusy,
                            onClick = { renameTapeSpeaker(speakerRenameDraft) },
                        )
                        AdwButton(
                            modifier = Modifier.weight(1f),
                            label = "Save voice",
                            variant = EssenciaButtonVariant.Secondary,
                            enabled = !speakerBusy &&
                                tapeSpeakerDiarizer != null &&
                                speakerEmbeddingModelFile?.isFile == true &&
                                audioFile != null,
                            onClick = { rememberTapeVoice() },
                        )
                    }
                    if (speakerBusy) {
                        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                        Text(
                            text = "Working…",
                            color = colors.textSecondary,
                            fontSize = EssenciaTypeSizes.small,
                        )
                    }
                    val otherClusters = tapeClusters.filter { it.clusterId != cluster.clusterId }
                    if (otherClusters.size >= 1) {
                        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                        Text(
                            text = "Merge with another speaker",
                            color = colors.textPrimary,
                            fontSize = EssenciaTypeSizes.small,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                        CompositionLocalProvider(
                            LocalMinimumInteractiveComponentSize provides Dp.Unspecified,
                        ) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                                verticalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                            ) {
                                otherClusters.forEach { other ->
                                    EssenciaPill(
                                        label = other.label,
                                        selected = false,
                                        onClick = { mergeTapeSpeaker(other.clusterId) },
                                        enabled = !speakerBusy,
                                        compact = true,
                                        onSheet = true,
                                        tightHeight = true,
                                    )
                                }
                            }
                        }
                    }
                    speakerError?.let { errorText ->
                        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                        Text(
                            text = errorText,
                            color = colors.error,
                            fontSize = EssenciaTypeSizes.small,
                        )
                    }
                }
            }
        }
        // Long-press marker labeling (2026-12-30 Pass 1 handout): the
        // stamp line is shown verbatim and Save rewrites only that
        // marker's text through updateMarkerLabelInBody — the raw
        // [MM:SS] token and every other body line stay untouched
        // (ADR-0111 invariant 1).
        labelMarker?.let { marker ->
            EssenciaModalSheet(onDismiss = { labelMarker = null }) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "Label marker",
                        color = colors.textPrimary,
                        fontSize = EssenciaTypeSizes.md,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                    Text(
                        text = "[${formatTapeTimestamp(marker.timestampMs)}]",
                        color = colors.textSecondary,
                        fontSize = EssenciaTypeSizes.caption,
                        fontFamily = FontFamily.Monospace,
                        style = TextStyle(fontFeatureSettings = "tnum"),
                    )
                    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                    EssenciaTextField(
                        value = labelDraft,
                        onValueChange = { labelDraft = it },
                        placeholder = "Bookmark label (leave blank to clear)",
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                    ) {
                        AdwButton(
                            modifier = Modifier.weight(1f),
                            label = "Cancel",
                            variant = EssenciaButtonVariant.Ghost,
                            onClick = { labelMarker = null },
                        )
                        AdwButton(
                            modifier = Modifier.weight(1f),
                            label = "Save",
                            variant = EssenciaButtonVariant.Primary,
                            onClick = {
                                val updatedBody = updateMarkerLabelInBody(
                                    note.body,
                                    marker.timestampMs.toULong(),
                                    labelDraft,
                                )
                                onSaveEdit?.invoke(note.title, updatedBody)
                                labelMarker = null
                            },
                        )
                    }
                }
            }
        }
        if (showImageViewer) {
            CaptureImageViewer(imageFile) { showImageViewer = false }
        }
    }
}

/** One diarized speaker on a tape (ADR-0112 Slice 3 inspector chips). */
private data class TapeSpeakerCluster(
    val clusterId: UInt,
    val label: String,
    val profileId: String?,
)

@Composable
internal fun CaptureInspectorActionBar(
    mode: InspectorProcessMode,
    processing: Boolean,
    queued: Boolean,
    processEnabled: Boolean,
    processingStage: ProcessingStage?,
    onProcess: () -> Unit,
    onOpenProcessOptions: () -> Unit,
    stopProcessing: (() -> Unit)?,
    onShare: () -> Unit,
    onEdit: (() -> Unit)?,
    onTrash: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    if (processing || queued) {
        val display = inspectorProcessingDisplay(
            processing = processing,
            queued = queued,
            stage = processingStage,
        )
        EssenciaProcessingCard(
            label = display.label,
            counter = display.counter,
            progress = display.progress,
            active = processing,
            onStop = stopProcessing,
            modifier = modifier,
        )
        return
    }
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.xs),
    ) {
        AdwSplitButton(
            label = if (mode == InspectorProcessMode.Reprocess) "Reprocess" else "Process",
            onClick = onProcess,
            onOptionsClick = onOpenProcessOptions,
            optionsContentDescription = "Processing options",
            variant = inspectorProcessVariant(mode),
            enabled = processEnabled,
            modifier = Modifier.weight(1f),
        )
        if (onEdit != null) {
            AdwIconButton(
                icon = UiIcon.Edit,
                contentDescription = "Edit capture",
                size = 48.dp,
                enabled = !processing,
                onClick = onEdit,
            )
        }
        AdwIconButton(
            icon = UiIcon.ShareUpload,
            contentDescription = "Share capture",
            size = 48.dp,
            enabled = !processing,
            onClick = onShare,
        )
        if (onTrash != null) {
            AdwIconButton(
                icon = UiIcon.Delete,
                contentDescription = "Move to Trash",
                size = 48.dp,
                enabled = !processing,
                onClick = onTrash,
            )
        }
    }
}

/** Option A inspector body tabs (2026-12-30 Pass 1 handout): Overview
 *  is the default and the fallback whenever the tab bar is hidden
 *  (editing, trashed, or not a spoken tape). */
private enum class InspectorTab {
    Overview,
    Ask,
}

/** IME-aware empty-state leaf (2026-12-30 Pass 1.2 Ask Vault parity):
 *  reads the ime inset open/closed boolean in a derived leaf scope (never
 *  per-frame inset ticks) and drops the mascot while the keyboard is up,
 *  so the example pills / install CTA stay visible without scrolling. */
@Composable
private fun TapeAskImeAwareEmptyState(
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

