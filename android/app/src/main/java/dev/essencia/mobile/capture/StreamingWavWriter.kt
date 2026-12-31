package dev.essencia.mobile.capture

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Crash-safe streaming WAV writer for meeting drafts (ADR-0111 Phase 1
 * Slice B). Streams 16 kHz mono PCM16 from an [AudioInputSource] straight
 * into `filesDir/meeting_drafts/<sessionId>.wav` through a
 * [RandomAccessFile]: the reader thread appends PCM bytes and patches the
 * RIFF/data header sizes every [HEADER_FLUSH_MS] (5 s) and on every
 * pause/stop, so a killed process leaves a draft that
 * [repairDraftHeaderIfNeeded] recovers. Highlight markers append
 * `[MM:SS] label` lines to the `<sessionId>.markers.txt` sidecar; the
 * in-memory marker list is the source of truth and the sidecar is the
 * write-through copy the recovery path reads.
 *
 * Paused samples are read and discarded: `elapsedMs` counts only bytes
 * actually written (byte-accurate), and `inputLevel` reports `0f` while
 * paused. The OS seam ([AudioInputSource], factory injection) keeps the
 * whole start/pause/stop path JVM-testable without Robolectric.
 */
class StreamingWavWriter internal constructor(
    /** Live mic-permission check, re-evaluated on every start. */
    private val hasRecordingPermission: () -> Boolean,
    /** Creates the input source when a start begins; throws when the
     *  mic is unusable — start reports false. */
    private val inputFactory: () -> AudioInputSource,
) {

    constructor(context: Context) : this(
        hasRecordingPermission = context.applicationContext.let { app ->
            {
                ContextCompat.checkSelfPermission(
                    app,
                    Manifest.permission.RECORD_AUDIO,
                ) == PackageManager.PERMISSION_GRANTED
            }
        },
        inputFactory = context.applicationContext.let { app ->
            { AudioRecordInputSource(app) }
        },
    )

    /** Guards start/pause/resume/addMarker/stop/discard together, like
     *  [VoiceRecorder.lock]: a concurrent pause during a start must never
     *  see half-published fields. */
    private val lock = Any()

    private val recording = AtomicBoolean(false)
    private val paused = AtomicBoolean(false)
    private val dataBytes = AtomicLong(0)
    private var nextFlushBytes = 0L

    // Marker list guarded by [lock]; the sidecar write-through copy
    // mirrors it for the crash-recovery path.
    private val markerList = mutableListOf<MeetingMarker>()

    @Volatile
    private var levelInternal: Float = 0f

    private var input: AudioInputSource? = null
    private var thread: Thread? = null
    private var raf: RandomAccessFile? = null
    private var currentFile: File? = null
    private var sidecarFile: File? = null

    /** Owner callback for an unexpected mid-session mic fault (EOF or a
      *  throw while recording): the writer patches the header, drops the
      *  recording flag once, and invokes this so the service can release
      *  the wake lock, surface an honest error, and refresh. Cleared on
      *  [stop] — a deliberate stop never fires it. */
    private var unexpectedStop: (() -> Unit)? = null

    val isRecording: Boolean get() = recording.get()
    val isPaused: Boolean get() = paused.get()

    /** Live normalised RMS level of the latest buffer; `0f` while paused
     *  (the meter never lights for discarded samples). */
    val inputLevel: Float get() = levelInternal

    /** Byte-accurate recorded duration: written bytes only, so paused
     *  time never counts. */
    fun elapsedMs(): Long = (dataBytes.get() * 1_000L) / (VOICE_SAMPLE_RATE * 2)

    fun file(): File? = currentFile
    fun sidecarFile(): File? = sidecarFile

    /** Starts recording into `dir/<sessionId>.wav` + sidecar; false when
     *  the mic cannot start. Every failure path after file creation
     *  deletes the draft, so a failed start never leaks an orphan.
      *  [onUnexpectedStop] (optional) fires exactly once when the mic
      *  dies mid-session (EOF or a throw) — see [handleUnexpectedMicStop]. */
    fun start(
        sessionId: String,
        dir: File,
        onUnexpectedStop: (() -> Unit)? = null,
    ): Boolean = synchronized(lock) {
        unexpectedStop = onUnexpectedStop
        startSession(sessionId, dir, null)
    }

    /**
     * Starts recording with audio already on disk (ADR-0111 fast entry):
     * [seedWav] must be a readable RIFF/WAVE with a `data` subchunk, so
     * the PCM past that subchunk — a fixed 44-byte offset would misread
     * seeds carrying LIST/JUNK/bext chunks — seeds the draft, the byte
     * counter starts there (elapsed time runs seamlessly from the seed's
     * duration), the header patches immediately, and the seed is deleted
     * once the copy lands. A missing, non-RIFF, or data-less seed falls
     * back to a plain [start] — the entry point never fails on a bad seed.
     */
    fun startSeeded(
        sessionId: String,
        dir: File,
        seedWav: File?,
        onUnexpectedStop: (() -> Unit)? = null,
    ): Boolean =
        synchronized(lock) {
            unexpectedStop = onUnexpectedStop
            // Fallback keeps the owner callback: a bad seed must not
            // silently cost the session its mid-session fault notice.
            val seed = readSeedPcm(seedWav)
                ?: return@synchronized start(sessionId, dir, onUnexpectedStop)
            val started = startSession(sessionId, dir, seed)
            // Only a started session consumes the seed: a failed start
            // leaves the caller's file untouched so it can retry.
            if (started) {
                runCatching { seedWav?.delete() }
            }
            started
        }

    /** The shared start path. [seed] (null = none) is written before the
      *  reader thread starts, so live mic audio appends after it. */
    private fun startSession(sessionId: String, dir: File, seed: ByteArray?): Boolean {
        if (recording.get()) return false
        if (!hasRecordingPermission()) return false
        val source = try {
            inputFactory()
        } catch (e: Exception) {
            return false
        }
        if (!source.isReady) {
            source.release()
            return false
        }
        dir.mkdirs()
        val file = File(dir, "$sessionId.wav")
        val sidecar = File(dir, "$sessionId.markers.txt")
        val stream = try {
            RandomAccessFile(file, "rw").apply {
                setLength(0)
                write(wavHeader(VOICE_SAMPLE_RATE, 0))
                if (seed != null && seed.isNotEmpty()) {
                    seek(DATA_START_BYTES)
                    write(seed)
                }
            }
        } catch (e: Exception) {
            source.release()
            runCatching { file.delete() }
            return false
        }
        runCatching { sidecar.writeText("") }
        input = source
        raf = stream
        currentFile = file
        sidecarFile = sidecar
        markerList.clear()
        val seededBytes = seed?.size?.toLong() ?: 0L
        dataBytes.set(seededBytes)
        nextFlushBytes = seededBytes + HEADER_FLUSH_BYTES
        // Patch the sizes for the seeded bytes now: a kill before the
        // first 5 s flush still leaves a valid, complete draft.
        flushHeader(seededBytes)
        paused.set(false)
        recording.set(true)
        levelInternal = 0f
        try {
            source.startRecording()
        } catch (e: Exception) {
            stopInternal()
            return false
        }
        if (!source.isRecordingLive) {
            stopInternal()
            return false
        }
        thread = Thread { readerLoop(source) }.apply {
            isDaemon = true
            start()
        }
        return true
    }

    /** PCM bytes past the seed's `data` subchunk, or null when [seedWav]
      *  is null, missing, not a regular file, not a RIFF/WAVE, or carries
      *  no `data` subchunk — the subchunk walk resolves non-44-byte
      *  headers (LIST/JUNK/bext chunks) instead of assuming a fixed 44.
      *  A short read returns what landed (the seed can shrink mid-copy). */
    private fun readSeedPcm(seedWav: File?): ByteArray? {
        val seed = seedWav ?: return null
        if (!seed.isFile) return null
        return runCatching {
            RandomAccessFile(seed, "r").use { raf ->
                val fileSize = raf.length()
                val dataOffset = findWavDataChunkOffset(raf, fileSize)
                    ?: return@use null
                val dataStart = dataOffset + CHUNK_HEADER_BYTES
                val size = (fileSize - dataStart).coerceAtLeast(0L)
                val bytes = ByteArray(size.toInt())
                raf.seek(dataStart)
                var read = 0
                while (read < bytes.size) {
                    val count = raf.read(bytes, read, bytes.size - read)
                    if (count <= 0) break
                    read += count
                }
                if (read == bytes.size) bytes else bytes.copyOf(read)
            }
        }.getOrNull()
    }

    /** Reader thread: read PCM16, write bytes, flush the header at the
     *  5 s threshold and on the pause edge. A framework fault (negative
     *  code or a throw) while recording exits once through
     *  [handleUnexpectedMicStop]; a deliberate [stop] ends the loop via
     *  the [recording] flag and never fires the owner callback. */
    private fun readerLoop(source: AudioInputSource) {
        val buffer = ShortArray(1024)
        val bytes = ByteArray(2048)
        var wasPaused = false
        while (recording.get()) {
            val read = runCatching { source.read(buffer, 0, buffer.size) }
                .getOrDefault(-1)
            if (read < 0) {
                handleUnexpectedMicStop()
                return
            }
            if (read == 0) continue
            val nowPaused = paused.get()
            if (nowPaused && !wasPaused) {
                // Pause edge: flush what is on disk, then light nothing.
                flushHeader(dataBytes.get())
                wasPaused = true
                levelInternal = 0f
            }
            if (nowPaused) {
                // Discard paused samples — elapsed time counts bytes only.
                continue
            }
            wasPaused = false
            levelInternal = frameRmsLevel(buffer, read)
            for (i in 0 until read) {
                val sample = buffer[i].toInt()
                bytes[i * 2] = (sample and 0xff).toByte()
                bytes[i * 2 + 1] = ((sample shr 8) and 0xff).toByte()
            }
            val stream = raf ?: break
            try {
                stream.seek(DATA_START_BYTES + dataBytes.get())
                stream.write(bytes, 0, read * 2)
            } catch (e: Exception) {
                handleUnexpectedMicStop()
                return
            }
            val total = dataBytes.addAndGet((read * 2).toLong())
            if (total >= nextFlushBytes) {
                flushHeader(total)
                nextFlushBytes = total + HEADER_FLUSH_BYTES
            }
        }
    }

    /** An unexpected mic fault (EOF or a throw) while recording: patch
      *  the header so the partial draft stays playable, drop the
      *  recording flag exactly once, release the mic and the stream, and
      *  notify the owner. A deliberate [stop] wins the race (it clears
      *  [recording] first), so the callback never fires for a user-initiated
      *  stop. The teardown runs under [lock] so a concurrent start/stop
      *  never sees half-cleared fields; the callback fires after the lock
      *  is released, because the owner re-enters this writer's paths. */
    private fun handleUnexpectedMicStop() {
        if (!recording.getAndSet(false)) return
        val owner = synchronized(lock) {
            flushHeader(dataBytes.get())
            paused.set(false)
            levelInternal = 0f
            // A fault ends the session exactly like a stop: close the
            // stream and release the mic now, so a dead mic never holds an
            // AudioRecord or a file handle until the user taps Stop.
            val stream = raf
            raf = null
            if (stream != null) runCatching { stream.close() }
            val source = input
            input = null
            thread = null
            val callback = unexpectedStop
            unexpectedStop = null
            if (source != null) {
                runCatching { source.stop() }
                runCatching { source.release() }
            }
            callback
        }
        runCatching { owner?.invoke() }
    }

    /** Patch RIFF (offset 4) and data (offset 40) sizes for [size] bytes
     *  of PCM. The reader thread calls it on the pause edge and at the
     *  5 s threshold; [startSession] calls it once before the reader
     *  starts (seeded bytes), and [stop] after the join, before closing. */
    private fun flushHeader(size: Long) {
        val header = wavHeader(VOICE_SAMPLE_RATE, size.toInt())
        val stream = raf ?: return
        runCatching {
            stream.seek(4)
            stream.write(header, 4, 4)
            stream.seek(40)
            stream.write(header, 40, 4)
        }
    }

    /** Pause: the reader flushes the header on the next sample and stops
     *  writing until [resume]. Idempotent. */
    fun pause() = synchronized(lock) { paused.set(true) }

    /** Resume writing after [pause]. Idempotent. */
    fun resume() = synchronized(lock) { paused.set(false) }

    /** Append a marker at the current elapsed time and mirror the line
     *  into the sidecar. Returns the marker, or null when no session
     *  is active or the formatted second is already marked. */
    fun addMarker(label: String): MeetingMarker? = synchronized(lock) {
        if (sidecarFile == null) return null
        val nowMs = elapsedMs()
        val stamp = formatMeetingTimestamp(nowMs)
        if (markerList.any { formatMeetingTimestamp(it.timestampMs) == stamp }) {
            return null
        }
        val marker = MeetingMarker(
            id = "m${markerList.size}",
            timestampMs = nowMs,
            label = label.trim(),
        )
        markerList += marker
        rewriteSidecar()
        marker
    }

    /** Relabel a marker by id and rewrite the sidecar; false when the id
     *  is unknown (a stale inline edit after a marker list change). */
    fun editMarkerLabel(id: String, label: String): Boolean = synchronized(lock) {
        val index = markerList.indexOfFirst { it.id == id }
        if (index < 0) return false
        markerList[index] = markerList[index].copy(label = label.trim())
        rewriteSidecar()
        true
    }

    /** The in-memory marker list (source of truth; sidecar-independent). */
    fun markers(): List<MeetingMarker> = synchronized(lock) { markerList.toList() }

    private fun rewriteSidecar() {
        val sidecar = sidecarFile ?: return
        val body = formatMarkersBody(markerList)
        runCatching { sidecar.writeText(if (body.isEmpty()) "" else "$body\n") }
    }

    /** Stops, patches the header for the final byte count, returns the
     *  duration in ms. Keeps the draft file on disk (Save/Discard own the
     *  cleanup). Idempotent; safe from any partial-start state. */
    fun stop(): Long = synchronized(lock) {
        val wasRecording = recording.getAndSet(false)
        paused.set(false)
        // Stop the input BEFORE the join: read() returns as soon as the
        // mic stops, so the reader ends within the join and every byte it
        // wrote is counted before the final header patch.
        try {
            input?.stop()
        } catch (e: Exception) {
            // Never started (or already stopped/dead): release below is
            // the cleanup that matters.
        }
        val recThread = thread
        if (recThread !== Thread.currentThread()) {
            try {
                recThread?.join(2_000)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        thread = null
        val total = dataBytes.get()
        flushHeader(total)
        try {
            raf?.close()
        } catch (e: Exception) {
            // A truncated tail is preferable to losing the whole draft.
        }
        raf = null
        try {
            input?.release()
        } catch (e: Exception) {
            // Already released.
        }
        input = null
        levelInternal = 0f
        // A deliberate stop never fires the unexpected-stop callback
        // (recording is already false, so the handler is a no-op).
        unexpectedStop = null
        return if (wasRecording) {
            (total * 1_000L) / (VOICE_SAMPLE_RATE * 2)
        } else {
            0L
        }
    }

    /** Stops and deletes the draft + sidecar (Discard). Idempotent. */
    fun discard() {
        val (file, sidecar) = synchronized(lock) {
            stop()
            val f = currentFile
            val s = sidecarFile
            currentFile = null
            sidecarFile = null
            f to s
        }
        file?.let { runCatching { it.delete() } }
        sidecar?.let { runCatching { it.delete() } }
    }

    /** Abandons a partially-started recording (caller holds [lock]):
     *  releases the mic and stream AND deletes the never-recorded draft
     *  so filesDir/meeting_drafts cannot leak. */
    private fun stopInternal() {
        recording.set(false)
        paused.set(false)
        levelInternal = 0f
        try {
            input?.stop()
        } catch (e: Exception) {
            // Not started yet; releasing below is enough.
        }
        try {
            input?.release()
        } catch (e: Exception) {
            // Already released.
        }
        input = null
        try {
            raf?.close()
        } catch (e: Exception) {
            // Already closed.
        }
        raf = null
        currentFile?.let { runCatching { it.delete() } }
        currentFile = null
        sidecarFile?.let { runCatching { it.delete() } }
        sidecarFile = null
        thread = null
    }

    companion object {
        /** Header flush period: every 5 s of PCM (160 000 bytes). */
        private const val HEADER_FLUSH_MS = 5_000L
        private val HEADER_FLUSH_BYTES =
            HEADER_FLUSH_MS / 1_000L * VOICE_SAMPLE_RATE * 2L

        /** PCM data starts after the 44-byte canonical header. */
        private const val DATA_START_BYTES = 44L

        /** RIFF subchunks start after the 12-byte container header
          *  ("RIFF" + size + "WAVE"); also the walk's minimum file size. */
        private const val RIFF_SUBCHUNK_START = 12L

        /** Bytes in a RIFF subchunk header (4-byte fourcc + 4-byte size). */
        private const val CHUNK_HEADER_BYTES = 8L

        private val RIFF_MAGIC = "RIFF".encodeToByteArray()
        private val WAVE_MAGIC = "WAVE".encodeToByteArray()
        private val DATA_MAGIC = "data".encodeToByteArray()

        /** Draft directory under [base] (filesDir): `meeting_drafts/`. */
        fun draftsDir(base: File): File = File(base, "meeting_drafts")

        /** Every draft `.wav` in [dir] except the live [activeSessionId]
         *  session — the recovery scan the scaffold runs on workspace
         *  open. Sorted by name so repeated scans keep a stable order. */
        fun findOrphanedDrafts(dir: File, activeSessionId: String? = null): List<File> =
            (dir.listFiles()?.toList() ?: emptyList())
                .filter { it.isFile && it.name.endsWith(".wav") }
                .filter { activeSessionId == null || it.name != "$activeSessionId.wav" }
                .sortedBy { it.name }

        /**
         * Repair a crash-stranded draft: walk the RIFF subchunks (a file
         * may carry LIST/JUNK/bext chunks before `data`), patch the RIFF
         * size (offset 4) and the `data` chunk size (data header + 4) to
         * the bytes actually on disk — but only when they differ — and
         * return the repaired duration in ms. Idempotent; a non-RIFF/WAVE
         * file, a missing or empty `data` chunk, or a header-only file
         * reports 0 and stays untouched.
         */
        fun repairDraftHeaderIfNeeded(file: File): Long {
            val size = file.length()
            if (size <= DATA_START_BYTES) return 0L
            val dataSize = runCatching {
                RandomAccessFile(file, "rw").use { raf ->
                    val dataOffset = findWavDataChunkOffset(raf, size)
                        ?: return@use null
                    val data = size - dataOffset - CHUNK_HEADER_BYTES
                    if (data <= 0L) return@use null // empty data chunk
                    val riffSize = size - 8L // RIFF size = file size - 8
                    raf.seek(4)
                    val currentRiff = intLe(raf).toLong() and 0xffffffffL
                    raf.seek(dataOffset + 4)
                    val currentData = intLe(raf).toLong() and 0xffffffffL
                    if (currentRiff != riffSize || currentData != data) {
                        raf.seek(4)
                        writeIntLe(raf, riffSize)
                        raf.seek(dataOffset + 4)
                        writeIntLe(raf, data)
                    }
                    data
                }
            }.getOrNull() ?: return 0L
            return durationMs(dataSize)
        }

        /**
         * Walks the RIFF subchunks of an open [raf] and returns the offset
         * of the `data` subchunk header — the position of the "data"
         * fourcc — or null when the file is not a RIFF/WAVE container or
         * carries no `data` subchunk. Subchunks start at offset 12, sizes
         * are unsigned 32-bit little-endian, and each chunk advances to
         * the next 2-byte word boundary (RIFF pads odd-sized payloads).
         * The match is on the fourcc alone, so a stale `data` size field
         * (the crash-stranded case) never hides the chunk; a chunk that
         * claims to run past EOF ends the walk as corrupt.
         */
        private fun findWavDataChunkOffset(
            raf: RandomAccessFile,
            fileSize: Long,
        ): Long? {
            if (fileSize < RIFF_SUBCHUNK_START) return null
            val magic = ByteArray(4)
            raf.seek(0)
            if (raf.read(magic) != magic.size || !magic.contentEquals(RIFF_MAGIC)) {
                return null
            }
            raf.seek(8)
            if (raf.read(magic) != magic.size || !magic.contentEquals(WAVE_MAGIC)) {
                return null
            }
            var offset = RIFF_SUBCHUNK_START
            while (fileSize - offset >= CHUNK_HEADER_BYTES) {
                raf.seek(offset)
                val id = ByteArray(4)
                if (raf.read(id) != id.size) return null
                if (id.contentEquals(DATA_MAGIC)) return offset
                val size = intLe(raf).toLong() and 0xffffffffL
                // Long arithmetic: offset + 8 + size cannot overflow, and
                // a payload past EOF means the chunk (or file) is truncated.
                var next = offset + CHUNK_HEADER_BYTES + size
                if (next > fileSize) return null
                if (next and 1L == 1L) next += 1 // RIFF word-alignment pad
                if (next > fileSize) return null
                offset = next
            }
            return null
        }

        /** Writes [value] as a little-endian Int32 at the current
          *  [RandomAccessFile] position. */
        private fun writeIntLe(raf: RandomAccessFile, value: Long) {
            raf.write(
                byteArrayOf(
                    (value and 0xff).toByte(),
                    ((value shr 8) and 0xff).toByte(),
                    ((value shr 16) and 0xff).toByte(),
                    ((value shr 24) and 0xff).toByte(),
                ),
            )
        }

        /** Little-endian Int32 at the current [RandomAccessFile] position. */
        private fun intLe(raf: RandomAccessFile): Int =
            (raf.read().toInt() and 0xff) or
                ((raf.read().toInt() and 0xff) shl 8) or
                ((raf.read().toInt() and 0xff) shl 16) or
                ((raf.read().toInt() and 0xff) shl 24)

        private fun durationMs(dataBytes: Long): Long =
            (dataBytes * 1_000L) / (VOICE_SAMPLE_RATE * 2)
    }
}