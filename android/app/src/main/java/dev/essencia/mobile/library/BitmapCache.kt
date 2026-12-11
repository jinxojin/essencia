package dev.essencia.mobile.library

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import java.io.File

/**
 * Thread-safe LRU cache with a byte budget. Pure Kotlin (no
 * `android.util.LruCache`) so it is unit-testable on the host and safe
 * to hit from composition. [sizeOf] reports each value's cost in bytes;
 * least-recently-used entries are evicted once the budget is exceeded,
 * and a single value larger than the whole budget is never stored.
 */
internal class ByteLimitedLruCache<V>(
    private val maxBytes: Int,
    private val sizeOf: (V) -> Int,
) {
    // Access-ordered: iteration starts at the least-recently-used entry.
    private val entries = LinkedHashMap<String, V>(16, 0.75f, true)
    private var totalBytes: Int = 0

    @Synchronized
    fun get(key: String): V? = entries[key]

    @Synchronized
    fun put(key: String, value: V) {
        val size = sizeOf(value)
        entries.remove(key)?.let { totalBytes -= sizeOf(it) }
        if (size > maxBytes) return
        entries[key] = value
        totalBytes += size
        while (totalBytes > maxBytes && entries.isNotEmpty()) {
            val eldest = entries.entries.first()
            entries.remove(eldest.key)
            totalBytes -= sizeOf(eldest.value)
        }
    }
}

/**
 * Cache key for a capture image blob. Blob files are content-addressed
 * and immutable in practice; length + lastModified are folded in so a
 * replaced file under the same path can never serve a stale bitmap.
 * [cardFrame] selects the card-crop variant (center-cropped to the
 * Library frame aspect), which coexists with the full-frame variant
 * the inspector uses.
 */
internal fun captureBitmapKey(file: File, cardFrame: Boolean = false): String =
    "${file.absolutePath}|${if (cardFrame) "card" else "full"}|" +
        "${file.length()}|${file.lastModified()}"

/**
 * Process-wide cache of sampled capture bitmaps (budget: 1/8 of max
 * heap). Survives tab switches and lazy-grid disposal, so returning to
 * Library (or scrolling a card back on screen) hits synchronously
 * instead of re-decoding the file on every composition.
 */
internal object CaptureBitmapCache {
    private val maxBytes: Int =
        (Runtime.getRuntime().maxMemory() / 8).toInt().coerceAtLeast(1)

    private val cache = ByteLimitedLruCache<ImageBitmap>(maxBytes) { bitmap ->
        bitmap.asAndroidBitmap().byteCount
    }

    fun get(file: File?, cardFrame: Boolean = false): ImageBitmap? =
        file?.let { cache.get(captureBitmapKey(it, cardFrame)) }

    fun put(file: File, bitmap: ImageBitmap, cardFrame: Boolean = false) {
        cache.put(captureBitmapKey(file, cardFrame), bitmap)
    }
}
