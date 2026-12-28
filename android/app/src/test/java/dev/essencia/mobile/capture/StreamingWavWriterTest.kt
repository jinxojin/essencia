package dev.essencia.mobile.capture

import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Strict JVM fake for the [AudioInputSource] seam: fills every read
 *  with a fixed non-zero sample (so the meter and byte counts are
 *  meaningful), dies after [readsUntilDead] successful reads like a
 *  closed framework object, and can refuse to init at all. */
private class ScriptedMic(
    private val readsUntilDead: Int = Int.MAX_VALUE,
    private val ready: Boolean = true,
    private val startThrows: Boolean = false,
) : AudioInputSource {
    override val isReady: Boolean get() = ready
    override var isRecordingLive = false
        private set
    private var live = false
    private var reads = 0

    override fun startRecording() {
        if (startThrows) throw IllegalStateException("mic init failed")
        isRecordingLive = true
        live = true
    }

    override fun read(buf: ShortArray, off: Int, len: Int): Int {
        if (!live) return -1
        if (reads >= readsUntilDead) return -1
        reads++
        for (i in 0 until len) buf[off + i] = 4_000
        return len
    }

    override fun stop() {
        live = false
        isRecordingLive = false
    }

    override fun release() {
        live = false
        isRecordingLive = false
    }
}

/** Little-endian Int32 at [offset] in [file]. */
private fun intLeAt(file: File, offset: Int): Int =
    RandomAccessFile(file, "r").use { raf ->
        raf.seek(offset.toLong())
        (raf.read().toInt() and 0xff) or
            ((raf.read().toInt() and 0xff) shl 8) or
            ((raf.read().toInt() and 0xff) shl 16) or
            ((raf.read().toInt() and 0xff) shl 24)
    }

/** Poll [condition] until true or [timeoutMs] elapses; failure fails
 *  the test (the reader thread writes far faster than the poll). */
private fun awaitTrue(timeoutMs: Long = 5_000, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        if (condition()) return
        Thread.sleep(5)
    }
    throw AssertionError("condition not met within ${timeoutMs}ms")
}

/** Crash-safe streaming writer (ADR-0111 Phase 1 Slice B): the 5 s
 *  header flush, byte-accurate paused elapsed time, marker sidecar
 *  write-through, crash repair, and the start-refusal no-orphan rule —
 *  all through the injected [AudioInputSource] seam, no Robolectric. */
class StreamingWavWriterTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun newWriter(mic: AudioInputSource): StreamingWavWriter =
        StreamingWavWriter(
            hasRecordingPermission = { true },
            inputFactory = { mic },
        )

    @Test
    fun headerFlushesAtTheFiveSecondBoundary() {
        val dir = tmp.newFolder("drafts")
        // 79 reads x 1024 samples x 2 bytes = 161 792 bytes: the first
        // crossing of the 160 000-byte flush threshold, then dead.
        val mic = ScriptedMic(readsUntilDead = 79)
        val writer = newWriter(mic)
        assertTrue(writer.start("session-a", dir))
        awaitTrue { writer.elapsedMs() >= 5_000 }
        val file = writer.file()!!
        val dataSize = intLeAt(file, 40)
        assertEquals(161_792, dataSize)
        assertEquals(36 + 161_792, intLeAt(file, 4))
        val duration = writer.stop()
        assertEquals(5_056, duration)
        assertEquals(44 + 161_792, file.length())
    }

    @Test
    fun pauseDiscardsSamplesAndCountsBytesOnly() {
        val dir = tmp.newFolder("drafts")
        val writer = newWriter(ScriptedMic())
        assertTrue(writer.start("session-b", dir))
        awaitTrue { writer.elapsedMs() >= 100 }
        writer.pause()
        assertTrue(writer.isPaused)
        // The pause edge zeroes the level; after it, nothing writes.
        awaitTrue { writer.inputLevel == 0f }
        val pausedAt = writer.elapsedMs()
        Thread.sleep(150)
        assertEquals(pausedAt, writer.elapsedMs())
        assertEquals(0f, writer.inputLevel)
        writer.resume()
        assertFalse(writer.isPaused)
        awaitTrue { writer.elapsedMs() > pausedAt }
        val duration = writer.stop()
        val file = writer.file()!!
        val dataSize = intLeAt(file, 40)
        // Byte-accurate: data bytes == duration x 32 (16 kHz mono PCM16).
        assertEquals(duration * 32L, dataSize.toLong())
        assertEquals(44L + dataSize, file.length())
    }

    @Test
    fun startRefusalsNeverLeaveADraftBehind() {
        val dir = tmp.newFolder("drafts")
        // Permission denied: no start, no file.
        val denied = StreamingWavWriter(
            hasRecordingPermission = { false },
            inputFactory = { ScriptedMic() },
        )
        assertFalse(denied.start("session-c", dir))
        // Factory throws (unusable mic config): no start, no file.
        val throwing = StreamingWavWriter(
            hasRecordingPermission = { true },
            inputFactory = { throw IllegalStateException("no mic") },
        )
        assertFalse(throwing.start("session-d", dir))
        // Framework object not initialized: no start, no file.
        val notReady = newWriter(ScriptedMic(ready = false))
        assertFalse(notReady.start("session-e", dir))
        // startRecording throws: the half-created draft is deleted.
        val startThrows = newWriter(ScriptedMic(startThrows = true))
        assertFalse(startThrows.start("session-f", dir))
        assertTrue(dir.listFiles().isNullOrEmpty())
    }

    @Test
    fun markersRideTheSidecarAndEditInPlace() {
        val dir = tmp.newFolder("drafts")
        val writer = newWriter(ScriptedMic())
        assertTrue(writer.start("session-g", dir))
        val marker = writer.addMarker("Ship Phase 1")!!
        assertEquals("Ship Phase 1", marker.label)
        val sidecar = writer.sidecarFile()!!
        awaitTrue { sidecar.readText().isNotEmpty() }
        val firstLine = sidecar.readText().lineSequence().first()
        assertTrue(
            "sidecar line: $firstLine",
            Regex("""^\[\d{2}:\d{2}\] Ship Phase 1$""").matches(firstLine),
        )
        assertTrue(writer.editMarkerLabel(marker.id, "Ship it"))
        assertEquals("Ship it", writer.markers().single().label)
        assertTrue(sidecar.readText().contains("Ship it"))
        assertFalse(sidecar.readText().contains("Ship Phase 1"))
        // A stale id (list changed under an inline edit) is refused.
        assertFalse(writer.editMarkerLabel("m99", "late"))
        writer.stop()
        // Stop keeps the draft for Save/recovery; discard deletes both.
        val draftFile = writer.file()!!
        assertTrue(draftFile.isFile)
        writer.discard()
        assertFalse(draftFile.exists())
        assertFalse(sidecar.exists())
    }

    @Test
    fun crashRepairPatchesSizesAndIsIdempotent() {
        val file = tmp.newFile("orphan.wav")
        // A killed process: canonical header (data size 0) + 1 s of PCM.
        val pcm = ByteArray(32_000) { 0x20 }
        file.writeBytes(wavHeader(VOICE_SAMPLE_RATE, 0) + pcm)
        assertEquals(1_000, StreamingWavWriter.repairDraftHeaderIfNeeded(file))
        assertEquals(32_000, intLeAt(file, 40))
        assertEquals(36 + 32_000, intLeAt(file, 4))
        // Idempotent: a second repair reports the same and changes nothing.
        assertEquals(1_000, StreamingWavWriter.repairDraftHeaderIfNeeded(file))
        assertEquals(32_000, intLeAt(file, 40))
        assertEquals(44 + 32_000, file.length())
    }

    @Test
    fun headerOnlyAndEmptyFilesRepairToZeroUntouched() {
        val headerOnly = tmp.newFile("header.wav")
        headerOnly.writeBytes(wavHeader(VOICE_SAMPLE_RATE, 0))
        assertEquals(0, StreamingWavWriter.repairDraftHeaderIfNeeded(headerOnly))
        assertEquals(44, headerOnly.length())
        val empty = tmp.newFile("empty.wav")
        assertEquals(0, StreamingWavWriter.repairDraftHeaderIfNeeded(empty))
        assertEquals(0, empty.length())
    }

    @Test
    fun seededStartSeedsBytesCounterAndConsumesTheSeed() {
        val dir = tmp.newFolder("drafts")
        // 1 s of PCM past the 44-byte header = 32 000 bytes.
        val seed = tmp.newFile("seed.wav")
        seed.writeBytes(wavHeader(VOICE_SAMPLE_RATE, 0) + ByteArray(32_000) { 0x30 })
        val writer = newWriter(ScriptedMic(readsUntilDead = 0))
        assertTrue(writer.startSeeded("session-seed", dir, seed))
        // The seed bytes are in the draft immediately (header patched).
        val file = writer.file()!!
        assertEquals(44 + 32_000, file.length())
        assertEquals(32_000, intLeAt(file, 40))
        assertEquals(36 + 32_000, intLeAt(file, 4))
        // Elapsed time runs from the seed's duration.
        assertTrue(writer.elapsedMs() >= 1_000)
        // The consumed seed is deleted only after a successful start.
        assertFalse(seed.exists())
        val duration = writer.stop()
        assertTrue(duration >= 1_000)
    }

    @Test
    fun shortOrMissingSeedFallsBackToAPlainStart() {
        val dir = tmp.newFolder("drafts")
        // Short seed: no start failure, seed untouched, plain recording.
        val short = tmp.newFile("short.wav")
        short.writeBytes(ByteArray(10))
        val writer = newWriter(ScriptedMic())
        assertTrue(writer.startSeeded("session-short", dir, short))
        assertTrue(short.exists())
        awaitTrue { writer.elapsedMs() >= 50 }
        writer.stop()
        // Missing seed: same plain-start fallback.
        val writer2 = newWriter(ScriptedMic())
        assertTrue(writer2.startSeeded("session-missing", dir, File(dir, "nope.wav")))
        awaitTrue { writer2.elapsedMs() >= 50 }
        writer2.stop()
    }

    @Test
    fun orphanScanSkipsTheLiveSessionAndSorts() {
        val dir = tmp.newFolder("drafts")
        File(dir, "b.wav").writeBytes(byteArrayOf(1))
        File(dir, "a.wav").writeBytes(byteArrayOf(1))
        File(dir, "notes.txt").writeText("not a draft")
        assertEquals(
            listOf("a.wav", "b.wav"),
            StreamingWavWriter.findOrphanedDrafts(dir).map { it.name },
        )
        assertEquals(
            listOf("b.wav"),
            StreamingWavWriter.findOrphanedDrafts(dir, activeSessionId = "a")
                .map { it.name },
        )
    }
}