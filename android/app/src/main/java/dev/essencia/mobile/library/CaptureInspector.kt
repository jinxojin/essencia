package dev.essencia.mobile.library

import androidx.compose.foundation.Image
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
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaModalSheet
import dev.essencia.mobile.components.EssenciaSectionLabel
import dev.essencia.mobile.components.EssenciaStatusChip
import dev.essencia.mobile.theme.EssenciaRadius
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.essencia_core.CaptureFfi
import java.io.File

/**
 * Capture inspector sheet (desktop `inspector.rs`, mobile form):
 * DETAIL meta, image/voice cues, SUMMARY, body/transcript, tags,
 * AI status, and the Process/Trash actions. Opened from Library,
 * Search, and For You recent rows.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CaptureInspectorSheet(
    note: CaptureFfi,
    processing: Boolean,
    processEnabled: Boolean,
    imageFile: File?,
    onProcess: () -> Unit,
    onTrash: (() -> Unit)?,
    onClose: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    val bitmap = produceState<androidx.compose.ui.graphics.ImageBitmap?>(
        null,
        imageFile,
    ) {
        value = withContext(Dispatchers.IO) { decodeSampled(imageFile) }
    }.value

    EssenciaModalSheet(onDismiss = onClose) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = EssenciaSpacing.lg, vertical = EssenciaSpacing.sm),
        ) {
            EssenciaSectionLabel("DETAIL")
            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
            Text(
                text = "${captureKindTitle(note.kind)} · ${captureMetaDate(note.createdAt, note.hlc)}",
                color = colors.textMuted,
                fontSize = EssenciaTypeSizes.caption,
                fontFamily = FontFamily.Monospace,
                style = TextStyle(fontFeatureSettings = "tnum"),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = note.hlc,
                color = colors.textMuted,
                fontSize = EssenciaTypeSizes.caption,
                fontFamily = FontFamily.Monospace,
                style = TextStyle(fontFeatureSettings = "tnum"),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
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
                    contentDescription = "Capture image",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(200.dp)
                        .clip(RoundedCornerShape(EssenciaRadius.small)),
                )
            }
            if (note.kind == "voice") {
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                EssenciaStatusChip(
                    label = "VOICE ${note.audioDuration ?: ""}".trim(),
                )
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
                EssenciaSectionLabel(
                    if (transcript != null) "TRANSCRIPT" else "BODY",
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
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
            EssenciaStatusChip(
                label = "AI ${note.aiStatus.uppercase()}",
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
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
                EssenciaButton(
                    label = if (processing) "Processing…" else "Process",
                    variant = EssenciaButtonVariant.Ghost,
                    enabled = processEnabled && !processing,
                    onClick = onProcess,
                )
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        }
    }
}

