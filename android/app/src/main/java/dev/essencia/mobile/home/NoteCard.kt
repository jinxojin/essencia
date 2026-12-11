package dev.essencia.mobile.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaStatusChip
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import uniffi.essencia_core.CaptureFfi

/**
 * One capture card in the Capture list: title/body/summary, meta row
 * (truncating HLC + status chips), and a right-aligned actions row.
 * Stateless and previewable (ADR-0009 screenshot tests); all engine/DB
 * work stays behind the callbacks in [HomeScreen].
 */
@Composable
fun NoteCard(
    note: CaptureFfi,
    processing: Boolean,
    processEnabled: Boolean,
    trashEnabled: Boolean,
    onProcess: () -> Unit,
    onTrash: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    EssenciaCard {
        Text(
            note.title,
            color = colors.textPrimary,
            fontSize = EssenciaTypeSizes.body,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        // Typed captures store title = body prefix (take(60) at save), so
        // printing the body too repeats the same sentence (visible in
        // ADR-0009 goldens). Show the body only when it adds new text.
        if (note.body.isNotBlank() && note.body != note.title &&
            !note.body.startsWith(note.title)
        ) {
            Text(
                note.body,
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (note.summary.isNotBlank() && note.summary != note.title) {
            Text(note.summary, color = colors.textSecondary, fontSize = EssenciaTypeSizes.small)
        }
        // Meta row and actions row are separate: on-device
        // testing (2026-12-11) showed the single combined
        // row squeezing Trash to nothing once the AI chip
        // joined the HLC text. The HLC truncates instead.
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                note.hlc,
                modifier = Modifier.weight(1f, fill = false),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = colors.textMuted,
                fontSize = EssenciaTypeSizes.caption,
                fontFamily = FontFamily.Monospace,
                style = TextStyle(fontFeatureSettings = "tnum"),
            )
            if (note.kind == "voice") {
                EssenciaStatusChip(
                    label = "VOICE ${note.audioDuration ?: ""}".trim(),
                    modifier = Modifier.padding(start = EssenciaSpacing.sm),
                )
            }
            if (note.aiStatus != "idle") {
                EssenciaStatusChip(
                    label = "AI ${note.aiStatus.uppercase()}",
                    modifier = Modifier.padding(start = EssenciaSpacing.sm),
                )
            }
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            EssenciaButton(
                label = if (processing) {
                    "Processing…"
                } else {
                    "Process"
                },
                variant = EssenciaButtonVariant.Ghost,
                enabled = processEnabled,
                onClick = onProcess,
            )
            EssenciaButton(
                label = "Trash",
                modifier = Modifier.padding(start = EssenciaSpacing.sm),
                variant = EssenciaButtonVariant.Ghost,
                enabled = trashEnabled,
                onClick = onTrash,
            )
        }
    }
}
