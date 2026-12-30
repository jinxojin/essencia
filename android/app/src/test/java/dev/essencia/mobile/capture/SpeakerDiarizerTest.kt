package dev.essencia.mobile.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.essencia_core.SpeakerTurnFfi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sin

class SpeakerDiarizerTest {

    private fun makeStereoPcm16Wav(rate: Int, frames: Int): ByteArray {
        val dataLen = frames * 4
        val buf = ByteBuffer.allocate(44 + dataLen).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray(Charsets.US_ASCII))
        buf.putInt(36 + dataLen)
        buf.put("WAVE".toByteArray(Charsets.US_ASCII))
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putInt(16)
        buf.putShort(1)
        buf.putShort(2)
        buf.putInt(rate)
        buf.putInt(rate * 4)
        buf.putShort(4)
        buf.putShort(16)
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putInt(dataLen)
        for (i in 0 until frames) {
            val s = (sin(i * 0.05) * 16_000.0).toInt().toShort()
            buf.putShort(s)
            buf.putShort(s)
        }
        return buf.array()
    }

    @Test
    fun decodesAndResamplesStereo48kToMono16k() {
        val wav = makeStereoPcm16Wav(48_000, 48_000)
        val mono = decodeWavBytes16kMono(wav)
        assertTrue(abs(mono.size - 16_000) <= 1)
        assertTrue(mono.all { it in -1f..1f })
    }

    @Test
    fun l2NormalizeAndRunningAverageMatchCoreMath() {
        val a = l2Normalize(floatArrayOf(3f, 4f))!!
        assertEquals(0.6f, a[0], 1e-5f)
        assertEquals(0.8f, a[1], 1e-5f)
        assertNull(l2Normalize(floatArrayOf(0f, 0f)))

        val merged = mergeEmbeddingRunningAvg(floatArrayOf(1f, 0f), 1, floatArrayOf(0f, 1f))
        assertNotNull(merged)
        assertEquals(0.7071f, merged!![0], 1e-3f)
        assertEquals(0.7071f, merged[1], 1e-3f)
    }

    @Test
    fun collectClusterSlicesClampsOverlapAndCapsAt20s() {
        val samples = FloatArray(30 * 16_000) { 0.1f }
        val turns = listOf(
            SpeakerTurnFfi(0uL, 12_000uL, 0u),
            SpeakerTurnFfi(10_000uL, 25_000uL, 0u),
        )
        val slices = collectClusterSlices(samples, turns, 16_000)
        assertEquals(20 * 16_000, slices.sumOf { it.size })
    }

    @Test
    fun encodeEmbeddingBytesMatchesCoreLittleEndianLayout() {
        val vec = List(256) { i -> (i - 128).toFloat() }
        val bytes = encodeEmbeddingBytes(vec)
        assertEquals(1024, bytes.size)
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(-128f, buf.float, 1e-6f)
        assertEquals(-127f, buf.float, 1e-6f)
        buf.position(255 * 4)
        assertEquals(127f, buf.float, 1e-6f)

        // Wrong dimension is rejected before any bytes leave the shell.
        assertThrows(IllegalArgumentException::class.java) {
            encodeEmbeddingBytes(List(3) { 0f })
        }
    }

    @Test
    fun speakerEmbeddingDimensionGuardRequiresCore256DimVoiceprint() {
        assertNull(speakerEmbeddingDimensionError(256))
        assertEquals(
            "Custom speaker embedding model must output 256-dim vectors (got 384).",
            speakerEmbeddingDimensionError(384),
        )
        assertEquals(
            "Custom speaker embedding model must output 256-dim vectors (got 0).",
            speakerEmbeddingDimensionError(0),
        )
    }

}
