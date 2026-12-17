package dev.essencia.mobile.capture

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Stateful JVM fakes for the [AudioInputSource] OS seam: plain
 * booleans stand in for the framework readiness checks, negative
 * literals stand in for AudioRecord error codes — android.jar is
 * never touched.
 */
private abstract class BaseFakeMic : AudioInputSource {
    var startCalls = 0
        protected set
    var stopCalls = 0
        protected set
    var releaseCalls = 0
        protected set

    override val isReady: Boolean = true
    override val isRecordingLive: Boolean = true

    override fun startRecording() {
        startCalls++
    }

    override fun stop() {
        stopCalls++
    }

    override fun release() {
        releaseCalls++
    }
}

/** Reader parked inside `read()` until `stop()` releases it: proves
 *  [VoiceRecorder.stop] tears the mic down BEFORE joining the capture
 *  thread. A join-first stop would burn the full 2 s join timeout on
 *  this parked read, which the elapsed-time assertion catches. */
private class BlockingFakeMic : BaseFakeMic() {
    private val unblock = CountDownLatch(1)
    @Volatile var blockedInRead = false
        private set
    @Volatile var wasBlockedWhenStopped = false
        private set

    override fun read(buf: ShortArray, off: Int, len: Int): Int {
        blockedInRead = true
        // 10 s safety net: an ordering regression trips the elapsed
        // assertion at 1 s long before this ever fires.
        unblock.await(10, TimeUnit.SECONDS)
        blockedInRead = false
        return 0
    }

    override fun stop() {
        wasBlockedWhenStopped = blockedInRead
        super.stop()
        unblock.countDown()
    }

    override fun release() {
        super.release()
        unblock.countDown()
    }
}

/** Every `read()` returns `-3` (`AudioRecord.ERROR_DEAD_OBJECT`) and
 *  `stop()` throws, like the real dead framework object: proves the
 *  capture loop exits on the first negative code instead of spinning,
 *  and that stop() still cleans up around a throwing mic stop. */
private class DeadObjectFakeMic : BaseFakeMic() {
    var readCalls = 0
        private set

    override fun read(buf: ShortArray, off: Int, len: Int): Int {
        readCalls++
        return -3 // AudioRecord.ERROR_DEAD_OBJECT
    }

    override fun stop() {
        super.stop()
        throw IllegalStateException("stop() on a dead object")
    }
}

/** Framework `startRecording()` throws (uninitialized/dead object):
 *  proves start() refuses the recording and cleans up the partial
 *  .wav instead of propagating or leaking it. */
private class ThrowingStartFakeMic : BaseFakeMic() {
    override fun startRecording() {
        startCalls++
        throw IllegalStateException("startRecording failed")
    }

    override fun read(buf: ShortArray, off: Int, len: Int): Int = 0
}

/** Plays scripted PCM chunks, then parks like a silent mic until
 *  `stop()` — exercises the real writer loop end to end (little-endian
 *  bytes, byte count, header patch, duration). */
private class ScriptedFakeMic(chunks: List<ShortArray>) : BaseFakeMic() {
    private val queue = ArrayDeque(chunks)
    private val unblock = CountDownLatch(1)
    @Volatile var parked = false
        private set

    override fun read(buf: ShortArray, off: Int, len: Int): Int {
        val chunk = queue.removeFirstOrNull()
        if (chunk != null) {
            chunk.copyInto(buf, off)
            return chunk.size
        }
        parked = true
        unblock.await(10, TimeUnit.SECONDS)
        return 0
    }

    override fun stop() {
        super.stop()
        unblock.countDown()
    }

    override fun release() {
        super.release()
        unblock.countDown()
    }
}

private fun awaitFlag(timeoutMs: Long = 2_000, flag: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (!flag() && System.currentTimeMillis() < deadline) {
        Thread.sleep(5)
    }
    assertTrue("flag never became true within ${timeoutMs}ms", flag())
}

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

    // Discarded-recording file lifecycle (race fix): every .wav that
    // never became a capture (cancel / mode switch / failed save /
    // failed start) is deleted from filesDir/audio; a submitted one
    // belongs to the capture's audio_path and must survive.
    private fun tempWav(): File =
        File.createTempFile("voice-", ".wav").apply { writeBytes(wavHeader(16_000, 0)) }

    @Test
    fun unsubmittedRecordingFileIsDeleted() {
        val file = tempWav()
        try {
            assertTrue(deleteUnsubmittedRecording(file, submitted = false))
            assertFalse(file.exists())
        } finally {
            file.delete()
        }
    }

    @Test
    fun submittedRecordingFileSurvives() {
        val file = tempWav()
        try {
            assertFalse(deleteUnsubmittedRecording(file, submitted = true))
            assertTrue(file.exists())
        } finally {
            file.delete()
        }
    }

    @Test
    fun discardCleanupIsIdempotentAndNullSafe() {
        val file = tempWav()
        assertTrue(deleteUnsubmittedRecording(file, submitted = false))
        // Second dispose pass (activity onDestroy + compose dispose):
        // the file is gone, nothing throws, nothing reports a delete.
        assertFalse(deleteUnsubmittedRecording(file, submitted = false))
        assertFalse(deleteUnsubmittedRecording(null, submitted = false))
    }

    // -----------------------------------------------------------------------
    // Stateful seam tests over the REAL VoiceRecorder start/stop path.
    // -----------------------------------------------------------------------

    @Test
    fun startWithoutPermissionNeverTouchesMicOrCreatesFile() {
        val file = File.createTempFile("voice-perm-", ".wav").apply { delete() }
        var factoryCalls = 0
        val recorder = VoiceRecorder({ false }) {
            factoryCalls++
            ScriptedFakeMic(emptyList())
        }
        assertFalse(recorder.start(file))
        assertFalse(recorder.isRecording)
        assertEquals(0, factoryCalls)
        assertFalse(file.exists())
    }

    @Test
    fun stopTearsDownMicBeforeJoiningReaderThread() {
        val file = File.createTempFile("voice-order-", ".wav").apply { delete() }
        val mic = BlockingFakeMic()
        val recorder = VoiceRecorder({ true }) { mic }
        assertTrue(recorder.start(file))
        awaitFlag { mic.blockedInRead }

        val t0 = System.currentTimeMillis()
        val durationMs = recorder.stop()
        val elapsedMs = System.currentTimeMillis() - t0
        // The join carries a 2_000 ms timeout: a stop() that joined
        // BEFORE calling source.stop() would burn the whole timeout on
        // this parked read. Returning in well under it proves source
        // unblocked the thread first — and it WAS parked there:
        // stop() unblocked a read() that was mid-flight, so no byte
        // could still be in flight when the stream closed.
        assertTrue(
            "stop() took ${elapsedMs}ms — reader thread stalled (join-before-stop?)",
            elapsedMs < 1_000,
        )
        assertTrue(mic.wasBlockedWhenStopped)
        // The reader came back out of read() and was joined inside
        // this same stop() call: no thread is parked anymore.
        assertFalse(mic.blockedInRead)
        assertEquals(1, mic.stopCalls)
        assertEquals(1, mic.releaseCalls)
        assertFalse(recorder.isRecording)
        assertEquals(0L, durationMs)
    }

    @Test
    fun startRecordingThrowReturnsFalseAndDeletesPartialWav() {
        val file = File.createTempFile("voice-throw-", ".wav").apply { delete() }
        val mic = ThrowingStartFakeMic()
        val recorder = VoiceRecorder({ true }) { mic }
        assertFalse(recorder.start(file))
        assertFalse(recorder.isRecording)
        assertEquals(1, mic.startCalls)
        assertEquals(1, mic.releaseCalls)
        assertFalse(file.exists())
    }

    @Test
    fun deadObjectReadExitsReaderLoopInsteadOfSpinning() {
        val file = File.createTempFile("voice-dead-", ".wav").apply { delete() }
        val mic = DeadObjectFakeMic()
        val recorder = VoiceRecorder({ true }) { mic }
        assertTrue(recorder.start(file))
        awaitFlag { mic.readCalls >= 1 }
        // The loop breaks on the FIRST negative code — a spin would
        // pile up read calls before stop() ever runs.
        assertEquals(1, mic.readCalls)

        val t0 = System.currentTimeMillis()
        // stop() itself throws (like a real dead AudioRecord): the
        // recorder must still join, close, release and return.
        val durationMs = recorder.stop()
        val elapsedMs = System.currentTimeMillis() - t0
        assertTrue("stop() took ${elapsedMs}ms on a dead mic", elapsedMs < 1_000)
        assertEquals(1, mic.stopCalls)
        assertEquals(1, mic.releaseCalls)
        assertEquals(0L, durationMs)
        assertFalse(recorder.isRecording)
        // A recording did start, so its header-only file stays for the
        // caller's honest zero-duration save — not deleted here.
        assertTrue(file.exists())
        file.delete()
    }

    @Test
    fun scriptedPcmReachesFileLittleEndianWithPatchedHeader() {
        val file = File.createTempFile("voice-write-", ".wav").apply { delete() }
        // 3 x 1024 samples of half-scale 16384 (0x4000) = 3072 samples.
        val mic = ScriptedFakeMic(List(3) { ShortArray(1024) { 16384 } })
        val recorder = VoiceRecorder({ true }) { mic }
        assertTrue(recorder.start(file))
        assertEquals(1, mic.startCalls)
        awaitFlag { mic.parked }
        assertEquals(0.5f, recorder.inputLevel, 1e-3f)

        val durationMs = recorder.stop()
        // 3072 samples @ 16 kHz = 192 ms, from bytes actually written.
        assertEquals(192L, durationMs)
        assertEquals(0f, recorder.inputLevel, 1e-6f)
        assertEquals(1, mic.stopCalls)
        assertEquals(1, mic.releaseCalls)

        val bytes = file.readBytes()
        val dataSize = 3072 * 2
        assertEquals(44 + dataSize, bytes.size)
        assertEquals(36 + dataSize, intLe(bytes, 4))
        assertEquals(dataSize, intLe(bytes, 40))
        // PCM16 little-endian: 0x4000 -> 0x00, 0x40.
        val expected = ByteArray(dataSize) { i -> if (i % 2 == 0) 0x00.toByte() else 0x40.toByte() }
        assertArrayEquals(expected, bytes.copyOfRange(44, 44 + dataSize))
        file.delete()
    }

    @Test
    fun stopBeforeAnyStartIsSafeAndReturnsZero() {
        val file = File.createTempFile("voice-idle-", ".wav").apply { delete() }
        val mic = BlockingFakeMic()
        val recorder = VoiceRecorder({ true }) { mic }
        assertEquals(0L, recorder.stop())
        assertEquals(0, mic.stopCalls)
        assertEquals(0, mic.releaseCalls)
        assertFalse(file.exists())
    }
}
