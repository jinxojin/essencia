package dev.essencia.mobile.library

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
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
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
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
import dev.essencia.mobile.components.EssenciaPill
import dev.essencia.mobile.components.EssenciaStatusChip
import dev.essencia.mobile.components.EssenciaTextField
import dev.essencia.mobile.capture.bodyWithoutMarkerLines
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
import uniffi.essencia_core.TaskFfi
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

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
 * Stage line for the inspector (ADR-0111 Phase 1, Tape Mode slice 1
 * classify stage): the stage label and window counter rendered while a
 * long classify/map/reduce run is in flight. Counts and stage labels
 * only — never transcript content. A missing counter (total 0) degrades
 * to the bare label.
 */
internal fun inspectorStageLine(stage: ProcessingStage): String {
    val base = when (stage.stage) {
        "transcribe" -> "Transcribing"
        "classify" -> "Classifying"
        "map" -> "Summarizing sections"
        "reduce" -> "Assembling summary"
        else -> stage.stage.replaceFirstChar { it.uppercase() }
    }
    return if (stage.total > 0) "$base ${stage.completed}/${stage.total}" else base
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
    // Marker rows only for meeting captures whose body carries parsed
    // `[MM:SS] label` lines (the invariant marker block, §5 ADR-0111).
    // Keys cover every input of inspectorShowsMarkers — tags, body, and
    // the audio presence — so a body/tags/audio change never leaves a
    // stale marker list behind.
    val meetingMarkers = remember(note.id, note.body, note.tags, audioFile) {
        if (inspectorShowsMarkers(note.tags, note.body, audioFile != null)) {
            parseTimestampMarkers(note.body)
        } else {
            emptyList()
        }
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
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                EssenciaPill(
                    label = "Screenshot hidden · Restore image",
                    selected = false,
                    compact = true,
                    onSheet = true,
                    onClick = onRestoreDiscardedImage,
                )
            }
            if (bitmap != null) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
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
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                Text(
                    text = note.summary,
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.body,
                )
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
            // on-device handout): one bold "Markers" label over a
            // horizontally scrolling row of time-only pills — the boxed
            // [MM:SS] label rows plus the body's plain marker lines were
            // redundant mentions of the same takes. Tapping a pill jumps
            // the player to the timestamp.
            if (meetingMarkers.isNotEmpty()) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                Text(
                    text = "Markers",
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.small,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                ) {
                    meetingMarkers.forEach { marker ->
                        val stamp = formatMeetingTimestamp(marker.timestampMs)
                        EssenciaPill(
                            label = stamp,
                            selected = false,
                            compact = true,
                            onSheet = true,
                            onClick = {
                                seekNonce++
                                seekRequest = marker.timestampMs to seekNonce
                            },
                        )
                    }
                }
            }
            val transcript = note.transcript?.takeIf { it.isNotBlank() }
            // Notes + transcript, not transcript-only (2026-12-23
            // handout): a voice capture's transcript must never hide a
            // non-blank saved body — the edit path writes note.body, so
            // hiding it made saved notes look lost.
            val notesPlusTranscript = note.body.isNotBlank() &&
                transcript != null &&
                note.body.trim() != transcript.trim()
            if (editing) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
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
            } else if (note.body.isNotBlank() || !transcript.isNullOrBlank()) {
                // Tight against the voice player (2026-12-18 live pass):
                // the player's own 48dp row already carries the breathing
                // room, so the body sits at 0dp after it.
                Spacer(
                    modifier = Modifier.height(
                        if (audioFile != null) 0.dp else EssenciaSpacing.sm,
                    ),
                )
                // Body marker lines stripped when the pill row shows
                // them (display-level dedup; saved data keeps the
                // invariant block — ADR-0111 invariant 1).
                val bodyForRender = if (meetingMarkers.isNotEmpty()) {
                    bodyWithoutMarkerLines(note.body)
                } else {
                    note.body
                }
                if (notesPlusTranscript) {
                    // A marker-only body strips to nothing: skip the empty
                    // body Text and its gap rather than render a blank
                    // line above the transcript.
                    if (bodyForRender.isNotBlank()) {
                        Text(
                            text = bodyForRender,
                            color = colors.textSecondary,
                            fontSize = EssenciaTypeSizes.body,
                        )
                        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                    }
                    Text(
                        text = "Transcript",
                        color = colors.textPrimary,
                        fontSize = EssenciaTypeSizes.small,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                    Text(
                        text = transcript.orEmpty(),
                        color = colors.textSecondary,
                        fontSize = EssenciaTypeSizes.body,
                    )
                } else {
                    Text(
                        text = bodyForRender.ifBlank { transcript.orEmpty() },
                        color = colors.textSecondary,
                        fontSize = EssenciaTypeSizes.body,
                    )
                }
            }
            // Extracted links (desktop web-capture parity): mono
            // `domain — title` over the URL; http(s) rows open.
            if (note.links.isNotEmpty()) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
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
                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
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
                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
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
                // Grouping tuned on device (2026-12-14): generous
                // space above the label (separates it from the tasks
                // group), pills hug the label below it.
                Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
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
                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.xs),
                    verticalArrangement = Arrangement.spacedBy(EssenciaSpacing.xs),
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
                            onClick = {
                                onToggleCollection(collection, member)
                            },
                        )
                    }
                }
            }
            // Smart collections (ADR-0086): read-only rows with the
            // rule and live workspace count; the capture's name is
            // SemiBold when derived membership includes it. Counts
            // and membership come from core `derive` over the whole
            // workspace (inspectorContext), never a loaded page.
            if (smartCollections.isNotEmpty()) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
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
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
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
                note = note,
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
        if (showImageViewer) {
            CaptureImageViewer(imageFile) { showImageViewer = false }
        }
    }
}

