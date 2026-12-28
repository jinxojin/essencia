package dev.essencia.mobile.capture

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

/**
 * Normalised RMS loudness (`0.0..=1.0`, silence `0.0`) of the first
 * [count] PCM16 samples (ADR-0048, mirroring the desktop's live
 * meter semantics): sqrt(mean(square(sample / 32768))), clamped.
 */
fun frameRmsLevel(samples: ShortArray, count: Int): Float {
    if (count <= 0) return 0f
    var sumSq = 0.0
    for (i in 0 until count) {
        val s = samples[i].toDouble() / 32768.0
        sumSq += s * s
    }
    return sqrt(sumSq / count).toFloat().coerceIn(0f, 1f)
}

/** Recorder contract (ADR-0008 §7): 16 kHz mono PCM16 WAV. */
const val VOICE_SAMPLE_RATE = 16_000

/** Builds the canonical 44-byte WAV header for PCM16 mono audio. */
fun wavHeader(sampleRate: Int, dataSize: Int): ByteArray {
    val header = ByteArray(44)
    fun putAscii(at: Int, text: String) {
        text.encodeToByteArray().copyInto(header, at)
    }
    fun putIntLe(at: Int, value: Int) {
        header[at] = (value and 0xff).toByte()
        header[at + 1] = ((value shr 8) and 0xff).toByte()
        header[at + 2] = ((value shr 16) and 0xff).toByte()
        header[at + 3] = ((value shr 24) and 0xff).toByte()
    }
    fun putShortLe(at: Int, value: Int) {
        header[at] = (value and 0xff).toByte()
        header[at + 1] = ((value shr 8) and 0xff).toByte()
    }
    putAscii(0, "RIFF")
    putIntLe(4, 36 + dataSize)
    putAscii(8, "WAVE")
    putAscii(12, "fmt ")
    putIntLe(16, 16)
    putShortLe(20, 1) // PCM
    putShortLe(22, 1) // mono
    putIntLe(24, sampleRate)
    putIntLe(28, sampleRate * 2) // byte rate: 16-bit mono
    putShortLe(32, 2) // block align
    putShortLe(34, 16) // bits per sample
    putAscii(36, "data")
    putIntLe(40, dataSize)
    return header
}

/**
 * The OS seam around `AudioRecord` (ADR-0008 §7): the capture loop
 * talks to this instead of the framework class, so the reader-thread
 * teardown and error-exit behavior are JVM-testable with stateful
 * fakes — no Robolectric. [read] keeps AudioRecord's contract: a
 * sample count or a negative error code (-3 = `ERROR_DEAD_OBJECT`).
 */
internal interface AudioInputSource {

    /** True when the framework mic is initialized
     *  (`AudioRecord.STATE_INITIALIZED` — checked device-side, so
     *  JVM fakes never depend on framework constants). */
    val isReady: Boolean

    /** True while the framework reports active recording
     *  (`AudioRecord.RECORDSTATE_RECORDING`). */
    val isRecordingLive: Boolean

    /** May throw (uninitialized framework object); callers guard. */
    fun startRecording()

    /** Samples into [buf] at [off], up to [len]: count read, or a
     *  negative error code — never a spin on faults. */
    fun read(buf: ShortArray, off: Int, len: Int): Int

    /** May throw on a dead framework object; callers must survive. */
    fun stop()

    /** Idempotent framework release; framework never throws. */
    fun release()
}

/** Device default wrapping [AudioRecord] at the canonical contract
 *  with a double-sized buffer, exactly as before the seam. Throws
 *  (permission or unusable config) when the mic cannot start, which
 *  [VoiceRecorder.start] reports as a refused start. Internal (not
 *  private) so [StreamingWavWriter] reuses the same device default —
 *  one mic seam, two writers. */
internal class AudioRecordInputSource(context: Context) : AudioInputSource {
    private val record: AudioRecord

    init {
        // Explicit RECORD_AUDIO gate right before the framework calls
        // below (the check start() ran inline pre-seam): a revoked
        // permission must refuse the start, never crash it.
        if (
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            throw SecurityException("RECORD_AUDIO permission not granted")
        }
        val minBuffer = AudioRecord.getMinBufferSize(
            VOICE_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        require(minBuffer > 0) { "AudioRecord has no buffer for 16 kHz mono PCM16" }
        record = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            VOICE_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuffer * 2,
        )
    }

    override val isReady: Boolean
        get() = record.state == AudioRecord.STATE_INITIALIZED
    override val isRecordingLive: Boolean
        get() = record.recordingState == AudioRecord.RECORDSTATE_RECORDING
    override fun startRecording() = record.startRecording()
    override fun read(buf: ShortArray, off: Int, len: Int): Int = record.read(buf, off, len)
    override fun stop() = record.stop()
    override fun release() = record.release()
}

/**
 * Foreground voice recorder: streams an [AudioInputSource]'s PCM16
 * into a WAV file on disk (header sizes patched on stop). Runs only
 * between an explicit start and stop from the UI — no background
 * recording.
 */
class VoiceRecorder internal constructor(
    /** Live mic-permission check, re-evaluated on every start so a
     *  revocation between recordings is honoured. */
    private val hasRecordingPermission: () -> Boolean,
    /** Creates the input source when a start begins; throws when the
     *  mic is unusable — start reports false. */
    private val inputFactory: () -> AudioInputSource,
) {

    constructor(context: Context) : this(
        // Resolved once to the application context (never an Activity)
        // but evaluated per start(), like the pre-seam inline check.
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

    /** Guards [start]/[stop]/[stopInternal] together. The composer
     *  starts the recorder on a short-lived thread and stops it from
     *  dispose/onDestroy on another one, so the two can overlap;
     *  unsynchronized they interleaved (stop cleared fields a
     *  concurrent start was publishing), orphaning a recording
     *  thread and its .wav file. */
    private val lock = Any()

    private val recording = AtomicBoolean(false)
    private val dataBytes = AtomicLong(0)
    @Volatile private var startedAtMs: Long = 0

    private var input: AudioInputSource? = null
    private var thread: Thread? = null
    private var output: FileOutputStream? = null
    private var currentFile: File? = null

    val isRecording: Boolean get() = recording.get()

    /** The .wav this recorder is writing, or null when idle. The
      *  meeting-mode handoff (ADR-0111 fast entry) captures the path
      *  BEFORE [stop] clears the field, so the seed survives the
      *  handoff instead of being deleted with the composer. */
    fun currentFile(): File? = synchronized(lock) { currentFile }

    /** Live normalised RMS level of the latest buffer (`0.0` when
     *  idle) — drives the recording meter (ADR-0048). */
    @Volatile
    private var levelInternal: Float = 0f

    val inputLevel: Float get() = levelInternal

    fun elapsedMs(): Long =
        if (recording.get()) System.currentTimeMillis() - startedAtMs else 0L

    /** Starts recording into [file]; false when the mic cannot start.
     *  Runs under [lock] together with [stop]/[stopInternal]. Every
     *  failure path AFTER the .wav was created deletes it, so a
     *  failed start never leaves an orphan file in filesDir/audio. */
    fun start(file: File): Boolean = synchronized(lock) {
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
        file.parentFile?.mkdirs()
        val stream = try {
            FileOutputStream(file).apply {
                write(wavHeader(VOICE_SAMPLE_RATE, 0))
            }
        } catch (e: Exception) {
            source.release()
            // FileOutputStream creates the file even when the header
            // write fails — a start that never began must not leak it.
            runCatching { file.delete() }
            return false
        }
        input = source
        output = stream
        currentFile = file
        dataBytes.set(0)
        recording.set(true)
        startedAtMs = System.currentTimeMillis()
        try {
            source.startRecording()
        } catch (e: Exception) {
            stopInternal()
            return false
        }
        if (!source.isRecordingLive) {
            // stopInternal releases mic + stream and deletes the
            // abandoned .wav (caller holds [lock] via this block).
            stopInternal()
            return false
        }
        levelInternal = 0f
        thread = Thread {
            val buffer = ShortArray(1024)
            val bytes = ByteArray(2048)
            while (recording.get()) {
                // A framework fault surfaces as a negative read code
                // (-3 = dead object) OR a throw: both exit the loop
                // ONCE. The pre-seam bare call let a dead AudioRecord
                // throw inside the thread and spin it on the stale
                // recording flag until stop() — never more here.
                val read = runCatching { source.read(buffer, 0, buffer.size) }
                    .getOrDefault(-1)
                if (read < 0) break
                if (read == 0) continue
                levelInternal = frameRmsLevel(buffer, read)
                for (i in 0 until read) {
                    val sample = buffer[i].toInt()
                    bytes[i * 2] = (sample and 0xff).toByte()
                    bytes[i * 2 + 1] = ((sample shr 8) and 0xff).toByte()
                }
                try {
                    stream.write(bytes, 0, read * 2)
                    dataBytes.addAndGet((read * 2).toLong())
                } catch (e: Exception) {
                    break
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
        true
    }

    /** Stops, patches the WAV header, returns the duration in ms.
     *  Idempotent and safe from any partial-start state: a failed
     *  start (recorder created but never recording) or a second
     *  stop must clean up without throwing. Runs under [lock]: a
     *  concurrent start cannot publish half-set fields while this
     *  teardown reads them. */
    fun stop(): Long = synchronized(lock) {
        val wasRecording = recording.getAndSet(false)
        // Stop the input source BEFORE the join: read() returns as
        // soon as the mic stops, so the capture thread ends within
        // the join and every byte it wrote is counted before the
        // header patch. Joining first could burn the whole timeout on
        // a blocked read and then close the stream while the thread
        // was still writing to it.
        try {
            input?.stop()
        } catch (e: Exception) {
            // Never started (or already stopped/dead): release below
            // is the cleanup that matters; a throw here used to crash
            // the caller out of stop() entirely.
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
        val dataSize = dataBytes.get().toInt()
        try {
            output?.flush()
            output?.close()
        } catch (e: Exception) {
            // Header patch below still attempts; a truncated tail is
            // preferable to losing the whole memo silently — the
            // duration reflects bytes actually written.
        }
        output = null
        val file = currentFile
        if (wasRecording && file != null) {
            try {
                RandomAccessFile(file, "rw").use { raf ->
                    raf.seek(4)
                    raf.write(wavHeader(VOICE_SAMPLE_RATE, dataSize), 4, 4)
                    raf.seek(40)
                    raf.write(wavHeader(VOICE_SAMPLE_RATE, dataSize), 40, 4)
                }
            } catch (e: Exception) {
                // Sizes stay 0 in the header; the speech reader
                // tolerates trailing bytes but duration honesty wins:
                // surface via a zero data size is worse, so log-free
                // best effort stands.
            }
        }
        try {
            input?.release()
        } catch (e: Exception) {
            // Already released.
        }
        input = null
        currentFile = null
        levelInternal = 0f
        return if (wasRecording) {
            (dataSize.toLong() * 1_000L) / (VOICE_SAMPLE_RATE * 2)
        } else {
            0L
        }
    }

    /** Abandons a partially-started recording (caller must hold
     *  [lock]): releases the mic and stream AND deletes the
     *  never-recorded .wav so filesDir/audio cannot leak. */
    private fun stopInternal() {
        recording.set(false)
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
            output?.close()
        } catch (e: Exception) {
            // Already closed; nothing to surface during cleanup.
        }
        output = null
        currentFile?.let { runCatching { it.delete() } }
        currentFile = null
        thread = null
    }
}

/** Deletes a recorded .wav that never became a capture — cancel,
 *  mode switch, failed save, or a start that completed after the
 *  composer was already disposed. A submitted recording belongs to
 *  the saved capture's `audio_path` and must stay. Idempotent. */
internal fun deleteUnsubmittedRecording(file: File?, submitted: Boolean): Boolean {
    if (submitted || file == null) return false
    return runCatching { file.delete() }.getOrDefault(false)
}
