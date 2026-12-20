package dev.essencia.mobile.library

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

/** Byte-budget LRU backing the Library bitmap cache: eviction must
 *  retire least-recently-used entries (the scroll/tab-switch jank fix
 *  depends on hits staying resident while they are on screen). */
class BitmapCacheTest {

    private fun cache(maxBytes: Int = 100) =
        ByteLimitedLruCache<String>(maxBytes) { it.length }

    @Test
    fun getReturnsStoredValue() {
        val cache = cache()
        cache.put("a", "aaaa")
        assertEquals("aaaa", cache.get("a"))
    }

    @Test
    fun evictsLeastRecentlyUsedWhenOverBudget() {
        val cache = cache(maxBytes = 10)
        cache.put("a", "aaaa") // 4
        cache.put("b", "bbbb") // 4 (total 8)
        cache.put("c", "cccc") // 4 (total 12 > 10, evicts a)
        assertNull(cache.get("a"))
        assertEquals("bbbb", cache.get("b"))
        assertEquals("cccc", cache.get("c"))
    }

    @Test
    fun getRefreshesRecency() {
        val cache = cache(maxBytes = 10)
        cache.put("a", "aaaa")
        cache.put("b", "bbbb")
        cache.get("a") // a is now most-recently-used
        cache.put("c", "cccc") // evicts b, not a
        assertEquals("aaaa", cache.get("a"))
        assertNull(cache.get("b"))
        assertEquals("cccc", cache.get("c"))
    }

    @Test
    fun oversizeValueIsNotStored() {
        val cache = cache(maxBytes = 4)
        cache.put("big", "12345")
        assertNull(cache.get("big"))
    }

    @Test
    fun replacingKeyAdjustsByteTotal() {
        val cache = cache(maxBytes = 10)
        cache.put("a", "aaaaaa") // 6
        cache.put("a", "aa") // replaced: total must drop to 2
        cache.put("b", "bbbbbbbb") // 8 -> total 10, nothing evicted
        assertEquals("aa", cache.get("a"))
        assertEquals("bbbbbbbb", cache.get("b"))
    }

    @Test
    fun replacesWithSameInstanceOnReput() {
        val cache = cache()
        val value = "value"
        cache.put("k", value)
        assertSame(value, cache.get("k"))
    }

    @Test
    fun cacheKeyChangesWhenFileChanges() {
        val dir = createTempDirectory(prefix = "bitmap-cache-test").toFile()
        try {
            val file = File(dir, "blob").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            file.setLastModified(1_000L)
            val before = captureBitmapKey(file)
            file.writeBytes(byteArrayOf(1, 2, 3, 4)) // length changes
            val afterLength = captureBitmapKey(file)
            file.setLastModified(2_000L)
            val afterMtime = captureBitmapKey(file)
            assertNotEquals(before, afterLength)
            assertNotEquals(afterLength, afterMtime)
            assertEquals(afterMtime, captureBitmapKey(file))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun variantsDifferForSameFile() {
        val file = File("/nonexistent/blob")
        assertNotEquals(
            captureBitmapKey(file, "full"),
            captureBitmapKey(file, "card"),
        )
        assertNotEquals(
            captureBitmapKey(file, "full"),
            captureBitmapKey(file, "viewer"),
        )
    }

    @Test
    fun centerCropBoundsPortraitScreenshotCropsHeightCentered() {
        // 1080x2392 phone screenshot, 4:3 card frame: full width,
        // 810px tall band centered vertically.
        assertArrayEquals(
            intArrayOf(0, 791, 1080, 1601),
            centerCropBounds(1080, 2392),
        )
    }

    @Test
    fun centerCropBoundsLandscapeCropsWidthCentered() {
        assertArrayEquals(
            intArrayOf(333, 0, 1666, 1000),
            centerCropBounds(1999, 1000),
        )
    }

    @Test
    fun centerCropBoundsExactAspectKeepsWholeFrame() {
        assertArrayEquals(
            intArrayOf(0, 0, 800, 600),
            centerCropBounds(800, 600),
        )
    }

    @Test
    fun centerCropBoundsDegenerateSourceIsEmpty() {
        assertArrayEquals(intArrayOf(0, 0, 0, 0), centerCropBounds(0, 100))
    }

    @Test
    fun sampleSizeForChoosesLargestHalvingAboveTarget() {
        // Full screenshot into a 512x512 box: 540x1196 (sample 2).
        assertEquals(2, sampleSizeFor(1080, 2392, 512, 512))
        // Card crop region 1080x810 into 512x384: also sample 2.
        assertEquals(2, sampleSizeFor(1080, 810, 512, 384))
        // Small images are never upscaled.
        assertEquals(1, sampleSizeFor(400, 300, 512, 512))
        // Large sources halve repeatedly (4096/8 = 512 still >= target).
        assertEquals(8, sampleSizeFor(4096, 4096, 512, 512))
    }
}
