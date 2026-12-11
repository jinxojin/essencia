package dev.essencia.mobile.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.io.File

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
        val dir = createTempDir(prefix = "bitmap-cache-test")
        try {
            val file = File(dir, "blob").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            file.setLastModified(1_000L)
            val before = captureBitmapKey(file)
            file.writeBytes(byteArrayOf(1, 2, 3, 4)) // length changes
            val afterLength = captureBitmapKey(file)
            file.setLastModified(2_000L)
            val afterMtime = captureBitmapKey(file)
            org.junit.Assert.assertNotEquals(before, afterLength)
            org.junit.Assert.assertNotEquals(afterLength, afterMtime)
            assertEquals(afterMtime, captureBitmapKey(file))
        } finally {
            dir.deleteRecursively()
        }
    }
}
