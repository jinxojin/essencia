package dev.essencia.mobile.library

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.ImageDecoder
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
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.essencia.mobile.components.AdwBoxedList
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
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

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
    // Memoized per card (2026-12-23 smoothness handout): the meta
    // stamp and preview strings re-parse only when their inputs
    // change, so a stable `now` lets Compose skip unchanged cards
    // during flings instead of re-running the formatters per frame.
    val metaDate = remember(note.createdAt, note.hlc, now) {
        captureCardMetaDate(note.createdAt, note.hlc, now)
    }
    val preview = remember(note.title, note.summary, note.body, note.transcript) {
        capturePreview(note)
    }
    AdwBoxedList(
        modifier = modifier
            .processingOrbitBorder(processing, processingPhase)
            .clickable(onClick = onClick),
        borderColor = if (processing) {
            colors.essentialYellow.copy(alpha = 0.55f)
        } else {
            null
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(EssenciaSpacing.md),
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
                text = metaDate,
                modifier = Modifier.padding(top = EssenciaSpacing.xs),
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.caption,
                fontFamily = FontFamily.Monospace,
                style = TextStyle(fontFeatureSettings = "tnum"),
                maxLines = 1,
            )
        }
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
}

/** Bounds concurrent card decodes: a fling composes many cards at
 *  once, and unbounded parallel full-image decodes stampeded the IO
 *  pool + allocator (visible as scroll lag even with stable heights). */
private val cardDecodeSemaphore = Semaphore(3)

/** Shared disk thumbnail cache directory (2026-12-23 smoothness
 *  handout): both [rememberCaptureBitmap] and the Library prefetch
 *  resolve it through this one helper so the two never drift. */
internal fun cardThumbCacheDir(context: Context): File =
    File(context.cacheDir, "card_thumbs")

/**
 * Sampled bitmap for [file], served synchronously from
 * [CaptureBitmapCache] on a hit. Previously every composition decoded
 * from disk (tab switches and lazy-grid disposal restart
 * `produceState`), so returning to Library re-decoded every screenshot
 * and cards flashed/resized as decodes landed out of order.
 *
 * [variant] selects the decode: `"card"` decodes only the center crop
 * the Library card frame displays (region decode, semaphore-bounded,
 * disk WebP cache via [cardThumbCacheDir]); `"full"` is the inspector's
 * sampled frame; `"viewer"` decodes at [targetPx] for legible pinch
 * zoom in the full-screen image viewer.
 *
 * 2026-12-23 smoothness handout: the cache key is computed once per
 * (path, variant) and the cache insert + LRU eviction run inside the
 * IO hop, never on Main.
 */
@Composable
internal fun rememberCaptureBitmap(
    file: File?,
    variant: String = "full",
    targetPx: Int = 512,
): androidx.compose.ui.graphics.ImageBitmap? {
    // Image-less cards (text/voice) never spawn an IO coroutine or
    // contend on the decode semaphore (2026-12-23 sweep).
    if (file == null) return null
    val context = LocalContext.current
    val thumbCacheDir = remember(context, variant) {
        if (variant == "card") cardThumbCacheDir(context) else null
    }
    val key = remember(file?.absolutePath, variant) {
        file?.let { captureBitmapKey(it, variant) }
    }
    val cached = remember(key) { key?.let { CaptureBitmapCache.getByKey(it) } }
    if (cached != null) return cached
    val state = produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, key) {
        val decoded = withContext(Dispatchers.IO) {
            val result = when (variant) {
                "card" -> cardDecodeSemaphore.withPermit {
                    decodeCardCrop(file, thumbCacheDir)
                }
                else -> decodeSampled(file, targetPx)
            }
            // Cache insert + eviction stay off the Main thread.
            if (result != null && key != null) {
                CaptureBitmapCache.putByKey(key, result)
            }
            result
        }
        value = decoded
    }
    return state.value
}

/**
 * Lookahead prefetch (2026-12-23 smoothness handout): warm the card
 * thumb just past the viewport so the decode already sits in
 * [CaptureBitmapCache] (or on disk) when the card composes. No-op on
 * a cache hit; decode runs under [cardDecodeSemaphore] like an
 * on-screen decode. Caller hops to Dispatchers.IO.
 */
internal suspend fun prefetchCardBitmap(file: File, thumbCacheDir: File?) {
    val key = captureBitmapKey(file, "card")
    if (CaptureBitmapCache.getByKey(key) != null) return
    val bitmap = cardDecodeSemaphore.withPermit {
        decodeCardCrop(file, thumbCacheDir)
    } ?: return
    CaptureBitmapCache.putByKey(key, bitmap)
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

/** Card thumb target: the 140.dp frame at 3x density needs ~480x360;
 *  anything larger is wasted decode + memory (2026-12-23 handout). */
private const val CARD_THUMB_W = 480
private const val CARD_THUMB_H = 360

/** Disk cache caps: prune oldest files once writes push the directory
 *  past [THUMB_CACHE_LIMIT_BYTES] down to [THUMB_CACHE_TARGET_BYTES]
 *  (checked every 20th write, never per frame). */
private const val THUMB_CACHE_LIMIT_BYTES = 32L * 1024 * 1024
private const val THUMB_CACHE_TARGET_BYTES = 24L * 1024 * 1024
private val thumbWriteCount = AtomicInteger()

/**
 * Card-frame decode: only the center region the frame will show,
 * targeted at ~[CARD_THUMB_W]x[CARD_THUMB_H] (was ~512 wide at full
 * ARGB_8888; a full-screen screenshot sampled whole is ~6x the pixels
 * the card displays). 2026-12-23 smoothness handout: [thumbCacheDir]
 * adds a lossy WebP disk cache — the first decode writes the crop
 * atomically (tmp -> rename), every later load is the ~1-2 ms
 * RGB_565 WebP reload. The decode itself prefers `ImageDecoder`
 * (EXIF-aware, single pass); it falls back to `BitmapRegionDecoder`
 * at RGB_565, then [decodeSampled]. Disk-cache writes are best
 * effort: read-only or full storage never breaks display.
 */
internal fun decodeCardCrop(
    file: File?,
    thumbCacheDir: File? = null,
): androidx.compose.ui.graphics.ImageBitmap? {
    if (file == null || !file.isFile) return null
    // 1. Disk hit: the cheap RGB_565 reload path.
    val thumbFile = thumbCacheDir?.let { File(it, "${file.name}.webp") }
    if (thumbFile != null && thumbFile.isFile && thumbFile.length() > 0L) {
        val cached = BitmapFactory.decodeFile(
            thumbFile.absolutePath,
            BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.RGB_565
            },
        )
        if (cached != null) return cached.asImageBitmap()
    }
    // 2. Miss: decode the 4:3 center crop of the source. The
    //    ImageDecoder path opens the file exactly once (the
    //    BitmapFactory bounds read lives inside the region-decoder
    //    fallback, 2026-12-23 audit).
    val bitmap = decodeCenterCrop(file)
        ?: decodeCenterCropRegionDecoder(file)
        ?: decodeSampled(file)
    if (bitmap != null && thumbFile != null) {
        writeThumbCache(bitmap, thumbFile, thumbCacheDir!!)
    }
    return bitmap
}

/** `ImageDecoder` center-crop decode: EXIF-aware, software allocator
 *  (the crop feeds an off-main bitmap draw). Coordinate space (2026-12-23
 *  audit): `setCrop` works in the post-`setTargetSize`, post-EXIF space
 *  (`info.size`), so the crop is computed from the decoded size and the
 *  target from a proportional scale of it — raw source bounds would
 *  throw `IllegalStateException` on anything larger than the thumb. */
private fun decodeCenterCrop(
    file: File,
): androidx.compose.ui.graphics.ImageBitmap? = try {
    ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
        val srcCrop = centerCropBounds(info.size.width, info.size.height)
        val cropW = (srcCrop[2] - srcCrop[0]).coerceAtLeast(1)
        val cropH = (srcCrop[3] - srcCrop[1]).coerceAtLeast(1)
        val scale = minOf(
            1f,
            CARD_THUMB_W.toFloat() / cropW,
            CARD_THUMB_H.toFloat() / cropH,
        )
        val targetW = (info.size.width * scale).roundToInt().coerceAtLeast(1)
        val targetH = (info.size.height * scale).roundToInt().coerceAtLeast(1)
        val crop = centerCropBounds(targetW, targetH)
        decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE)
        decoder.setTargetSize(targetW, targetH)
        decoder.setCrop(Rect(crop[0], crop[1], crop[2], crop[3]))
    }.asImageBitmap()
} catch (_: Exception) {
    null
}

/** Fallback crop decode: bounds read here, sampled `BitmapRegionDecoder`
 *  at RGB_565 — the ImageDecoder path never reaches it on success, so
 *  the file is opened once per decode, not twice. */
private fun decodeCenterCropRegionDecoder(
    file: File,
): androidx.compose.ui.graphics.ImageBitmap? = try {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    val region = centerCropBounds(bounds.outWidth, bounds.outHeight)
    val rectW = region[2] - region[0]
    val rectH = region[3] - region[1]
    val options = BitmapFactory.Options().apply {
        inPreferredConfig = Bitmap.Config.RGB_565
        inSampleSize = sampleSizeFor(rectW, rectH, CARD_THUMB_W, CARD_THUMB_H)
    }
    val decoder = BitmapRegionDecoder.newInstance(file.absolutePath, false)
        ?: return null
    try {
        decoder.decodeRegion(
            Rect(region[0], region[1], region[2], region[3]),
            options,
        )?.asImageBitmap()
    } finally {
        decoder.recycle()
    }
} catch (_: Exception) {
    null
}

/** Best-effort WebP thumb write (lossy q82): unique per-writer tmp
 *  file then atomic rename — concurrent viewport decode + prefetch
 *  never collide on one .tmp, and a failed write cleans up (2026-12-23
 *  audit). */
private fun writeThumbCache(
    bitmap: androidx.compose.ui.graphics.ImageBitmap,
    thumbFile: File,
    dir: File,
) {
    val tmp = File(dir, "${thumbFile.name}.${Thread.currentThread().id}.tmp")
    try {
        if (!dir.isDirectory && !dir.mkdirs()) return
        tmp.outputStream().use { out ->
            bitmap.asAndroidBitmap().compress(
                Bitmap.CompressFormat.WEBP_LOSSY,
                82,
                out,
            )
        }
        if (!tmp.renameTo(thumbFile)) tmp.delete()
        // Cap check every 20th write, never per frame.
        if (thumbWriteCount.incrementAndGet() % 20 == 0) {
            pruneThumbCache(dir)
        }
    } catch (_: Exception) {
        tmp.delete()
        // Read-only or low storage: display still works from the
        // in-memory decode; the disk cache is pure speed.
    }
}

private fun pruneThumbCache(dir: File) {
    try {
        val files = dir.listFiles() ?: return
        var total = files.sumOf { it.length() }
        if (total <= THUMB_CACHE_LIMIT_BYTES) return
        files.sortedBy { it.lastModified() }.forEach { stale ->
            if (total <= THUMB_CACHE_TARGET_BYTES) return
            val size = stale.length()
            if (stale.delete()) total -= size
        }
    } catch (_: Exception) {
        // Pruning is best effort like the write itself.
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
