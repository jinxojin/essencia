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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.essencia.mobile.components.ADW_CONTROL_RADIUS
import dev.essencia.mobile.components.ADW_INNER_RADIUS
import dev.essencia.mobile.components.ADW_ROW_PAD_H
import dev.essencia.mobile.components.ADW_ROW_PAD_V
import dev.essencia.mobile.components.AdwBoxedList
import dev.essencia.mobile.components.AdwButton
import dev.essencia.mobile.components.AdwIconButton
import dev.essencia.mobile.components.AdwPreferencesGroup
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.EssenciaModalSheet
import dev.essencia.mobile.components.EssenciaMotion
import dev.essencia.mobile.components.EssenciaPill
import dev.essencia.mobile.components.EssenciaStatusChip
import dev.essencia.mobile.components.EssenciaTextField
import dev.essencia.mobile.capture.MeetingMarker
import dev.essencia.mobile.capture.TapeSpeakerDiarizer
import dev.essencia.mobile.capture.bodyWithoutMarkerLines
import dev.essencia.mobile.capture.encodeEmbeddingBytes
import dev.essencia.mobile.capture.formatMeetingTimestamp
import dev.essencia.mobile.capture.parseTimestampMarkers
import dev.essencia.mobile.home.ProcessingStage
import dev.essencia.mobile.home.taskDueLabel
import dev.essencia.mobile.home.taskIsOverdue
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
 * collection pills, derived smart-collection rows, the Process
 * Execute (when needed), and Share/Edit/Trash as three regular
 * side-by-side buttons. Inline title/body editing mirrors
 * desktop `StartEditCapture` (Save = Primary, Cancel = Ghost;
 * blank title keeps the stored one via `set_capture_text`). No
 * section headers for the meta/body blocks, no HLC id line, and
 * no standing AI-status chip (ADR-0020). Process is the sheet's
 * single Execute (AI-proceed), shown only while needed (see
 * [inspectorNeedsProcess]). Voice memos with a locally playable
 * file get the inline player (see [VoiceMemoPlayer]). Auto-hidden
 * screenshots show the "Screenshot hidden · Restore image" pill
 * (non-destructive discard, 2026-12-18). Opened from
 * Library, Search, and For You rows.
 */

/**
 * Process-button visibility (ADR-0020): needed while this capture is
 * processing (busy label) or has not completed yet (`idle` — never
 * run, e.g. manual mode; `fallback` — deterministic-only result a
 * retry with an installed engine can upgrade). A `completed` capture
 * needs nothing, so the button is hidden rather than decorative.
 */
internal fun inspectorNeedsProcess(aiStatus: String, processing: Boolean): Boolean =
    processing || !aiStatus.equals("completed", ignoreCase = true)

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
internal fun inspectorDisplayMarkers(body: String): List<MeetingMarker> =
    parseTimestampMarkers(body).distinctBy { formatMeetingTimestamp(it.timestampMs) }

/**
 * Stage line for the inspector (ADR-0111 Phase 1, Tape Mode slice 1
 * classify stage): the stage label and window counter rendered while a
 * long classify/map/reduce run is in flight. Counts and stage labels
 * only — never transcript content. A missing counter (total 0) degrades
 * to the bare label.
 */
internal fun inspectorStageLine(stage: ProcessingStage): String {
    val base = when (stage.stage) {
        "transcribe" -> "Transcribing"
        "diarize" -> "Separating speakers…"
        "classify" -> "Classifying"
        "map" -> "Summarizing sections"
        "reduce" -> "Assembling summary"
        else -> stage.stage.replaceFirstChar { it.uppercase() }
    }
    return if (stage.total > 0) "$base ${stage.completed}/${stage.total}" else base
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
    // while this capture runs; null between runs hides the row.
    processingStage: ProcessingStage? = null,
    // Non-destructive auto-discard (2026-12-18): the preserved blob
    // of an AI-hidden screenshot (null = nothing hidden/available)
    // and the one-tap restore action (null disables the pill, e.g.
    // the trash-mode inspector).
    discardedImageFile: File? = null,
    onRestoreDiscardedImage: (() -> Unit)? = null,
    onProcess: () -> Unit,
    // Inspector Stop (2026-12-27): while this capture is queued or
    // actively processing, the sheet's one Execute turns into
    // "Stop processing" (same slot, same footprint — no layout jump);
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
    // rename/remember/merge writes, the cluster extractor for
    // "Remember this voice", and the embedding model file. Null
    // core hides the strip entirely (non-tape captures).
    tapeSpeakerCore: CoreHandle? = null,
    tapeSpeakerDiarizer: TapeSpeakerDiarizer? = null,
    tapeEmbeddingModelFile: File? = null,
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
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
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
    // Linked task whose due-date/time editor sheet is open (null = closed).
    var dueEditTask by remember(note.id) { mutableStateOf<TaskFfi?>(null) }
    // Meeting marker seek (ADR-0111 Phase 1): tapping a `[MM:SS]` row
    // seeks the voice player; the nonce changes on every tap so a
    // re-tap of the same marker re-seeks.
    var seekRequest by remember(note.id) { mutableStateOf<Pair<Long, Int>?>(null) }
    var seekNonce by remember(note.id) { mutableIntStateOf(0) }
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
    var askExpanded by remember(note.id) { mutableStateOf(false) }
    var askDraft by remember(note.id) { mutableStateOf("") }
    val askChevronRotation = animateFloatAsState(
        targetValue = if (askExpanded) 180f else 0f,
        animationSpec = tween(EssenciaMotion.MORPH_MS, easing = EssenciaMotion.EaseOut),
    )
    // Tape speaker strip (ADR-0112 Slice 3): segments load per note from
    // the database; every rename/remember/merge write bumps [tapeTick] so
    // the strip re-reads immediately — no stale labels after an action.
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

    LaunchedEffect(tapeSpeakerCore, note.id, tapeTick) {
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
        val modelFile = tapeEmbeddingModelFile ?: return
        val audio = audioFile ?: return
        val cluster = speakerCluster ?: return
        val targetName = speakerRenameDraft.trim().ifBlank { cluster.label }
        speakerBusy = true
        speakerError = null
        tapeScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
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
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
        ) {
            // No "AI PROCESSING" label (ADR-0066): while processing,
            // the busy Process button label below carries the state;
            // the Library card shows the orbiting yellow border.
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
            if (note.summary.isNotBlank() && note.summary != note.title) {
                Spacer(modifier = Modifier.height(sectionGap()))
                InspectorSummaryBody(note.summary)
            }
            // Any capture with locally playable audio shows the player
            // (ADR-0052): screenshot+voice combos are kind "screenshot"
            // with attached audio — gating on kind=="voice" hid their
            // player entirely.
            if (audioFile != null) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                VoiceMemoPlayer(
                    file = audioFile,
                    fallbackDurationLabel = note.audioDuration,
                    seekRequest = seekRequest,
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
                Text(
                    text = "Markers",
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.small,
                    fontWeight = FontWeight.SemiBold,
                )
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
                            val stamp = formatMeetingTimestamp(marker.timestampMs)
                            EssenciaPill(
                                label = stamp,
                                selected = false,
                                compact = true,
                                onSheet = true,
                                tightHeight = true,
                                onClick = {
                                    val targetMs = resolveMarkerSeekMs(
                                        markerMs = marker.timestampMs.toULong(),
                                        hasLabel = marker.label.isNotBlank(),
                                        segments = tapeSegments,
                                    ).toLong()
                                    seekNonce++
                                    seekRequest = targetMs to seekNonce
                                },
                            )
                        }
                    }
                }
            }
            val transcript = liveTranscript?.takeIf { it.isNotBlank() }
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
                // Independent sections (Desktop parity): Speakers, Ask this
                // tape, and Show transcript each gate on their own condition.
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
                } else {
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                }
                // Inline "Ask this tape" (ADR-0113 Slice 2): shown on
                // Tape captures with spoken content, collapsed by default
                // between Speakers and Show transcript.
                val showAskThisTape = isTapeCapture(note.kind, note.tags) &&
                    (tapeSegments.isNotEmpty() || !transcript.isNullOrBlank())
                if (showAskThisTape && tapeAskController != null) {
                    val askState by tapeAskController.state.collectAsState()
                    val citationChips = remember(askState.citedTimestampsMs, tapeSegments) {
                        resolveTapeCitationChips(askState.citedTimestampsMs, tapeSegments)
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(ADW_CONTROL_RADIUS))
                            .clickable { askExpanded = !askExpanded }
                            .padding(vertical = EssenciaSpacing.sm),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Ask this tape",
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
                                .graphicsLayer { rotationZ = askChevronRotation.value },
                        )
                    }
                    AnimatedVisibility(
                        visible = askExpanded,
                        enter = expandVertically(tween(EssenciaMotion.MORPH_MS, easing = EssenciaMotion.EaseOut)) +
                            fadeIn(tween(EssenciaMotion.MORPH_MS, easing = EssenciaMotion.EaseOut)),
                        exit = shrinkVertically(tween(EssenciaMotion.MORPH_MS, easing = EssenciaMotion.EaseOut)) +
                            fadeOut(tween(EssenciaMotion.MORPH_MS, easing = EssenciaMotion.EaseOut)),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = EssenciaSpacing.sm),
                            verticalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                        ) {
                            if (tapeAskBackend?.hasModel != true) {
                                Text(
                                    text = "Install a local text model in Settings → Local Models to ask about this tape.",
                                    color = colors.textMuted,
                                    fontSize = EssenciaTypeSizes.small,
                                )
                            } else {
                                EssenciaTextField(
                                    value = askDraft,
                                    onValueChange = { askDraft = it },
                                    placeholder = "Ask about this tape…",
                                    singleLine = true,
                                )
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    if (askState.phase == TapeAskPhase.Generating) {
                                        AdwButton(
                                            label = "Stop",
                                            variant = EssenciaButtonVariant.Secondary,
                                            onClick = { tapeAskController.stop() },
                                        )
                                    } else {
                                        AdwButton(
                                            label = "Ask",
                                            variant = EssenciaButtonVariant.Primary,
                                            enabled = askDraft.isNotBlank(),
                                            onClick = {
                                                val q = askDraft
                                                askDraft = ""
                                                tapeAskController.ask(q)
                                            },
                                        )
                                    }
                                    if (askState.turns.isNotEmpty() || askState.answer.isNotBlank() || askState.error != null) {
                                        AdwButton(
                                            label = "Clear",
                                            variant = EssenciaButtonVariant.Ghost,
                                            onClick = {
                                                askDraft = ""
                                                tapeAskController.reset()
                                            },
                                        )
                                    }
                                }
                                if (askState.waitingForProcessing) {
                                    Text(
                                        text = "Waiting for capture processing…",
                                        color = colors.textMuted,
                                        fontSize = EssenciaTypeSizes.small,
                                    )
                                }
                                if (askState.answer.isNotBlank()) {
                                    Text(
                                        text = askState.answer,
                                        color = colors.textPrimary,
                                        fontSize = EssenciaTypeSizes.small,
                                    )
                                }
                                if (citationChips.isNotEmpty()) {
                                    CompositionLocalProvider(
                                        LocalMinimumInteractiveComponentSize provides Dp.Unspecified,
                                    ) {
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                                            verticalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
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
                                }
                                askState.error?.let { err ->
                                    Text(
                                        text = err,
                                        color = colors.error,
                                        fontSize = EssenciaTypeSizes.small,
                                    )
                                }
                            }
                        }
                    }
                }
                prevSectionHasSmBottomPad = false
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
                            Text(
                                text = transcript.orEmpty(),
                                color = colors.textSecondary,
                                fontSize = EssenciaTypeSizes.body,
                                lineHeight = EssenciaTypeSizes.body * 1.45f,
                            )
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
            // Process (the sheet's single Execute) spans the full
            // sheet width on its own row above Share/Edit/Trash
            // (full-width per maintainer request, 2026-12-14):
            // folding the Execute into that row would overflow it
            // at phone widths. Shown only while processing is
            // needed — hidden while editing, for trashed captures,
            // and once processing has completed. While this capture
            // is queued or processing the same Execute slot becomes
            // "Stop processing" (2026-12-27): identical footprint, so
            // Stop and the revealed Process/actions never shift the
            // sheet layout.
            if (!editing && !trashed &&
                inspectorNeedsProcess(note.aiStatus, processing || queued)
            ) {
                // Live stage row (ADR-0111 Phase 1): stage label + window
                // counter while this capture runs; hidden between runs.
                val stage = processingStage
                if (processing && stage != null) {
                    Text(
                        text = inspectorStageLine(stage),
                        color = colors.textSecondary,
                        fontSize = EssenciaTypeSizes.caption,
                        fontFamily = FontFamily.Monospace,
                        style = TextStyle(fontFeatureSettings = "tnum"),
                    )
                    Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                }
                val stop = stopProcessing
                AdwButton(
                    label = when {
                        stop != null && (processing || queued) -> "Stop processing"
                        processing -> "Processing…"
                        else -> "Process"
                    },
                    modifier = Modifier.fillMaxWidth(),
                    variant = EssenciaButtonVariant.Execute,
                    enabled = (stop != null && (processing || queued)) ||
                        (processEnabled && !processing),
                    onClick = if (stop != null && (processing || queued)) {
                        { stop() }
                    } else {
                        onProcess
                    },
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            }
            // Root button-pair rule (2026-12-14): spacedBy(md)
            // between whichever conditional actions render.
            if (editing) {
                // Equal-weight pair (2026-12-14), same footprint as
                // the Share/Edit/Trash row: Cancel/Save each take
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
                // Share / Edit / Trash side-by-side as regular
                // buttons (2026-12-14, maintainer request — replaces
                // the first cut's bespoke segmented component): three
                // equal-weight Secondary AdwButtons (enclosed
                // raised pills) separated by the root button-pair
                // gap (md). Edit/Trash appear only when their
                // callbacks exist; Share is hidden while editing
                // (this branch) and for trashed captures (above).
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(
                        EssenciaSpacing.md,
                    ),
                ) {
                    AdwButton(
                        label = "Share",
                        modifier = Modifier.weight(1f),
                        variant = EssenciaButtonVariant.Secondary,
                        enabled = !processing,
                        onClick = { showShare = true },
                    )
                    if (onSaveEdit != null) {
                        AdwButton(
                            label = "Edit",
                            modifier = Modifier.weight(1f),
                            variant = EssenciaButtonVariant.Secondary,
                            enabled = !processing,
                            onClick = { editing = true },
                        )
                    }
                    if (onTrash != null) {
                        AdwButton(
                            label = "Trash",
                            modifier = Modifier.weight(1f),
                            variant = EssenciaButtonVariant.Secondary,
                            enabled = !processing,
                            onClick = onTrash,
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
        if (showShare) {
            CaptureShareSheet(
                note = note.copy(transcript = liveTranscript),
                tasks = tasks,
                imageFile = imageFile,
                markdown = { shareMarkdown?.invoke() },
                onDismiss = { showShare = false },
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
                    Text(
                        text = cluster.label,
                        color = colors.textPrimary,
                        fontSize = EssenciaTypeSizes.md,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                    Text(
                        text = "Speaker actions for this tape.",
                        color = colors.textSecondary,
                        fontSize = EssenciaTypeSizes.small,
                    )
                    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                    EssenciaTextField(
                        value = speakerRenameDraft,
                        onValueChange = { speakerRenameDraft = it },
                        placeholder = "Speaker name",
                        label = "Name for this tape",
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
                            label = "Remember this voice",
                            variant = EssenciaButtonVariant.Secondary,
                            enabled = !speakerBusy &&
                                tapeSpeakerDiarizer != null &&
                                tapeEmbeddingModelFile?.isFile == true &&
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
                            color = colors.accentText,
                            fontSize = EssenciaTypeSizes.small,
                        )
                    }
                    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                    AdwButton(
                        modifier = Modifier.fillMaxWidth(),
                        label = "Close",
                        variant = EssenciaButtonVariant.Ghost,
                        enabled = !speakerBusy,
                        onClick = { speakerMenuCluster = null },
                    )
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

