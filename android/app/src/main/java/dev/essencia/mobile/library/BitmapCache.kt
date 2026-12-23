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
 * Cache key for a capture image blob. Blobs under `filesDir/blobs/`
 * are content-addressed by hash and immutable, so the path + variant
 * alone identify the decoded content — the key is a zero-syscall
 * string (2026-12-23 smoothness handout: folding in `length()` +
 * `lastModified()` ran two blocking disk `stat()` syscalls per card
 * per frame in composition). [variant] selects the decode variant —
 * `"card"` (center-cropped to the Library frame), `"full"`
 * (inspector), `"viewer"` (higher-res full-frame for pinch
 * inspection) — all coexisting in the cache.
 */
internal fun captureBitmapKey(file: File, variant: String = "full"): String =
    "${file.absolutePath}|$variant"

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

    /** Key-based lookup (2026-12-23 smoothness handout): callers that
     *  already computed [captureBitmapKey] hit without rebuilding it. */
    fun getByKey(key: String): ImageBitmap? = cache.get(key)

    fun putByKey(key: String, bitmap: ImageBitmap) {
        cache.put(key, bitmap)
    }

    fun get(file: File?, variant: String = "full"): ImageBitmap? =
        file?.let { cache.get(captureBitmapKey(it, variant)) }

    fun put(file: File, bitmap: ImageBitmap, variant: String = "full") {
        cache.put(captureBitmapKey(file, variant), bitmap)
    }
}
