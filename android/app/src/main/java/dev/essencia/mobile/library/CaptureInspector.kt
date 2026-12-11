package dev.essencia.mobile.library

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.essencia.mobile.components.EssenciaAiBadge
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaModalSheet
import dev.essencia.mobile.components.EssenciaSectionLabel
import dev.essencia.mobile.components.EssenciaStatusChip
import dev.essencia.mobile.theme.EssenciaRadius
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import uniffi.essencia_core.CaptureFfi
import java.io.File

/**
 * Capture inspector sheet (desktop `inspector.rs`, mobile form):
 * date meta line (no kind header), title, image/voice cues, SUMMARY, body or
 * transcript text, tags, and the Process/Trash actions. No section
 * headers for the meta/body blocks, no HLC id line, and no standing
 * AI-status chip (ADR-0020): unprocessed is evident from the absence
 * of summary/tags, while actively processing shows the Essential
 * Yellow AI badge here and on the card (desktop treatment), Process
 * is the sheet's single Execute (AI-proceed), and outcomes are
 * reported by the completion banner. Process is shown only while
 * needed (see [inspectorNeedsProcess]); a completed capture shows
 * Trash alone. Voice memos with a locally playable file get the
 * inline player (see [VoiceMemoPlayer]). Opened from Library,
 * Search, and For You rows.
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
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CaptureInspectorSheet(
    note: CaptureFfi,
    processing: Boolean,
    processEnabled: Boolean,
    imageFile: File?,
    audioFile: File?,
    onProcess: () -> Unit,
    onTrash: (() -> Unit)?,
    onClose: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    val bitmap = rememberCaptureBitmap(imageFile)
    var showImageViewer by remember { mutableStateOf(false) }

    EssenciaModalSheet(onDismiss = onClose) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = EssenciaSpacing.lg, vertical = EssenciaSpacing.sm),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = captureMetaDate(note.createdAt, note.hlc),
                    color = colors.textMuted,
                    fontSize = EssenciaTypeSizes.caption,
                    fontFamily = FontFamily.Monospace,
                    style = TextStyle(fontFeatureSettings = "tnum"),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (processing) {
                    Spacer(modifier = Modifier.weight(1f))
                    EssenciaAiBadge("AI PROCESSING")
                }
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Text(
                text = note.title.ifBlank { "(untitled)" },
                color = colors.textDisplay,
                fontSize = EssenciaTypeSizes.md,
                fontWeight = FontWeight.SemiBold,
            )
            if (bitmap != null) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                Image(
                    bitmap = bitmap,
                    contentDescription = "Capture image, tap to view full screen",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(200.dp)
                        .clip(RoundedCornerShape(EssenciaRadius.small))
                        .clickable { showImageViewer = true },
                )
            }
            if (note.kind == "voice") {
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                val durationLabel = note.audioDuration ?: "00:00"
                Text(
                    text = if (audioFile != null) {
                        "$durationLabel voice memo · saved locally"
                    } else {
                        "$durationLabel voice memo · not on this device"
                    },
                    color = colors.textMuted,
                    fontSize = EssenciaTypeSizes.caption,
                    fontFamily = FontFamily.Monospace,
                    style = TextStyle(fontFeatureSettings = "tnum"),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (audioFile != null) {
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    VoiceMemoPlayer(
                        file = audioFile,
                        fallbackDurationLabel = note.audioDuration,
                    )
                }
            }
            if (note.summary.isNotBlank() && note.summary != note.title) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                EssenciaSectionLabel("SUMMARY")
                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                Text(
                    text = note.summary,
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.body,
                )
            }
            val transcript = note.transcript?.takeIf { it.isNotBlank() }
            val bodyText = transcript ?: note.body
            if (bodyText.isNotBlank()) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                Text(
                    text = bodyText,
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.body,
                )
            }
            if (note.tags.isNotEmpty()) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                EssenciaSectionLabel("TAGS")
                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.xs),
                    verticalArrangement = Arrangement.spacedBy(EssenciaSpacing.xs),
                ) {
                    note.tags.take(8).forEach { tag ->
                        EssenciaStatusChip(label = tag)
                    }
                }
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                if (onTrash != null) {
                    EssenciaButton(
                        label = "Trash",
                        variant = EssenciaButtonVariant.Ghost,
                        enabled = !processing,
                        onClick = onTrash,
                    )
                }
                if (inspectorNeedsProcess(note.aiStatus, processing)) {
                    // The sheet's single Execute (AI-proceed): Essential
                    // Yellow while processable; disabled surface while
                    // busy or another capture holds the processing slot.
                    EssenciaButton(
                        label = if (processing) "Processing…" else "Process",
                        variant = EssenciaButtonVariant.Execute,
                        enabled = processEnabled && !processing,
                        onClick = onProcess,
                    )
                }
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        }
        if (showImageViewer) {
            CaptureImageViewer(imageFile) { showImageViewer = false }
        }
    }
}

