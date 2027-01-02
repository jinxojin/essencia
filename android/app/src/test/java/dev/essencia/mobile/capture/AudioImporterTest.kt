package dev.essencia.mobile.capture

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AudioImporterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // -- importedAudioTitle -----------------------------------------------

    @Test
    fun importedAudioTitleStripsPathExtensionAndNormalizesSeparators() {
        assertEquals(
            "Quarterly planning call",
            importedAudioTitle("/storage/emulated/0/Recordings/Quarterly_planning-call.m4a"),
        )
        assertEquals(
            "Standup 2026 05 01",
            importedAudioTitle("C:\\audio\\Standup___2026--05  01.wav"),
        )
        assertEquals(
            "voice.memo.final",
            importedAudioTitle("voice.memo.final.mp3"),
        )
    }

    @Test
    fun importedAudioTitleCapsAt60CodePointsWithoutSplittingSurrogates() {
        val emoji = "\uD83C\uDF99" // studio microphone, 2 UTF-16 chars = 1 code point
        val input = emoji.repeat(70) + ".wav"
        val title = importedAudioTitle(input)
        assertEquals(60, title.codePointCount(0, title.length))
        assertEquals(emoji.repeat(60), title)
    }

    @Test
    fun importedAudioTitleFallsBackWhenBlankOrExtensionOnly() {
        assertEquals("Imported tape", importedAudioTitle(null))
        assertEquals("Imported tape", importedAudioTitle(""))
        assertEquals("Imported tape", importedAudioTitle("   "))
        assertEquals("Imported tape", importedAudioTitle("___---"))
        assertEquals("Imported tape", importedAudioTitle("/path/to/"))
    }

    // -- checkAudioImportSize ---------------------------------------------

    @Test
    fun checkAudioImportSizeAcceptsBoundsAndRejectsInvalid() {
        assertFalse(checkAudioImportSize(-1L))
        assertFalse(checkAudioImportSize(0L))
        assertTrue(checkAudioImportSize(1L))
        assertTrue(checkAudioImportSize(MAX_AUDIO_IMPORT_BYTES))
        assertFalse(checkAudioImportSize(MAX_AUDIO_IMPORT_BYTES + 1L))
    }

    // -- downmixPcm16ToMono -----------------------------------------------

    @Test
    fun downmixPcm16ToMonoHandlesMonoAndStereo() {
        val mono = shortArrayOf(100, -200, 300)
        assertArrayEquals(shortArrayOf(100, -200), downmixPcm16ToMono(mono, 2, 1))

        val stereo = shortArrayOf(
            1000, -1000,
            2000, 4000,
            Short.MAX_VALUE, Short.MAX_VALUE,
            Short.MIN_VALUE, Short.MIN_VALUE,
        )
        assertArrayEquals(
            shortArrayOf(0, 3000, Short.MAX_VALUE, Short.MIN_VALUE),
            downmixPcm16ToMono(stereo, stereo.size, 2),
        )
    }

    // -- LinearPcmResampler -----------------------------------------------

    @Test
    fun linearPcmResamplerPassThroughAtSameRate() {
        val input = shortArrayOf(0, 100, -100, 500)
        val resampler = LinearPcmResampler(16_000, 16_000)
        assertArrayEquals(input, resampler.process(input))
        assertEquals(0, resampler.flush().size)
    }

    @Test
    fun linearPcmResamplerDownsamples48kTo16kAcrossChunks() {
        val input = ShortArray(48_000) { i -> ((i % 300) * 50).toShort() }
        val resampler = LinearPcmResampler(48_000, 16_000)
        val first = resampler.process(input.copyOfRange(0, 20_000))
        val second = resampler.process(input.copyOfRange(20_000, 48_000))
        val tail = resampler.flush()
        assertEquals(16_000, first.size + second.size + tail.size)
        assertEquals(input[0], first[0])
        assertEquals(input[3], first[1])
    }

    @Test
    fun linearPcmResamplerUpsamples16kTo48kWithFlush() {
        val input = ShortArray(16_000) { 1000 }
        val resampler = LinearPcmResampler(16_000, 48_000)
        val main = resampler.process(input)
        val tail = resampler.flush()
        assertEquals(48_000, main.size + tail.size)
        assertTrue(main.all { it == 1000.toShort() })
        assertTrue(tail.all { it == 1000.toShort() })
    }

    // -- normalizeWavStreamToCanonical ------------------------------------

    @Test
    fun normalizeWavStereo48kPcm16ProducesCanonical16kMonoWav() {
        val frames = 48_000 // 1 second at 48 kHz
        val pcm = ShortArray(frames * 2)
        for (f in 0 until frames) {
            val v = if (f % 2 == 0) 4000.toShort() else (-4000).toShort()
            pcm[f * 2] = v
            pcm[f * 2 + 1] = v
        }
        val wavBytes = buildWavBytes(
            sampleRate = 48_000,
            channels = 2,
            bitsPerSample = 16,
            audioFormat = 1,
            payload = shortsToBytesLe(pcm),
            includeJunkChunk = true,
        )
        val dest = File(tempFolder.root, "canonical.wav")
        val result = normalizeWavStreamToCanonical(ByteArrayInputStream(wavBytes), dest)

        assertEquals(dest, result.file)
        assertEquals(1_000L, result.durationMs)
        assertEquals("Imported tape", result.title)
        assertTrue(dest.exists())
        assertFalse(File(tempFolder.root, "canonical.wav.tmp").exists())

        val outBytes = dest.readBytes()
        val bb = ByteBuffer.wrap(outBytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(outBytes, 0, 4, Charsets.US_ASCII))
        assertEquals(outBytes.size - 8, bb.getInt(4))
        assertEquals("WAVE", String(outBytes, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(outBytes, 12, 4, Charsets.US_ASCII))
        assertEquals(16, bb.getInt(16))
        assertEquals(1, bb.getShort(20).toInt()) // PCM
        assertEquals(1, bb.getShort(22).toInt()) // mono
        assertEquals(16_000, bb.getInt(24)) // 16 kHz
        assertEquals(32_000, bb.getInt(28)) // byte rate
        assertEquals(2, bb.getShort(32).toInt()) // block align
        assertEquals(16, bb.getShort(34).toInt()) // 16-bit
        assertEquals("data", String(outBytes, 36, 4, Charsets.US_ASCII))
        assertEquals(32_000, bb.getInt(40)) // 16_000 samples * 2 bytes
        assertEquals(44 + 32_000, outBytes.size)
    }

    @Test
    fun normalizeWavRejectsExceedingMaxInputBytesAndCleansTemp() {
        val wavBytes = buildWavBytes(
            sampleRate = 16_000,
            channels = 1,
            bitsPerSample = 16,
            audioFormat = 1,
            payload = shortsToBytesLe(ShortArray(1000)),
        )
        val dest = File(tempFolder.root, "too_big.wav")
        try {
            normalizeWavStreamToCanonical(
                ByteArrayInputStream(wavBytes),
                dest,
                maxInputBytes = 100L,
            )
            fail("Expected AudioImportException for oversized stream")
        } catch (e: AudioImportException) {
            assertEquals("Audio file exceeds 256 MB limit.", e.message)
        }
        assertFalse(dest.exists())
        assertFalse(File(tempFolder.root, "too_big.wav.tmp").exists())
    }

    @Test
    fun normalizeWavRejectsZeroSamplesAndCorruptHeaderAndCleansTemp() {
        val zeroWav = buildWavBytes(
            sampleRate = 16_000,
            channels = 1,
            bitsPerSample = 16,
            audioFormat = 1,
            payload = ByteArray(0),
        )
        val destZero = File(tempFolder.root, "zero.wav")
        try {
            normalizeWavStreamToCanonical(ByteArrayInputStream(zeroWav), destZero)
            fail("Expected AudioImportException for 0-sample WAV")
        } catch (_: AudioImportException) {
            // expected
        }
        assertFalse(destZero.exists())
        assertFalse(File(tempFolder.root, "zero.wav.tmp").exists())

        val destCorrupt = File(tempFolder.root, "corrupt.wav")
        try {
            normalizeWavStreamToCanonical(
                ByteArrayInputStream("NOT_A_WAV_FILE_AT_ALL".toByteArray()),
                destCorrupt,
            )
            fail("Expected AudioImportException for corrupt header")
        } catch (_: AudioImportException) {
            // expected
        }
        assertFalse(destCorrupt.exists())
        assertFalse(File(tempFolder.root, "corrupt.wav.tmp").exists())
    }

    private fun shortsToBytesLe(samples: ShortArray): ByteArray {
        val bb = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) bb.putShort(s)
        return bb.array()
    }

    private fun buildWavBytes(
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int,
        audioFormat: Int,
        payload: ByteArray,
        includeJunkChunk: Boolean = false,
    ): ByteArray {
        val blockAlign = channels * (bitsPerSample / 8)
        val byteRate = sampleRate * blockAlign
        val junkPayload = if (includeJunkChunk) byteArrayOf(1, 2, 3) else null // odd size tests pad byte
        val junkBytes = if (junkPayload != null) 8 + junkPayload.size + 1 else 0
        val riffSize = 4 + 24 + junkBytes + 8 + payload.size
        val out = ByteArrayOutputStream(8 + riffSize)
        val header = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(riffSize)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        out.write(header.array())

        if (junkPayload != null) {
            val jh = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            jh.put("JUNK".toByteArray(Charsets.US_ASCII))
            jh.putInt(junkPayload.size)
            out.write(jh.array())
            out.write(junkPayload)
            out.write(0) // RIFF word-alignment pad
        }

        val fmt = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        fmt.put("fmt ".toByteArray(Charsets.US_ASCII))
        fmt.putInt(16)
        fmt.putShort(audioFormat.toShort())
        fmt.putShort(channels.toShort())
        fmt.putInt(sampleRate)
        fmt.putInt(byteRate)
        fmt.putShort(blockAlign.toShort())
        fmt.putShort(bitsPerSample.toShort())
        out.write(fmt.array())

        val dh = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        dh.put("data".toByteArray(Charsets.US_ASCII))
        dh.putInt(payload.size)
        out.write(dh.array())
        out.write(payload)
        return out.toByteArray()
    }
}
