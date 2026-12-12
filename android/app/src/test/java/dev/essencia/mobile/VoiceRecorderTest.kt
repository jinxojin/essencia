package dev.essencia.mobile

import dev.essencia.mobile.capture.frameRmsLevel
import dev.essencia.mobile.capture.wavHeader
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceRecorderTest {

    private fun intLe(bytes: ByteArray, at: Int): Int =
        (bytes[at].toInt() and 0xff) or
            ((bytes[at + 1].toInt() and 0xff) shl 8) or
            ((bytes[at + 2].toInt() and 0xff) shl 16) or
            ((bytes[at + 3].toInt() and 0xff) shl 24)

    private fun shortLe(bytes: ByteArray, at: Int): Int =
        (bytes[at].toInt() and 0xff) or ((bytes[at + 1].toInt() and 0xff) shl 8)

    @Test
    fun headerIsCanonical44BytePcmMono() {
        val header = wavHeader(16_000, 32_000)
        assertEquals(44, header.size)
        assertArrayEquals("RIFF".encodeToByteArray(), header.copyOfRange(0, 4))
        assertEquals(36 + 32_000, intLe(header, 4))
        assertArrayEquals("WAVE".encodeToByteArray(), header.copyOfRange(8, 12))
        assertArrayEquals("fmt ".encodeToByteArray(), header.copyOfRange(12, 16))
        assertEquals(16, intLe(header, 16))
        assertEquals(1, shortLe(header, 20)) // PCM
        assertEquals(1, shortLe(header, 22)) // mono
        assertEquals(16_000, intLe(header, 24))
        assertEquals(32_000, intLe(header, 28)) // byte rate
        assertEquals(2, shortLe(header, 32)) // block align
        assertEquals(16, shortLe(header, 34)) // bits
        assertArrayEquals("data".encodeToByteArray(), header.copyOfRange(36, 40))
        assertEquals(32_000, intLe(header, 40))
    }

    @Test
    fun frameRmsLevelOfSilenceIsZero() {
        val samples = ShortArray(16)
        assertEquals(0f, frameRmsLevel(samples, samples.size), 1e-6f)
        assertEquals(0f, frameRmsLevel(samples, 0), 1e-6f)
    }

    @Test
    fun frameRmsLevelNormalisesFullScaleAndHalfScale() {
        val full = ShortArray(8) { Short.MAX_VALUE }
        assertEquals(1f, frameRmsLevel(full, full.size), 1e-3f)
        val half = ShortArray(8) { 16384 }
        assertEquals(0.5f, frameRmsLevel(half, half.size), 1e-3f)
        // Sign does not matter: negative full-scale is still full loudness.
        val neg = ShortArray(8) { (-32768).toShort() }
        assertEquals(1f, frameRmsLevel(neg, neg.size), 1e-3f)
    }

    @Test
    fun frameRmsLevelOnlyCountsGivenSamples() {
        val samples = shortArrayOf(16384, 16384, 32767, 32767)
        // First two samples only: half scale, the loud tail is ignored.
        assertEquals(0.5f, frameRmsLevel(samples, 2), 1e-3f)
    }

    @Test
    fun headerWithZeroDataSizeIsValidPlaceholder() {
        val header = wavHeader(16_000, 0)
        assertEquals(36, intLe(header, 4))
        assertEquals(0, intLe(header, 40))
    }
}
