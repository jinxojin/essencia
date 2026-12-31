package dev.essencia.mobile.capture

import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Strict JVM fake for the [AudioInputSource] seam: fills every read
 *  with a fixed non-zero sample (so the meter and byte counts are
 *  meaningful), dies after [readsUntilDead] successful reads like a
 *  closed framework object, can refuse to init at all, and counts its
 *  teardown calls so a test can prove the writer really released it. */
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

    /** Teardown calls, in order: [stop] then [release]. */
    var stopCalls = 0
        private set
    var releaseCalls = 0
        private set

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
        stopCalls++
        live = false
        isRecordingLive = false
    }

    override fun release() {
        releaseCalls++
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

/** Little-endian Int32 bytes. */
private fun intLeBytes(value: Long): ByteArray = byteArrayOf(
    (value and 0xff).toByte(),
    ((value shr 8) and 0xff).toByte(),
    ((value shr 16) and 0xff).toByte(),
    ((value shr 24) and 0xff).toByte(),
)

/** A RIFF subchunk: fourcc + unsigned size + payload, plus the one pad
 *  byte RIFF appends after odd-sized payloads (word alignment). */
private fun riffChunk(id: String, payload: ByteArray): ByteArray {
    val pad = if (payload.size % 2 == 1) byteArrayOf(0) else byteArrayOf()
    return id.encodeToByteArray() + intLeBytes(payload.size.toLong()) + payload + pad
}

/** The canonical 16-byte PCM fmt chunk; contents stay zeroed (the
 *  subchunk walk and the header repair never parse fmt). */
private fun fmtChunk(): ByteArray =
    "fmt ".encodeToByteArray() + intLeBytes(16) + ByteArray(16)

/** Wraps [chunks] in a RIFF/WAVE container. [riffSize] null = the correct
 *  size (file size minus the 8-byte RIFF prefix); an explicit value
 *  simulates the stale header a killed process leaves behind. */
private fun riffWave(chunks: ByteArray, riffSize: Long? = null): ByteArray =
    "RIFF".encodeToByteArray() + intLeBytes(riffSize ?: (chunks.size + 4L)) +
        "WAVE".encodeToByteArray() + chunks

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
        // crossing of the 160 000-byte flush threshold, then the mic
        // dies — the EOF drops the recording flag (no callback here).
        val mic = ScriptedMic(readsUntilDead = 79)
        val writer = newWriter(mic)
        assertTrue(writer.start("session-a", dir))
        awaitTrue { writer.elapsedMs() >= 5_000 }
        // The dead mic's EOF settles before the deliberate stop, so the
        // stop outcome is deterministic (byte-accurate stop duration is
        // covered by pauseDiscardsSamplesAndCountsBytesOnly).
        awaitTrue { !writer.isRecording }
        val file = writer.file()!!
        val dataSize = intLeAt(file, 40)
        assertEquals(161_792, dataSize)
        assertEquals(36 + 161_792, intLeAt(file, 4))
        val duration = writer.stop()
        assertEquals(0L, duration)
        assertEquals(44 + 161_792, file.length())
    }

    @Test
    fun unexpectedMicEofFlushesHeaderAndFiresCallbackOnce() {
        val dir = tmp.newFolder("drafts-eof")
        var fires = 0
        // 3 reads x 1024 samples x 2 bytes = 6 144 bytes, then dead.
        val mic = ScriptedMic(readsUntilDead = 3)
        val writer = newWriter(mic)
        assertTrue(writer.start("session-eof", dir) { fires++ })
        // The fault fires the owner callback exactly once; the header is
        // patched to the bytes on disk before the callback runs.
        awaitTrue { fires == 1 }
        assertFalse(writer.isRecording)
        assertEquals(0f, writer.inputLevel)
        val file = writer.file()!!
        assertEquals(6_144, intLeAt(file, 40))
        assertEquals(44L + 6_144, file.length())
        // A deliberate stop after the fault never double-fires.
        writer.stop()
        assertEquals(1, fires)
    }

    @Test
    fun unexpectedMicFaultReleasesTheMicAndKeepsTheDraft() {
        val dir = tmp.newFolder("drafts-fault-teardown")
        var fires = 0
        // 3 reads x 1024 samples x 2 bytes = 6 144 bytes, then dead.
        val mic = ScriptedMic(readsUntilDead = 3)
        val writer = newWriter(mic)
        assertTrue(writer.start("session-fault", dir) { fires++ })
        // The fault tears the session down where it happens: the mic is
        // stopped and released (a dead AudioRecord is never left held
        // until the user taps Stop) and the stream is closed after the
        // header patch, so the partial draft stays playable. Both happen
        // before the owner callback, so the callback is the last signal.
        awaitTrue { fires == 1 }
        assertTrue("mic stopped: ${mic.stopCalls}", mic.stopCalls >= 1)
        assertTrue("mic released: ${mic.releaseCalls}", mic.releaseCalls >= 1)
        assertFalse(writer.isRecording)
        assertEquals(0f, writer.inputLevel)
        val file = writer.file()!!
        assertEquals(6_144, intLeAt(file, 40))
        assertEquals(44L + 6_144, file.length())
        // A deliberate stop after the fault never double-fires and never
        // re-touches the closed stream.
        writer.stop()
        assertEquals(1, fires)
        assertEquals(44L + 6_144, file.length())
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
    fun duplicateSecondMarkerWhilePausedIsIgnored() {
        val dir = tmp.newFolder("drafts-dup")
        val writer = newWriter(ScriptedMic())
        assertTrue(writer.start("session-dup", dir))
        awaitTrue { writer.elapsedMs() >= 1_000L }
        writer.pause()
        // Wait for any in-flight scripted read to stop advancing elapsedMs.
        awaitTrue {
            val firstRead = writer.elapsedMs()
            Thread.sleep(20)
            writer.elapsedMs() == firstRead
        }
        val sidecar = writer.sidecarFile()!!
        val first = writer.addMarker("")
        assertNotNull(first)
        val second = writer.addMarker("")
        assertNull(second)
        assertEquals(1, writer.markers().size)
        assertEquals(1, sidecar.readLines().count { it.isNotBlank() })
        writer.discard()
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
    fun intactListChunkWavRepairsWithoutTouchingBytes() {
        val file = tmp.newFile("list-intact.wav")
        val pcm = ByteArray(32_000) { 0x41 }
        // fmt + LIST + data, every size honest: the repair must report the
        // duration and rewrite nothing (byte-for-byte identical file).
        file.writeBytes(
            riffWave(
                fmtChunk() +
                    riffChunk("LIST", "INFO".encodeToByteArray() + ByteArray(4)) +
                    "data".encodeToByteArray() + intLeBytes(pcm.size.toLong()) + pcm,
            ),
        )
        val before = file.readBytes()
        assertEquals(1_000, StreamingWavWriter.repairDraftHeaderIfNeeded(file))
        assertArrayEquals(before, file.readBytes())
    }

    @Test
    fun staleListChunkWavRepatchesSizesAndKeepsTheListChunk() {
        val file = tmp.newFile("list-stale.wav")
        val pcm = ByteArray(32_000) { 0x42 }
        val listChunk = riffChunk("LIST", "adtl".encodeToByteArray() + ByteArray(4))
        // Killed mid-recording: the writer seeded the data size with 0 and
        // the RIFF size with 36, then the PCM landed behind the LIST chunk.
        file.writeBytes(
            riffWave(
                fmtChunk() + listChunk +
                    "data".encodeToByteArray() + intLeBytes(0) + pcm,
                riffSize = 36L,
            ),
        )
        val listBytes = file.readBytes().copyOfRange(36, 52)
        assertEquals(1_000, StreamingWavWriter.repairDraftHeaderIfNeeded(file))
        // RIFF size patched to file-minus-8, data size to the PCM on disk.
        assertEquals(32_052, intLeAt(file, 4))
        assertEquals(32_000, intLeAt(file, 56))
        // The LIST chunk survived the patch untouched.
        assertArrayEquals(listBytes, file.readBytes().copyOfRange(36, 52))
        // Idempotent: a second repair changes nothing.
        assertEquals(1_000, StreamingWavWriter.repairDraftHeaderIfNeeded(file))
        assertEquals(32_052, intLeAt(file, 4))
        assertEquals(32_000, intLeAt(file, 56))
        assertArrayEquals(listBytes, file.readBytes().copyOfRange(36, 52))
        // Truncated file: the data size claims more PCM than landed (a
        // copy cut short); the repair shrinks it to the bytes on disk.
        val truncated = tmp.newFile("list-truncated.wav")
        truncated.writeBytes(
            riffWave(
                fmtChunk() + listChunk +
                    "data".encodeToByteArray() + intLeBytes(64_000) + pcm,
                riffSize = 96_000L,
            ),
        )
        assertEquals(1_000, StreamingWavWriter.repairDraftHeaderIfNeeded(truncated))
        assertEquals(32_000, intLeAt(truncated, 56))
        assertEquals(32_052, intLeAt(truncated, 4))
    }

    @Test
    fun invalidRiffOrMissingDataChunkRepairsToZeroUntouched() {
        // Not RIFF at all.
        val junk = tmp.newFile("junk.wav")
        val junkBytes = ByteArray(200) { 0x7e }
        junk.writeBytes(junkBytes)
        assertEquals(0, StreamingWavWriter.repairDraftHeaderIfNeeded(junk))
        assertArrayEquals(junkBytes, junk.readBytes())
        // RIFF but not WAVE.
        val notWave = tmp.newFile("notwave.wav")
        val notWaveBytes = "RIFF".encodeToByteArray() + intLeBytes(192) +
            "AVI ".encodeToByteArray() + ByteArray(184)
        notWave.writeBytes(notWaveBytes)
        assertEquals(0, StreamingWavWriter.repairDraftHeaderIfNeeded(notWave))
        assertArrayEquals(notWaveBytes, notWave.readBytes())
        // Valid RIFF/WAVE with no data subchunk (fmt + LIST only).
        val noData = tmp.newFile("nodata.wav")
        val noDataBytes = riffWave(
            fmtChunk() + riffChunk("LIST", "adtl".encodeToByteArray() + ByteArray(4)),
        )
        noData.writeBytes(noDataBytes)
        assertEquals(0, StreamingWavWriter.repairDraftHeaderIfNeeded(noData))
        assertArrayEquals(noDataBytes, noData.readBytes())
        // Valid RIFF/WAVE whose data subchunk is empty (payload at EOF).
        val emptyData = tmp.newFile("emptydata.wav")
        val emptyDataBytes = riffWave(
            fmtChunk() +
                riffChunk("LIST", "adtl".encodeToByteArray() + ByteArray(4)) +
                "data".encodeToByteArray() + intLeBytes(0),
        )
        emptyData.writeBytes(emptyDataBytes)
        assertEquals(0, StreamingWavWriter.repairDraftHeaderIfNeeded(emptyData))
        assertArrayEquals(emptyDataBytes, emptyData.readBytes())
    }

    @Test
    fun seededStartReadsSeedPcmPastTheListChunk() {
        val dir = tmp.newFolder("drafts-list-seed")
        val seed = tmp.newFile("seed-list.wav")
        val pcm = ByteArray(32_000) { 0x51 }
        seed.writeBytes(
            riffWave(
                fmtChunk() +
                    riffChunk("LIST", "adtl".encodeToByteArray() + ByteArray(4)) +
                    "data".encodeToByteArray() + intLeBytes(pcm.size.toLong()) + pcm,
            ),
        )
        // The mic dies immediately: only seeded bytes can land in the draft.
        val writer = newWriter(ScriptedMic(readsUntilDead = 0))
        assertTrue(writer.startSeeded("session-list-seed", dir, seed))
        val file = writer.file()!!
        // The draft carries the canonical 44-byte header plus exactly the
        // seed's PCM — nothing from the LIST chunk or the seed's data
        // header (a fixed 44-byte read would misplace both).
        assertEquals(44 + 32_000, file.length())
        assertEquals(32_000, intLeAt(file, 40))
        assertEquals(36 + 32_000, intLeAt(file, 4))
        assertArrayEquals(pcm, file.readBytes().copyOfRange(44, 44 + 32_000))
        // Elapsed time runs from the seeded duration.
        assertTrue(writer.elapsedMs() >= 1_000)
        // The consumed seed is deleted only after a successful start.
        assertFalse(seed.exists())
        awaitTrue { !writer.isRecording }
        assertEquals(0L, writer.stop())
    }

    @Test
    fun seedWithoutDataChunkFallsBackToPlainStartAndIsKept() {
        val dir = tmp.newFolder("drafts-nodata-seed")
        val seed = tmp.newFile("seed-nodata.wav")
        // RIFF/WAVE with fmt + LIST but no data subchunk: nothing to seed.
        seed.writeBytes(
            riffWave(
                fmtChunk() + riffChunk("LIST", "adtl".encodeToByteArray() + ByteArray(4)),
            ),
        )
        val writer = newWriter(ScriptedMic())
        assertTrue(writer.startSeeded("session-nodata-seed", dir, seed))
        assertTrue("a data-less seed is never consumed", seed.exists())
        awaitTrue { writer.elapsedMs() >= 50 }
        writer.stop()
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
        // The dead mic's EOF settles first, so the deliberate stop is
        // deterministic (0 — the fault already dropped the flag).
        awaitTrue { !writer.isRecording }
        assertEquals(0L, writer.stop())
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
    fun seedFallbackStillForwardsTheUnexpectedStopCallback() {
        val dir = tmp.newFolder("drafts-seed-fallback")
        var fires = 0
        // Missing seed: the plain-start fallback keeps the caller's
        // callback, so a mid-session fault is still reported once.
        val mic = ScriptedMic(readsUntilDead = 2)
        val writer = newWriter(mic)
        assertTrue(
            writer.startSeeded("session-seed-fallback", dir, File(dir, "nope.wav")) { fires++ },
        )
        assertTrue(writer.file()?.isFile == true)
        // 2 reads x 2 048 bytes, then the dead mic fires the callback.
        awaitTrue { fires == 1 }
        assertTrue("mic released: ${mic.releaseCalls}", mic.releaseCalls >= 1)
        assertFalse(writer.isRecording)
        assertEquals(4_096, intLeAt(writer.file()!!, 40))
        writer.stop()
        assertEquals(1, fires)
        // A short seed takes the same path and is never consumed.
        val short = tmp.newFile("short-seed.wav")
        short.writeBytes(ByteArray(10))
        val mic2 = ScriptedMic(readsUntilDead = 0)
        var fires2 = 0
        val writer2 = newWriter(mic2)
        assertTrue(writer2.startSeeded("session-short-fallback", dir, short) { fires2++ })
        assertTrue(short.exists())
        awaitTrue { fires2 == 1 }
        assertTrue("mic released: ${mic2.releaseCalls}", mic2.releaseCalls >= 1)
        writer2.stop()
        assertEquals(1, fires2)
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