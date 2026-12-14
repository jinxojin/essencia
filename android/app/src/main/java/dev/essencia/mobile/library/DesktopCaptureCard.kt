package dev.essencia.mobile.library

import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import dev.essencia.mobile.components.processingOrbitBorder
import dev.essencia.mobile.theme.EssenciaRadius
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import uniffi.essencia_core.CaptureFfi
import java.io.File

/** Sentence-case kind label for the Library filter pills
 *  (screenshot shortens to Image, mirroring desktop
 *  `kind_title`). Deliberately not all-caps (2026-12-14,
 *  official Nothing pill style). */
fun captureKindTitle(kind: String): String = when (kind) {
    "voice" -> "Voice"
    "screenshot" -> "Image"
    "web" -> "Web"
    else -> "Note"
}

// Hoisted: DateTimeFormatter.ofPattern per card per composition was a
// measurable allocation during flings; formatters are immutable and
// thread-safe, so one instance each serves every card.
private val metaFormatterWithTime: java.time.format.DateTimeFormatter =
    java.time.format.DateTimeFormatter.ofPattern(
        "d MMM HH:mm",
        java.util.Locale.ENGLISH,
    )
private val metaFormatterDateOnly: java.time.format.DateTimeFormatter =
    java.time.format.DateTimeFormatter.ofPattern(
        "d MMM",
        java.util.Locale.ENGLISH,
    )
private val metaFormatterTimeOnly: java.time.format.DateTimeFormatter =
    java.time.format.DateTimeFormatter.ofPattern(
        "HH:mm",
        java.util.Locale.ENGLISH,
    )

/** Capture instant: prefers the ISO created_at; falls back to the
 *  HLC timestamp (first 16 hex chars = epoch ms), since most
 *  captures carry a null created_at. Null when neither parses. */
internal fun captureInstant(createdAt: String?, hlc: String = ""): java.time.Instant? {
    try {
        if (!createdAt.isNullOrBlank()) {
            return java.time.OffsetDateTime.parse(createdAt).toInstant()
        }
    } catch (e: Exception) {
        // fall through to HLC timestamp
    }
    val epochMs = hlc.take(16).toLongOrNull(16)
    if (epochMs != null && epochMs > 0) {
        return java.time.Instant.ofEpochMilli(epochMs)
    }
    return null
}

/** Short mono meta date ("11 DEC 14:32"). Prefers the ISO created_at;
 *  falls back to the HLC timestamp (first 16 hex chars = epoch ms),
 *  since most captures carry a null created_at. */
fun captureMetaDate(
    createdAt: String?,
    hlc: String = "",
    withTime: Boolean = true,
): String {
    val instant = captureInstant(createdAt, hlc) ?: return ""
    val formatter = if (withTime) metaFormatterWithTime else metaFormatterDateOnly
    return formatter.format(
        java.time.LocalDateTime.ofInstant(instant, java.time.ZoneId.systemDefault()),
    )
}

/**
 * Card meta stamp (Library + Search): a capture made within the last
 * 24 hours shows just its capture time ("14:32"); anything older
 * shows the date ("11 Dec"). [now] is injectable so goldens and
 * tests pin the window deterministically.
 */
fun captureCardMetaDate(
    createdAt: String?,
    hlc: String = "",
    now: java.time.Instant = java.time.Instant.now(),
): String {
    val instant = captureInstant(createdAt, hlc) ?: return ""
    val local = java.time.LocalDateTime.ofInstant(instant, java.time.ZoneId.systemDefault())
    val age = java.time.Duration.between(instant, now)
    return if (!age.isNegative && age < java.time.Duration.ofHours(24)) {
        metaFormatterTimeOnly.format(local)
    } else {
        metaFormatterDateOnly.format(local)
    }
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
 * Desktop capture card (ui/views `capture_card`): optional image
 * frame, then the title row with the mono meta stamp at its right
 * (capture time within 24h, else date — no kind label and no
 * voice-memo label; the form is evident from the card itself, and
 * duration/playback live in the inspector), secondary preview.
 * While the session processor is working on this capture there is
 * no label — the card's border turns yellow and a glowing comet
 * circles it clockwise (ADR-0066). Whole card is the tap target;
 * actions live in the inspector sheet.
 */
@Composable
fun DesktopCaptureCard(
    note: CaptureFfi,
    processing: Boolean,
    imageFile: File?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    now: java.time.Instant = java.time.Instant.now(),
    // Test hook (ADR-0066): pins the processing comet for goldens,
    // whose infinite transitions render nondeterministically.
    processingPhase: Float? = null,
) {
    val colors = EssenciaTheme.colors
    val bitmap = rememberCaptureBitmap(imageFile, variant = "card")
    EssenciaCard(
        modifier = modifier
            .processingOrbitBorder(processing, processingPhase)
            .clickable(onClick = onClick),
        borderColor = if (processing) {
            colors.essentialYellow.copy(alpha = 0.55f)
        } else {
            null
        },
    ) {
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
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
        ) {
            Text(
                text = note.title.ifBlank { "(untitled)" },
                modifier = Modifier.weight(1f),
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = captureCardMetaDate(note.createdAt, note.hlc, now),
                modifier = Modifier.padding(top = EssenciaSpacing.xs),
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.caption,
                fontFamily = FontFamily.Monospace,
                style = TextStyle(fontFeatureSettings = "tnum"),
                maxLines = 1,
            )
        }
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
    }
}

/** Bounds concurrent card decodes: a fling composes many cards at
 *  once, and unbounded parallel full-image decodes stampeded the IO
 *  pool + allocator (visible as scroll lag even with stable heights). */
private val cardDecodeSemaphore = Semaphore(3)

/**
 * Sampled bitmap for [file], served synchronously from
 * [CaptureBitmapCache] on a hit. Previously every composition decoded
 * from disk (tab switches and lazy-grid disposal restart
 * `produceState`), so returning to Library re-decoded every screenshot
 * and cards flashed/resized as decodes landed out of order.
 *
 * [variant] selects the decode: `"card"` decodes only the center crop
 * the Library card frame displays (region decode, semaphore-bounded);
 * `"full"` is the inspector's sampled frame; `"viewer"` decodes at
 * [targetPx] for legible pinch zoom in the full-screen image viewer.
 */
@Composable
internal fun rememberCaptureBitmap(
    file: File?,
    variant: String = "full",
    targetPx: Int = 512,
): androidx.compose.ui.graphics.ImageBitmap? {
    val key = file?.let { captureBitmapKey(it, variant) }
    val cached = remember(key) { file?.let { CaptureBitmapCache.get(it, variant) } }
    if (cached != null) return cached
    val state = produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, key) {
        val decoded = withContext(Dispatchers.IO) {
            when (variant) {
                "card" -> cardDecodeSemaphore.withPermit { decodeCardCrop(file) }
                else -> decodeSampled(file, targetPx)
            }
        }
        if (decoded != null && file != null) {
            CaptureBitmapCache.put(file, decoded, variant)
        }
        value = decoded
    }
    return state.value
}

/** Largest power-of-two sample keeping both halved dimensions at or
 *  above the target (never upscales: sample is at least 1). */
internal fun sampleSizeFor(width: Int, height: Int, targetW: Int, targetH: Int): Int {
    var sample = 1
    while (width / (sample * 2) >= targetW && height / (sample * 2) >= targetH) {
        sample *= 2
    }
    return sample
}

/**
 * Bounds `[left, top, right, bottom]` of the largest centered rect
 * with aspect [aspectW]:[aspectH] fitting a [srcW]×[srcH] source.
 * Pure integer math (unit-testable; no `android.graphics.Rect`).
 */
internal fun centerCropBounds(
    srcW: Int,
    srcH: Int,
    aspectW: Int = 4,
    aspectH: Int = 3,
): IntArray {
    if (srcW <= 0 || srcH <= 0) return intArrayOf(0, 0, 0, 0)
    val cropW: Int
    val cropH: Int
    if (srcW * aspectH > srcH * aspectW) {
        // Source wider than target aspect: crop the width.
        cropH = srcH
        cropW = (srcH * aspectW / aspectH).coerceAtLeast(1)
    } else {
        cropW = srcW
        cropH = (srcW * aspectH / aspectW).coerceAtLeast(1)
    }
    val left = (srcW - cropW) / 2
    val top = (srcH - cropH) / 2
    return intArrayOf(left, top, left + cropW, top + cropH)
}

/**
 * Card-frame decode: only the center region the frame will show,
 * sampled to ~512px wide. A full-screen screenshot (1080×2392) sampled
 * whole is 540×1196 — ~6× the pixels of the 540×405 crop the card
 * displays. Falls back to [decodeSampled] when region decoding is
 * unavailable for the format/file.
 */
internal fun decodeCardCrop(file: File?): androidx.compose.ui.graphics.ImageBitmap? {
    if (file == null || !file.isFile) return null
    return try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return decodeSampled(file)
        }
        val region = centerCropBounds(bounds.outWidth, bounds.outHeight)
        val rectW = region[2] - region[0]
        val rectH = region[3] - region[1]
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSizeFor(rectW, rectH, 512, 384)
        }
        val decoder = BitmapRegionDecoder.newInstance(file.absolutePath, false)
            ?: return decodeSampled(file)
        try {
            val bitmap = decoder.decodeRegion(
                Rect(region[0], region[1], region[2], region[3]),
                options,
            )
            bitmap?.asImageBitmap() ?: decodeSampled(file)
        } finally {
            decoder.recycle()
        }
    } catch (e: Exception) {
        decodeSampled(file)
    }
}

internal fun decodeSampled(
    file: File?,
    targetPx: Int = 512,
): androidx.compose.ui.graphics.ImageBitmap? {
    if (file == null || !file.isFile) return null
    return try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight, targetPx, targetPx)
        }
        val bitmap = BitmapFactory.decodeFile(file.absolutePath, options)
        bitmap?.asImageBitmap()
    } catch (e: Exception) {
        null
    }
}
