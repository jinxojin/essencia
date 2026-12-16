package dev.essencia.mobile.library

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Player math + source resolution (desktop parity): MM:SS clock,
 *  clamped fraction/seek, audio_path-before-blob precedence. */
class VoiceMemoPlayerTest {

    @Test
    fun clockTruncatesAndCountsPastAnHour() {
        assertEquals("00:00", formatAudioClock(0))
        assertEquals("00:27", formatAudioClock(27_999))
        assertEquals("01:05", formatAudioClock(65_000))
        assertEquals("61:01", formatAudioClock(3_661_000))
        assertEquals("00:00", formatAudioClock(-5_000))
    }

    @Test
    fun fractionClampsToDuration() {
        assertEquals(0f, audioFraction(500, 0))
        assertEquals(0.5f, audioFraction(500, 1000), 0.001f)
        assertEquals(1f, audioFraction(5000, 1000), 0.001f)
    }

    @Test
    fun seekClampsToDuration() {
        assertEquals(500, audioSeekMs(0.5f, 1000))
        assertEquals(1000, audioSeekMs(2f, 1000))
        assertEquals(0, audioSeekMs(-1f, 1000))
        assertEquals(0, audioSeekMs(0.5f, 0))
    }

    @Test
    fun seekFractionFromOffsetClampsToRail() {
        assertEquals(0f, seekFractionFromOffset(0f, 100f), 0.001f)
        assertEquals(0.5f, seekFractionFromOffset(50f, 100f), 0.001f)
        assertEquals(1f, seekFractionFromOffset(250f, 100f), 0.001f)
        assertEquals(0f, seekFractionFromOffset(-10f, 100f), 0.001f)
        assertEquals(0f, seekFractionFromOffset(50f, 0f), 0.001f)
    }

    @Test
    fun playGateRequiresPreparedAndSuccessfulStart() {
        // Early tap before prepareAsync landed: must not claim Play.
        assertEquals("error", playerPlaybackOutcome(playing = false, prepared = false, startSucceeded = false))
        // Prepared but start() threw (corrupt/errored transport).
        assertEquals("error", playerPlaybackOutcome(playing = false, prepared = true, startSucceeded = false))
        // A start can succeed even after an error callback fired —
        // the composable passes prepared=false in that case.
        assertEquals("error", playerPlaybackOutcome(playing = false, prepared = false, startSucceeded = true))
        // The only Play path: prepared AND start succeeded.
        assertEquals("play", playerPlaybackOutcome(playing = false, prepared = true, startSucceeded = true))
        // While playing, the press is a pause regardless of transport state.
        assertEquals("pause", playerPlaybackOutcome(playing = true, prepared = true, startSucceeded = true))
        assertEquals("pause", playerPlaybackOutcome(playing = true, prepared = false, startSucceeded = false))
    }

    @Test
    fun resolvePrefersExistingAudioPathThenBlob() {
        val local = File.createTempFile("voice", ".wav")
        val blobDir = File.createTempFile("blobs", "").apply { delete() }
        blobDir.mkdirs()
        val blob = File(blobDir, "abc123").apply { writeBytes(byteArrayOf(1)) }
        try {
            assertEquals(
                local.absoluteFile,
                resolvePlayableAudio(local.absolutePath, "abc123", blobDir)?.absoluteFile,
            )
            assertEquals(
                blob.absoluteFile,
                resolvePlayableAudio("/nonexistent/memo.wav", "abc123", blobDir)?.absoluteFile,
            )
            assertNull(resolvePlayableAudio(null, "missing", blobDir))
            assertNull(resolvePlayableAudio(null, null, blobDir))
            assertNull(resolvePlayableAudio(null, "abc123", null))
        } finally {
            local.delete()
            blob.delete()
            blobDir.delete()
        }
    }
}
