package dev.essencia.mobile.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.util.LruCache
import androidx.core.content.res.ResourcesCompat
import dev.essencia.mobile.R
import java.util.Locale
import kotlin.math.ceil

/**
 * Dot-Matrix widget text renderer (2026-12-29 widget polish): the widget
 * readouts the launcher cannot size or re-type through
 * `RemoteViews.setTextViewText` alone are drawn here as pure-white glyphs
 * on a transparent ARGB_8888 bitmap, so the widget host tints them from
 * the `widget_*` color resources (ADR-0097: zero baked ARGB in
 * RemoteViews — the tint is recorded as a color resource id and
 * re-resolved by the launcher on a device flip).
 *
 * Two rules keep the readouts honest:
 * - **Fit, never clip.** [fitWidgetDotTextSize] scales the text
 *   proportionally down to [MIN_SCALE] of the requested size; [render]
 *   then shortens with a single ellipsis only when even the floor
 *   overflows, so a long due label never clips abruptly in a 2x2 cell.
 * - **One cache, one owner.** Rendered bitmaps and the resolved Doto
 *   [Typeface] are memoised behind [lock]: widget providers run on the
 *   main thread while the tape ticker and service/worker updates can
 *   run off-thread, so both paths share the cache safely.
 */
internal object WidgetDotTextRenderer {

    /** Cached bitmaps: 24 entries cover every static label and recent
     *  timer seconds without churn. */
    const val CACHE_LIMIT: Int = 24

    /** Proportional auto-fit floor: below this the Doto glyphs lose
     *  clarity in a 2x2 cell. */
    const val MIN_SCALE: Float = 0.60f

    /** Shortest label [render] will truncate to before stopping. */
    private const val MIN_LABEL_CHARS: Int = 2

    private val WHITESPACE_REGEX = Regex("\\s+")

    /** Serializes LruCache and cached Typeface access across threads. */
    private val lock = Any()

    private var cache: LruCache<String, Bitmap>? = null
    private var cachedTypeface: Typeface? = null

    private fun cached(key: String): Bitmap? = synchronized(lock) { cache?.get(key) }

    private fun cachePut(key: String, bitmap: Bitmap) {
        synchronized(lock) {
            val lru = cache ?: LruCache<String, Bitmap>(CACHE_LIMIT).also { cache = it }
            lru.put(key, bitmap)
        }
    }

    /** Drop every cached bitmap (useful after a font or config reset). */
    fun clearCache() {
        synchronized(lock) { cache?.evictAll() }
    }

    /**
     * Normalize a widget dot readout: trims, collapses whitespace, and
     * uppercases with [Locale.ROOT] when [uppercase] is true.
     * Pure — unit-tested.
     */
    fun formatWidgetDotLabel(raw: String, uppercase: Boolean = true): String {
        val collapsed = raw.trim().replace(WHITESPACE_REGEX, " ")
        if (collapsed.isEmpty()) return ""
        return if (uppercase) collapsed.uppercase(Locale.ROOT) else collapsed
    }

    /**
     * Vertical offset (px) that centers a Doto colon glyph on the optical
     * midpoint of the font's digits (`0`–`9`), correcting Doto-Medium's
     * lowercase-aligned colon hanging below the numeric baseline.
     */
    fun colonCenterOffsetY(
        digitTop: Int,
        digitBottom: Int,
        colonTop: Int,
        colonBottom: Int,
    ): Float = ((digitTop + digitBottom) - (colonTop + colonBottom)) / 2f

    /**
     * Proportional auto-fit size: unchanged [requestedPx] while the
     * measured text fits [maxWidthPx], otherwise scaled proportionally
     * and clamped at `requestedPx * minScale`. Pure — unit-tested.
     */
    fun fitWidgetDotTextSize(
        requestedPx: Float,
        measuredWidthPx: Float,
        maxWidthPx: Float,
        minScale: Float = MIN_SCALE,
    ): Float {
        if (measuredWidthPx <= 0f || maxWidthPx <= 0f) return requestedPx * minScale
        if (measuredWidthPx <= maxWidthPx) return requestedPx
        return (requestedPx * (maxWidthPx / measuredWidthPx)).coerceAtLeast(requestedPx * minScale)
    }

    private fun cachedDotoTypeface(context: Context): Typeface {
        synchronized(lock) {
            cachedTypeface?.let { return it }
            val resolved = runCatching {
                ResourcesCompat.getFont(context, R.font.doto_medium) ?: Typeface.MONOSPACE
            }.getOrDefault(Typeface.MONOSPACE)
            cachedTypeface = resolved
            return resolved
        }
    }

    /**
     * Render [text] in `R.font.doto_medium` (monospace fallback) onto a
     * white-on-transparent `ARGB_8888` bitmap fitted within [maxWidthDp].
     * Returns null when the normalized text is empty or dimensions are
     * non-positive so callers can keep their fallback TextView.
     */
    fun render(
        context: Context,
        text: String,
        textSizeSp: Float,
        maxWidthDp: Float,
        letterSpacingEm: Float = 0.06f,
        uppercase: Boolean = true,
    ): Bitmap? {
        if (textSizeSp <= 0f || maxWidthDp <= 0f) return null
        val label = formatWidgetDotLabel(text, uppercase)
        if (label.isEmpty()) return null
        val density = context.resources.displayMetrics.density
        if (density <= 0f) return null
        val key = "$label|$textSizeSp|$maxWidthDp|$letterSpacingEm|$density"
        cached(key)?.let { return it }

        val requestedPx = textSizeSp * density
        val maxWidthPx = (maxWidthDp * density).toInt().coerceAtLeast(1)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            color = Color.WHITE
            typeface = cachedDotoTypeface(context)
            textAlign = Paint.Align.LEFT
            textSize = requestedPx
            letterSpacing = letterSpacingEm
        }

        var shown = label
        var measured = paint.measureText(shown)
        if (measured > maxWidthPx) {
            paint.textSize = fitWidgetDotTextSize(
                requestedPx = requestedPx,
                measuredWidthPx = measured,
                maxWidthPx = maxWidthPx.toFloat(),
                minScale = MIN_SCALE,
            )
            measured = paint.measureText(shown)
            while (shown.length > MIN_LABEL_CHARS && measured > maxWidthPx) {
                val stem = shown.removeSuffix("…")
                if (stem.length <= 1) break
                shown = stem.dropLast(1) + "…"
                measured = paint.measureText(shown)
            }
        }

        val bounds = Rect()
        paint.getTextBounds(shown, 0, shown.length, bounds)
        val fm = paint.fontMetrics
        val leftPad = (-bounds.left).coerceAtLeast(0)
        val bmpWidth = ceil(maxOf(measured, bounds.width().toFloat()) + leftPad)
            .toInt()
            .coerceIn(1, maxWidthPx)
        val hasColon = shown.contains(':')
        val colonDy = if (hasColon) {
            val digitBounds = Rect()
            val colonBounds = Rect()
            paint.getTextBounds("0", 0, 1, digitBounds)
            paint.getTextBounds(":", 0, 1, colonBounds)
            colonCenterOffsetY(
                digitTop = digitBounds.top,
                digitBottom = digitBounds.bottom,
                colonTop = colonBounds.top,
                colonBottom = colonBounds.bottom,
            ) to colonBounds
        } else {
            null
        }
        val topEdge = if (colonDy != null) {
            minOf(fm.ascent, colonDy.second.top + colonDy.first)
        } else {
            fm.ascent
        }
        val bottomEdge = if (colonDy != null) {
            maxOf(fm.descent, colonDy.second.bottom + colonDy.first)
        } else {
            fm.descent
        }
        val baseline = -topEdge
        val bmpHeight = ceil(bottomEdge - topEdge).toInt().coerceAtLeast(1)

        val bitmap = Bitmap.createBitmap(bmpWidth, bmpHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        if (colonDy == null) {
            canvas.drawText(shown, leftPad.toFloat(), baseline, paint)
        } else {
            val dy = colonDy.first
            var i = 0
            while (i < shown.length) {
                if (shown[i] == ':') {
                    val x = leftPad + paint.measureText(shown, 0, i)
                    canvas.drawText(":", x, baseline + dy, paint)
                    i++
                } else {
                    val start = i
                    while (i < shown.length && shown[i] != ':') i++
                    val x = leftPad + paint.measureText(shown, 0, start)
                    canvas.drawText(shown, start, i, x, baseline, paint)
                }
            }
        }
        cachePut(key, bitmap)
        return bitmap
    }
}
