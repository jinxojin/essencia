package dev.essencia.mobile.capture

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.OpenableColumns
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Maximum external audio file size accepted for import (256 MiB). */
const val MAX_AUDIO_IMPORT_BYTES: Long = 256L * 1024L * 1024L

/** Canonical sample rate for imported tape WAVs (matches VoiceRecorder/StreamingWavWriter). */
const val CANONICAL_SAMPLE_RATE: Int = 16_000

private const val MAX_AUDIO_TITLE_CODE_POINTS: Int = 60
private const val DEFAULT_IMPORTED_AUDIO_TITLE: String = "Imported tape"
private const val WAV_HEADER_BYTES: Int = 44
private const val IO_BUFFER_BYTES: Int = 32 * 1024
private const val CODEC_TIMEOUT_US: Long = 10_000L

private const val ERROR_SIZE_LIMIT: String = "Audio file exceeds 256 MB limit."
private const val ERROR_UNREADABLE: String = "Could not read this audio file."

private const val WAV_FORMAT_PCM: Int = 1
private const val WAV_FORMAT_IEEE_FLOAT: Int = 3
private const val WAV_FORMAT_EXTENSIBLE: Int = 0xFFFE

private val WAV_SUBFORMAT_PCM = byteArrayOf(
    0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x10, 0x00,
    0x80.toByte(), 0x00, 0x00, 0xaa.toByte(), 0x00, 0x38, 0x9b.toByte(), 0x71,
)

private val WAV_SUBFORMAT_IEEE_FLOAT = byteArrayOf(
    0x03, 0x00, 0x00, 0x00, 0x00, 0x00, 0x10, 0x00,
    0x80.toByte(), 0x00, 0x00, 0xaa.toByte(), 0x00, 0x38, 0x9b.toByte(), 0x71,
)

private val TITLE_SEPARATOR_REGEX = Regex("[_\\-\\s]+")

/** Raised when an imported audio file exceeds bounds or cannot be decoded. */
class AudioImportException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/** Result of normalizing an imported audio file to canonical 16 kHz mono PCM16 WAV. */
data class ImportedAudioResult(
    val file: File,
    val durationMs: Long,
    val title: String,
)

/**
 * Derive a clean capture title from a display name or file path:
 * strips directory segments and final extension, normalizes underscores,
 * dashes, and repeated whitespace, caps at 60 Unicode code points using
 * [capCodePoints], and falls back to `"Imported tape"`.
 */
fun importedAudioTitle(displayName: String?): String {
    if (displayName.isNullOrBlank()) return DEFAULT_IMPORTED_AUDIO_TITLE
    val base = displayName
        .substringAfterLast('/')
        .substringAfterLast('\\')
        .trim()
    if (base.isEmpty()) return DEFAULT_IMPORTED_AUDIO_TITLE
    val dotIndex = base.lastIndexOf('.')
    val withoutExtension = if (dotIndex > 0) base.substring(0, dotIndex) else base
    val normalized = withoutExtension
        .replace(TITLE_SEPARATOR_REGEX, " ")
        .trim()
    if (normalized.isEmpty()) return DEFAULT_IMPORTED_AUDIO_TITLE
    return capCodePoints(normalized, MAX_AUDIO_TITLE_CODE_POINTS)
}

/** True iff [sizeBytes] is strictly positive and within [MAX_AUDIO_IMPORT_BYTES]. */
fun checkAudioImportSize(sizeBytes: Long): Boolean =
    sizeBytes in 1L..MAX_AUDIO_IMPORT_BYTES

/**
 * Downmix interleaved PCM16 samples to mono by averaging each frame across
 * [channels] channels with clamping to `[Short.MIN_VALUE, Short.MAX_VALUE]`.
 */
fun downmixPcm16ToMono(
    interleaved: ShortArray,
    count: Int,
    channels: Int,
): ShortArray {
    val safeCount = count.coerceIn(0, interleaved.size)
    if (safeCount == 0 || channels <= 0) return ShortArray(0)
    if (channels == 1) return interleaved.copyOf(safeCount)
    val frames = safeCount / channels
    if (frames == 0) return ShortArray(0)
    val out = ShortArray(frames)
    var src = 0
    for (frame in 0 until frames) {
        var sum = 0L
        for (ch in 0 until channels) {
            sum += interleaved[src++].toLong()
        }
        val avg = (sum / channels).coerceIn(
            Short.MIN_VALUE.toLong(),
            Short.MAX_VALUE.toLong(),
        )
        out[frame] = avg.toInt().toShort()
    }
    return out
}

/**
 * Streaming linear-interpolation resampler for mono PCM16 samples.
 * Tracks the fractional phase and last sample across chunk boundaries so
 * arbitrary buffer sizes produce a seamless output stream.
 */
class LinearPcmResampler(
    private val fromHz: Int,
    private val toHz: Int,
) {
    init {
        require(fromHz > 0) { "fromHz must be positive: $fromHz" }
        require(toHz > 0) { "toHz must be positive: $toHz" }
    }

    private val step: Double = fromHz.toDouble() / toHz.toDouble()
    private var prevSample: Short = 0
    private var hasPrev: Boolean = false
    private var phase: Double = 0.0

    fun process(samples: ShortArray, count: Int = samples.size): ShortArray {
        val safeCount = count.coerceIn(0, samples.size)
        if (safeCount == 0) return ShortArray(0)
        if (fromHz == toHz) return samples.copyOf(safeCount)

        val estimated = ((safeCount.toDouble() / step).toInt() + 2).coerceAtLeast(1)
        var out = ShortArray(estimated)
        var outSize = 0
        val lastIndex = (safeCount - 1).toDouble()

        while (phase <= lastIndex) {
            val sample: Short = if (phase < 0.0) {
                val base = if (hasPrev) prevSample.toDouble() else samples[0].toDouble()
                val frac = phase + 1.0
                val interpolated = base + (samples[0].toDouble() - base) * frac
                interpolated.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            } else {
                val idx = phase.toInt()
                val frac = phase - idx.toDouble()
                val s0 = samples[idx].toDouble()
                val s1 = if (idx + 1 < safeCount) samples[idx + 1].toDouble() else s0
                val interpolated = s0 + (s1 - s0) * frac
                interpolated.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
            if (outSize == out.size) {
                out = out.copyOf(out.size * 2)
            }
            out[outSize++] = sample
            phase += step
        }

        phase -= safeCount.toDouble()
        prevSample = samples[safeCount - 1]
        hasPrev = true
        return if (outSize == out.size) out else out.copyOf(outSize)
    }

    /** Emit any trailing samples implied by the final fractional phase when upsampling. */
    fun flush(): ShortArray {
        if (!hasPrev || fromHz == toHz || phase >= 0.0) return ShortArray(0)
        var out = ShortArray(4)
        var outSize = 0
        while (phase < 0.0) {
            if (outSize == out.size) {
                out = out.copyOf(out.size * 2)
            }
            out[outSize++] = prevSample
            phase += step
        }
        return if (outSize == out.size) out else out.copyOf(outSize)
    }
}

/**
 * Normalize a RIFF/WAVE PCM stream (8/16/24/32-bit int or 32-bit IEEE float,
 * any channel count and sample rate) straight into a canonical 16 kHz mono
 * PCM16 WAV file at [destFile].
 *
 * Writes through a sibling `.tmp` file, patches the 44-byte RIFF header on
 * close, atomically renames to [destFile], and deletes `.tmp` on any failure.
 */
fun normalizeWavStreamToCanonical(
    input: InputStream,
    destFile: File,
    maxInputBytes: Long = MAX_AUDIO_IMPORT_BYTES,
): ImportedAudioResult {
    destFile.parentFile?.mkdirs()
    val tmpFile = File(destFile.parentFile, "${destFile.name}.tmp")
    val buffered = BufferedInputStream(input, IO_BUFFER_BYTES)
    val counter = CountingInputStream(buffered, maxInputBytes)

    var success = false
    try {
        val header = ByteArray(12)
        readFullyOrThrow(counter, header, 12)
        if (!header.matchesFourCc(0, "RIFF") || !header.matchesFourCc(8, "WAVE")) {
            throw AudioImportException(ERROR_UNREADABLE)
        }

        var foundFmt = false
        var foundData = false
        var audioFormat = 0
        var channels = 0
        var sampleRate = 0
        var bitsPerSample = 0
        var dataSizeBytes = 0L

        val chunkHeader = ByteArray(8)
        while (!foundData) {
            if (!readExactOrEof(counter, chunkHeader, 8)) {
                throw AudioImportException(ERROR_UNREADABLE)
            }
            val chunkSize = readUInt32Le(chunkHeader, 4)
            when {
                chunkHeader.matchesFourCc(0, "fmt ") -> {
                    if (chunkSize < 16L || chunkSize > 1024L * 1024L) {
                        throw AudioImportException(ERROR_UNREADABLE)
                    }
                    val fmtBytes = ByteArray(chunkSize.toInt())
                    readFullyOrThrow(counter, fmtBytes, fmtBytes.size)
                    if (chunkSize and 1L == 1L) skipExactBytes(counter, 1L)

                    var fmtCode = readUInt16Le(fmtBytes, 0)
                    channels = readUInt16Le(fmtBytes, 2)
                    sampleRate = readUInt32Le(fmtBytes, 4).toInt()
                    bitsPerSample = readUInt16Le(fmtBytes, 14)

                    if (fmtCode == WAV_FORMAT_EXTENSIBLE && fmtBytes.size >= 40) {
                        val subFormat = fmtBytes.copyOfRange(24, 40)
                        fmtCode = when {
                            subFormat.contentEquals(WAV_SUBFORMAT_PCM) -> WAV_FORMAT_PCM
                            subFormat.contentEquals(WAV_SUBFORMAT_IEEE_FLOAT) -> WAV_FORMAT_IEEE_FLOAT
                            else -> 0
                        }
                    }

                    audioFormat = fmtCode
                    val validFormat = (audioFormat == WAV_FORMAT_PCM && bitsPerSample in setOf(8, 16, 24, 32)) ||
                        (audioFormat == WAV_FORMAT_IEEE_FLOAT && bitsPerSample == 32)
                    if (!validFormat || channels <= 0 || sampleRate <= 0) {
                        throw AudioImportException(ERROR_UNREADABLE)
                    }
                    foundFmt = true
                }
                chunkHeader.matchesFourCc(0, "data") -> {
                    if (!foundFmt) {
                        throw AudioImportException(ERROR_UNREADABLE)
                    }
                    dataSizeBytes = chunkSize
                    foundData = true
                }
                else -> {
                    val toSkip = chunkSize + (chunkSize and 1L)
                    skipExactBytes(counter, toSkip)
                }
            }
        }

        val bytesPerSample = bitsPerSample / 8
        val bytesPerFrame = bytesPerSample * channels
        if (bytesPerFrame <= 0 || dataSizeBytes < bytesPerFrame.toLong()) {
            throw AudioImportException(ERROR_UNREADABLE)
        }

        val totalOutputSamples = FileOutputStream(tmpFile).use { fos ->
            BufferedOutputStream(fos, IO_BUFFER_BYTES).use { out ->
                writePlaceholderWavHeader(out)
                val resampler = LinearPcmResampler(sampleRate, CANONICAL_SAMPLE_RATE)
                val readFrames = 2048
                val rawBuf = ByteArray(readFrames * bytesPerFrame)
                val outBuf = ByteArray(4096 * 2)
                var remaining = dataSizeBytes
                var writtenSamples = 0L

                while (remaining >= bytesPerFrame.toLong()) {
                    val framesWanted = minOf(
                        readFrames.toLong(),
                        remaining / bytesPerFrame.toLong(),
                    ).toInt()
                    val bytesWanted = framesWanted * bytesPerFrame
                    val n = counter.read(rawBuf, 0, bytesWanted)
                    if (n <= 0) break
                    val usableBytes = (n / bytesPerFrame) * bytesPerFrame
                    if (usableBytes == 0) {
                        // Partial frame at stream boundary: pull the remainder of the frame.
                        val missing = bytesPerFrame - n
                        if (!readExactOrEof(counter, rawBuf, missing, n)) break
                        remaining -= bytesPerFrame.toLong()
                        val pcm16 = decodeWavFrameBytesToPcm16(
                            rawBuf,
                            bytesPerFrame,
                            audioFormat,
                            bitsPerSample,
                        )
                        val mono = downmixPcm16ToMono(pcm16, pcm16.size, channels)
                        val resampled = resampler.process(mono)
                        writePcm16Samples(out, resampled, outBuf)
                        writtenSamples += resampled.size.toLong()
                        continue
                    }
                    remaining -= usableBytes.toLong()
                    val pcm16 = decodeWavFrameBytesToPcm16(
                        rawBuf,
                        usableBytes,
                        audioFormat,
                        bitsPerSample,
                    )
                    val mono = downmixPcm16ToMono(pcm16, pcm16.size, channels)
                    val resampled = resampler.process(mono)
                    writePcm16Samples(out, resampled, outBuf)
                    writtenSamples += resampled.size.toLong()
                }

                val tail = resampler.flush()
                if (tail.isNotEmpty()) {
                    writePcm16Samples(out, tail, outBuf)
                    writtenSamples += tail.size.toLong()
                }
                out.flush()
                writtenSamples
            }
        }

        if (totalOutputSamples <= 0L) {
            throw AudioImportException(ERROR_UNREADABLE)
        }

        val dataBytes = totalOutputSamples * 2L
        patchCanonicalWavHeader(tmpFile, dataBytes)
        moveAtomically(tmpFile, destFile)
        success = true
        val durationMs = (totalOutputSamples * 1_000L) / CANONICAL_SAMPLE_RATE.toLong()
        return ImportedAudioResult(
            file = destFile,
            durationMs = durationMs,
            title = DEFAULT_IMPORTED_AUDIO_TITLE,
        )
    } finally {
        if (!success) {
            runCatching { tmpFile.delete() }
        }
    }
}

/**
 * Import an audio [Uri] via Android's [ContentResolver] into a canonical
 * 16 kHz mono PCM16 WAV file inside [destDir].
 *
 * Streams the input to a cache temp file while enforcing [MAX_AUDIO_IMPORT_BYTES],
 * uses the fast RIFF/WAVE stream normalizer when applicable, and falls back to
 * [MediaExtractor] + [MediaCodec] for compressed formats (m4a, mp3, aac, ogg,
 * flac, opus, etc.).
 */
suspend fun importAudioUriToCanonicalWav(
    context: Context,
    uri: Uri,
    destDir: File,
): ImportedAudioResult {
    val resolver = context.contentResolver
    var displayName: String? = null
    var knownSize: Long? = null
    runCatching {
        resolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                    displayName = cursor.getString(nameIdx)
                }
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                    knownSize = cursor.getLong(sizeIdx)
                }
            }
        }
    }

    if (knownSize != null && knownSize!! > MAX_AUDIO_IMPORT_BYTES) {
        throw AudioImportException(ERROR_SIZE_LIMIT)
    }

    if (!destDir.exists() && !destDir.mkdirs()) {
        throw AudioImportException(ERROR_UNREADABLE)
    }

    val cacheFile = File(context.cacheDir, "audio-import-${System.nanoTime()}.src")
    val destFile = File(destDir, "imported-${System.currentTimeMillis()}-${System.nanoTime()}.wav")
    var imported = false
    try {
        val input = resolver.openInputStream(uri)
            ?: throw AudioImportException(ERROR_UNREADABLE)
        val copiedBytes = input.use { src ->
            FileOutputStream(cacheFile).use { dst ->
                copyWithLimit(src, dst, MAX_AUDIO_IMPORT_BYTES)
            }
        }
        if (!checkAudioImportSize(copiedBytes)) {
            throw AudioImportException(ERROR_UNREADABLE)
        }

        val normalized = if (looksLikeRiffWave(cacheFile)) {
            try {
                cacheFile.inputStream().use { wavStream ->
                    normalizeWavStreamToCanonical(wavStream, destFile, MAX_AUDIO_IMPORT_BYTES)
                }
            } catch (e: AudioImportException) {
                if (e.message == ERROR_SIZE_LIMIT) throw e
                // Non-PCM or unusual WAV container: fall back to MediaCodec.
                decodeWithMediaCodec(cacheFile, destFile)
            }
        } else {
            decodeWithMediaCodec(cacheFile, destFile)
        }

        imported = true
        return normalized.copy(title = importedAudioTitle(displayName))
    } catch (e: CancellationException) {
        throw e
    } catch (e: AudioImportException) {
        throw e
    } catch (e: Exception) {
        throw AudioImportException(ERROR_UNREADABLE, e)
    } finally {
        runCatching { cacheFile.delete() }
        if (!imported) {
            runCatching { destFile.delete() }
        }
    }
}

private suspend fun copyWithLimit(
    input: InputStream,
    output: OutputStream,
    maxBytes: Long,
): Long {
    val buffer = ByteArray(IO_BUFFER_BYTES)
    var total = 0L
    val ctx = currentCoroutineContext()
    while (true) {
        ctx.ensureActive()
        val read = input.read(buffer)
        if (read < 0) break
        total += read.toLong()
        if (total > maxBytes) {
            throw AudioImportException(ERROR_SIZE_LIMIT)
        }
        output.write(buffer, 0, read)
    }
    output.flush()
    return total
}

private fun looksLikeRiffWave(file: File): Boolean {
    if (file.length() < 12L) return false
    val magic = ByteArray(12)
    file.inputStream().use { stream ->
        var offset = 0
        while (offset < 12) {
            val n = stream.read(magic, offset, 12 - offset)
            if (n <= 0) return false
            offset += n
        }
    }
    return magic.matchesFourCc(0, "RIFF") && magic.matchesFourCc(8, "WAVE")
}

private suspend fun decodeWithMediaCodec(
    sourceFile: File,
    destFile: File,
): ImportedAudioResult {
    destFile.parentFile?.mkdirs()
    val tmpFile = File(destFile.parentFile, "${destFile.name}.tmp")
    val extractor = MediaExtractor()
    var codec: MediaCodec? = null
    var success = false
    val ctx = currentCoroutineContext()

    try {
        extractor.setDataSource(sourceFile.absolutePath)
        var audioTrackIndex = -1
        var inputFormat: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("audio/")) {
                audioTrackIndex = i
                inputFormat = fmt
                break
            }
        }
        if (audioTrackIndex < 0 || inputFormat == null) {
            throw AudioImportException(ERROR_UNREADABLE)
        }
        val mime = inputFormat.getString(MediaFormat.KEY_MIME)
            ?: throw AudioImportException(ERROR_UNREADABLE)
        extractor.selectTrack(audioTrackIndex)

        codec = MediaCodec.createDecoderByType(mime)
        codec.configure(inputFormat, null, null, 0)
        codec.start()

        var sampleRate = inputFormat.safeInt(MediaFormat.KEY_SAMPLE_RATE, CANONICAL_SAMPLE_RATE)
        var channels = inputFormat.safeInt(MediaFormat.KEY_CHANNEL_COUNT, 1)
        var pcmEncoding = inputFormat.safeInt(
            MediaFormat.KEY_PCM_ENCODING,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        var resampler = LinearPcmResampler(sampleRate, CANONICAL_SAMPLE_RATE)

        val bufferInfo = MediaCodec.BufferInfo()
        val outBuf = ByteArray(4096 * 2)
        var inputEos = false
        var outputEos = false

        val totalOutputSamples = FileOutputStream(tmpFile).use { fos ->
            BufferedOutputStream(fos, IO_BUFFER_BYTES).use { out ->
                writePlaceholderWavHeader(out)
                var writtenSamples = 0L

                while (!outputEos) {
                    ctx.ensureActive()
                    if (!inputEos) {
                        val inIndex = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                        if (inIndex >= 0) {
                            val inBuffer = codec.getInputBuffer(inIndex)
                            if (inBuffer == null) {
                                codec.queueInputBuffer(
                                    inIndex,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                )
                                inputEos = true
                            } else {
                                val sampleSize = extractor.readSampleData(inBuffer, 0)
                                if (sampleSize < 0) {
                                    codec.queueInputBuffer(
                                        inIndex,
                                        0,
                                        0,
                                        0L,
                                        MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                    )
                                    inputEos = true
                                } else {
                                    val pts = extractor.sampleTime.coerceAtLeast(0L)
                                    codec.queueInputBuffer(inIndex, 0, sampleSize, pts, 0)
                                    extractor.advance()
                                }
                            }
                        }
                    }

                    val outIndex = codec.dequeueOutputBuffer(bufferInfo, CODEC_TIMEOUT_US)
                    when {
                        outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val newFormat = codec.outputFormat
                            val newRate = newFormat.safeInt(MediaFormat.KEY_SAMPLE_RATE, sampleRate)
                            val newChannels = newFormat.safeInt(MediaFormat.KEY_CHANNEL_COUNT, channels)
                            pcmEncoding = newFormat.safeInt(
                                MediaFormat.KEY_PCM_ENCODING,
                                AudioFormat.ENCODING_PCM_16BIT,
                            )
                            if (newRate > 0 && newRate != sampleRate) {
                                val tail = resampler.flush()
                                if (tail.isNotEmpty()) {
                                    writePcm16Samples(out, tail, outBuf)
                                    writtenSamples += tail.size.toLong()
                                }
                                sampleRate = newRate
                                resampler = LinearPcmResampler(sampleRate, CANONICAL_SAMPLE_RATE)
                            }
                            if (newChannels > 0) {
                                channels = newChannels
                            }
                        }
                        outIndex >= 0 -> {
                            val outBuffer = codec.getOutputBuffer(outIndex)
                            if (outBuffer != null && bufferInfo.size > 0) {
                                outBuffer.position(bufferInfo.offset)
                                outBuffer.limit(bufferInfo.offset + bufferInfo.size)
                                val pcm16 = decodeCodecBufferToPcm16(
                                    outBuffer,
                                    bufferInfo.size,
                                    pcmEncoding,
                                )
                                val mono = downmixPcm16ToMono(pcm16, pcm16.size, channels)
                                val resampled = resampler.process(mono)
                                writePcm16Samples(out, resampled, outBuf)
                                writtenSamples += resampled.size.toLong()
                            }
                            codec.releaseOutputBuffer(outIndex, false)
                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                outputEos = true
                            }
                        }
                    }
                }

                val tail = resampler.flush()
                if (tail.isNotEmpty()) {
                    writePcm16Samples(out, tail, outBuf)
                    writtenSamples += tail.size.toLong()
                }
                out.flush()
                writtenSamples
            }
        }

        if (totalOutputSamples <= 0L) {
            throw AudioImportException(ERROR_UNREADABLE)
        }

        patchCanonicalWavHeader(tmpFile, totalOutputSamples * 2L)
        moveAtomically(tmpFile, destFile)
        success = true
        val durationMs = (totalOutputSamples * 1_000L) / CANONICAL_SAMPLE_RATE.toLong()
        return ImportedAudioResult(
            file = destFile,
            durationMs = durationMs,
            title = DEFAULT_IMPORTED_AUDIO_TITLE,
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: AudioImportException) {
        throw e
    } catch (e: Exception) {
        throw AudioImportException(ERROR_UNREADABLE, e)
    } finally {
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        runCatching { extractor.release() }
        if (!success) {
            runCatching { tmpFile.delete() }
        }
    }
}

private fun MediaFormat.safeInt(key: String, default: Int): Int =
    if (containsKey(key)) getInteger(key) else default

private fun decodeCodecBufferToPcm16(
    buffer: ByteBuffer,
    sizeBytes: Int,
    pcmEncoding: Int,
): ShortArray {
    val little = buffer.slice().order(ByteOrder.LITTLE_ENDIAN)
    return when (pcmEncoding) {
        AudioFormat.ENCODING_PCM_FLOAT -> {
            val count = sizeBytes / 4
            val out = ShortArray(count)
            for (i in 0 until count) {
                val f = little.getFloat().coerceIn(-1.0f, 1.0f)
                out[i] = (f * 32767.0f).roundToInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    .toShort()
            }
            out
        }
        AudioFormat.ENCODING_PCM_8BIT -> {
            val out = ShortArray(sizeBytes)
            for (i in 0 until sizeBytes) {
                val u = little.get().toInt() and 0xFF
                out[i] = ((u - 128) shl 8).toShort()
            }
            out
        }
        else -> {
            val count = sizeBytes / 2
            val out = ShortArray(count)
            for (i in 0 until count) {
                out[i] = little.getShort()
            }
            out
        }
    }
}

private fun decodeWavFrameBytesToPcm16(
    bytes: ByteArray,
    length: Int,
    audioFormat: Int,
    bitsPerSample: Int,
): ShortArray {
    return when (audioFormat) {
        WAV_FORMAT_IEEE_FLOAT -> {
            val count = length / 4
            val out = ShortArray(count)
            var idx = 0
            for (i in 0 until count) {
                val bits = readInt32Le(bytes, idx)
                idx += 4
                val f = java.lang.Float.intBitsToFloat(bits)
                val clamped = if (f.isNaN()) 0.0f else f.coerceIn(-1.0f, 1.0f)
                out[i] = (clamped * 32767.0f).roundToInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    .toShort()
            }
            out
        }
        else -> when (bitsPerSample) {
            8 -> {
                val out = ShortArray(length)
                for (i in 0 until length) {
                    val u = bytes[i].toInt() and 0xFF
                    out[i] = ((u - 128) shl 8).toShort()
                }
                out
            }
            16 -> {
                val count = length / 2
                val out = ShortArray(count)
                var idx = 0
                for (i in 0 until count) {
                    val lo = bytes[idx].toInt() and 0xFF
                    val hi = bytes[idx + 1].toInt()
                    out[i] = ((hi shl 8) or lo).toShort()
                    idx += 2
                }
                out
            }
            24 -> {
                val count = length / 3
                val out = ShortArray(count)
                var idx = 0
                for (i in 0 until count) {
                    val b1 = bytes[idx + 1].toInt() and 0xFF
                    val b2 = bytes[idx + 2].toInt()
                    out[i] = ((b2 shl 8) or b1).toShort()
                    idx += 3
                }
                out
            }
            32 -> {
                val count = length / 4
                val out = ShortArray(count)
                var idx = 0
                for (i in 0 until count) {
                    val sample32 = readInt32Le(bytes, idx)
                    out[i] = (sample32 shr 16).toShort()
                    idx += 4
                }
                out
            }
            else -> throw AudioImportException(ERROR_UNREADABLE)
        }
    }
}

private fun writePcm16Samples(
    out: OutputStream,
    samples: ShortArray,
    scratch: ByteArray,
) {
    var pos = 0
    while (pos < samples.size) {
        val maxSamples = scratch.size / 2
        val chunk = minOf(maxSamples, samples.size - pos)
        var dst = 0
        for (i in 0 until chunk) {
            val s = samples[pos + i].toInt()
            scratch[dst++] = (s and 0xFF).toByte()
            scratch[dst++] = ((s shr 8) and 0xFF).toByte()
        }
        out.write(scratch, 0, dst)
        pos += chunk
    }
}

private fun writePlaceholderWavHeader(out: OutputStream) {
    val header = ByteArray(WAV_HEADER_BYTES)
    val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
    bb.put("RIFF".toByteArray(Charsets.US_ASCII))
    bb.putInt(36) // patched on close
    bb.put("WAVE".toByteArray(Charsets.US_ASCII))
    bb.put("fmt ".toByteArray(Charsets.US_ASCII))
    bb.putInt(16) // PCM fmt chunk size
    bb.putShort(1) // PCM format
    bb.putShort(1) // mono
    bb.putInt(CANONICAL_SAMPLE_RATE)
    bb.putInt(CANONICAL_SAMPLE_RATE * 2) // byte rate
    bb.putShort(2) // block align
    bb.putShort(16) // bits per sample
    bb.put("data".toByteArray(Charsets.US_ASCII))
    bb.putInt(0) // patched on close
    out.write(header)
}

private fun patchCanonicalWavHeader(file: File, dataBytes: Long) {
    val clampedData = dataBytes.coerceIn(0L, 0xFFFFFFFFL - 36L)
    val riffSize = clampedData + 36L
    RandomAccessFile(file, "rw").use { raf ->
        raf.seek(4L)
        writeInt32Le(raf, riffSize)
        raf.seek(40L)
        writeInt32Le(raf, clampedData)
    }
}

private fun writeInt32Le(raf: RandomAccessFile, value: Long) {
    raf.write(
        byteArrayOf(
            (value and 0xFF).toByte(),
            ((value shr 8) and 0xFF).toByte(),
            ((value shr 16) and 0xFF).toByte(),
            ((value shr 24) and 0xFF).toByte(),
        ),
    )
}

private fun moveAtomically(src: File, dst: File) {
    if (src.renameTo(dst)) return
    if (dst.exists()) {
        dst.delete()
    }
    if (!src.renameTo(dst)) {
        throw AudioImportException(ERROR_UNREADABLE)
    }
}

private fun ByteArray.matchesFourCc(offset: Int, code: String): Boolean {
    if (offset + 4 > size) return false
    return this[offset] == code[0].code.toByte() &&
        this[offset + 1] == code[1].code.toByte() &&
        this[offset + 2] == code[2].code.toByte() &&
        this[offset + 3] == code[3].code.toByte()
}

private fun readUInt16Le(bytes: ByteArray, offset: Int): Int =
    (bytes[offset].toInt() and 0xFF) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 8)

private fun readUInt32Le(bytes: ByteArray, offset: Int): Long =
    (bytes[offset].toLong() and 0xFFL) or
        ((bytes[offset + 1].toLong() and 0xFFL) shl 8) or
        ((bytes[offset + 2].toLong() and 0xFFL) shl 16) or
        ((bytes[offset + 3].toLong() and 0xFFL) shl 24)

private fun readInt32Le(bytes: ByteArray, offset: Int): Int =
    (bytes[offset].toInt() and 0xFF) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 3].toInt() and 0xFF) shl 24)

private fun readFullyOrThrow(input: InputStream, dst: ByteArray, length: Int) {
    if (!readExactOrEof(input, dst, length)) {
        throw EOFException(ERROR_UNREADABLE)
    }
}

private fun readExactOrEof(
    input: InputStream,
    dst: ByteArray,
    length: Int,
    startOffset: Int = 0,
): Boolean {
    var total = 0
    while (total < length) {
        val n = input.read(dst, startOffset + total, length - total)
        if (n < 0) return false
        total += n
    }
    return true
}

private fun skipExactBytes(input: InputStream, count: Long) {
    var remaining = count
    val discard = ByteArray(minOf(IO_BUFFER_BYTES.toLong(), remaining.coerceAtLeast(1L)).toInt())
    while (remaining > 0L) {
        val toRead = minOf(discard.size.toLong(), remaining).toInt()
        val n = input.read(discard, 0, toRead)
        if (n < 0) throw AudioImportException(ERROR_UNREADABLE)
        remaining -= n.toLong()
    }
}

private class CountingInputStream(
    private val delegate: InputStream,
    private val maxBytes: Long,
) : InputStream() {
    var bytesRead: Long = 0L
        private set

    override fun read(): Int {
        val b = delegate.read()
        if (b >= 0) {
            bytesRead += 1L
            if (bytesRead > maxBytes) {
                throw AudioImportException(ERROR_SIZE_LIMIT)
            }
        }
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = delegate.read(b, off, len)
        if (n > 0) {
            bytesRead += n.toLong()
            if (bytesRead > maxBytes) {
                throw AudioImportException(ERROR_SIZE_LIMIT)
            }
        }
        return n
    }

    override fun close() {
        delegate.close()
    }
}
