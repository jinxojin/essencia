package dev.essencia.mobile.library

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaStatusChip
import dev.essencia.mobile.theme.EssenciaRadius
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.essencia_core.CaptureFfi
import java.io.File

/** Uppercase mono kind label, mirroring desktop `kind_title`
 *  (screenshot shortens to IMAGE so the meta row fits two columns). */
fun captureKindTitle(kind: String): String = when (kind) {
    "voice" -> "VOICE"
    "screenshot" -> "IMAGE"
    "web" -> "WEB"
    else -> "NOTE"
}

/** Short mono meta date ("11 DEC 14:32"). Prefers the ISO created_at;
 *  falls back to the HLC timestamp (first 16 hex chars = epoch ms),
 *  since most captures carry a null created_at. */
fun captureMetaDate(
    createdAt: String?,
    hlc: String = "",
    withTime: Boolean = true,
): String {
    val formatter = java.time.format.DateTimeFormatter
        .ofPattern(
            if (withTime) "d MMM HH:mm" else "d MMM",
            java.util.Locale.ENGLISH,
        )
    try {
        if (!createdAt.isNullOrBlank()) {
            val instant = java.time.OffsetDateTime.parse(createdAt).toInstant()
            return formatter.format(
                java.time.LocalDateTime.ofInstant(
                    instant,
                    java.time.ZoneId.systemDefault(),
                ),
            )
        }
    } catch (e: Exception) {
        // fall through to HLC timestamp
    }
    val epochMs = hlc.take(16).toLongOrNull(16)
    if (epochMs != null && epochMs > 0) {
        return formatter.format(
            java.time.LocalDateTime.ofInstant(
                java.time.Instant.ofEpochMilli(epochMs),
                java.time.ZoneId.systemDefault(),
            ),
        )
    }
    return ""
}

/**
 * One-line preview under the title: AI summary when present, else the
 * body/transcript — suppressed when it merely repeats the title
 * (typed captures store title = body prefix).
 */
fun capturePreview(note: CaptureFfi): String {
    if (note.summary.isNotBlank() && note.summary != note.title) {
        return note.summary
    }
    val body = note.body.ifBlank { note.transcript ?: "" }
    if (body.isBlank() || body == note.title || body.startsWith(note.title)) {
        return ""
    }
    return body
}

/**
 * Desktop capture card (ui/views `capture_card`): mono meta row
 * (kind · date), optional image frame, voice-memo cue panel,
 * semibold title, secondary preview, AI PROCESSING badge while the
 * session processor is working. Whole card is the tap target;
 * actions live in the inspector sheet.
 */
@Composable
fun DesktopCaptureCard(
    note: CaptureFfi,
    processing: Boolean,
    imageFile: File?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EssenciaTheme.colors
    val bitmap = rememberCaptureBitmap(imageFile)
    EssenciaCard(modifier = modifier.clickable(onClick = onClick)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = captureKindTitle(note.kind),
                modifier = Modifier.weight(1f, fill = false),
                color = colors.textMuted,
                fontSize = EssenciaTypeSizes.caption,
                fontFamily = FontFamily.Monospace,
                style = TextStyle(fontFeatureSettings = "tnum"),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.weight(1f))
            Text(
                text = captureMetaDate(note.createdAt, note.hlc, withTime = false),
                color = colors.textMuted,
                fontSize = EssenciaTypeSizes.caption,
                fontFamily = FontFamily.Monospace,
                style = TextStyle(fontFeatureSettings = "tnum"),
                maxLines = 1,
            )
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        // The 140.dp frame is reserved from the first frame whenever the
        // capture has an image asset, bitmap loaded or not. Rendering it
        // only once the async decode landed made cards grow ~148.dp
        // mid-scroll; in the staggered grid that cascaded into lane
        // reassignments (visible as entries shuffling while scrolling).
        if (imageFile != null) {
            if (bitmap != null) {
                Image(
                    bitmap = bitmap,
                    contentDescription = "Capture image",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(140.dp)
                        .clip(RoundedCornerShape(EssenciaRadius.small)),
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(140.dp)
                        .clip(RoundedCornerShape(EssenciaRadius.small))
                        .background(colors.surfaceRaised),
                )
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        }
        if (note.kind == "voice") {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(EssenciaRadius.small))
                    .background(colors.surfaceRaised)
                    .padding(
                        horizontal = EssenciaSpacing.sm,
                        vertical = EssenciaSpacing.xs,
                    ),
            ) {
                Text(
                    text = "${note.audioDuration ?: "0:00"} · voice",
                    color = colors.textMuted,
                    fontSize = EssenciaTypeSizes.caption,
                    fontFamily = FontFamily.Monospace,
                    style = TextStyle(fontFeatureSettings = "tnum"),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        }
        Text(
            text = note.title.ifBlank { "(untitled)" },
            color = colors.textDisplay,
            fontSize = EssenciaTypeSizes.body,
            fontWeight = FontWeight.SemiBold,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        val preview = capturePreview(note)
        if (preview.isNotBlank()) {
            Text(
                text = preview,
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (processing) {
            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
            EssenciaStatusChip(label = "AI PROCESSING")
        }
    }
}

/**
 * Sampled bitmap for [file], served synchronously from
 * [CaptureBitmapCache] on a hit. Previously every composition decoded
 * from disk (tab switches and lazy-grid disposal restart
 * `produceState`), so returning to Library re-decoded every screenshot
 * and cards flashed/resized as decodes landed out of order.
 */
@Composable
internal fun rememberCaptureBitmap(file: File?): androidx.compose.ui.graphics.ImageBitmap? {
    val key = file?.let { captureBitmapKey(it) }
    val cached = remember(key) { file?.let { CaptureBitmapCache.get(it) } }
    if (cached != null) return cached
    val state = produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, key) {
        val decoded = withContext(Dispatchers.IO) { decodeSampled(file) }
        if (decoded != null && file != null) {
            CaptureBitmapCache.put(file, decoded)
        }
        value = decoded
    }
    return state.value
}

internal fun decodeSampled(file: File?): androidx.compose.ui.graphics.ImageBitmap? {
    if (file == null || !file.isFile) return null
    return try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= 512 &&
            bounds.outHeight / (sample * 2) >= 512
        ) {
            sample *= 2
        }
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = BitmapFactory.decodeFile(file.absolutePath, options)
        bitmap?.asImageBitmap()
    } catch (e: Exception) {
        null
    }
}
