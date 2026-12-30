package dev.essencia.mobile.capture

import com.k2fsa.sherpa.onnx.FastClusteringConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarization
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationPyannoteModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import uniffi.essencia_core.ClusterEmbeddingFfi
import uniffi.essencia_core.SpeakerTurnFfi
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sqrt

internal const val DIARIZATION_SAMPLE_RATE = 16_000
internal const val DIARIZATION_EMBEDDING_DIM = 256
internal const val DIARIZATION_MIN_PROFILE_SPEECH_MS = 1_500L
internal const val DIARIZATION_CLUSTER_THRESHOLD = 0.50f
internal const val DIARIZATION_MIN_DURATION_ON = 0.3f
internal const val DIARIZATION_MIN_DURATION_OFF = 0.5f
private const val MAX_CLUSTER_SAMPLES = 20 * DIARIZATION_SAMPLE_RATE
private const val MIN_EMBED_SLICE_SAMPLES = DIARIZATION_SAMPLE_RATE / 2

/** Result of one offline speaker diarization pass (ADR-0112 Slice 2). */
data class DiarizationResult(
    val turns: List<SpeakerTurnFfi>,
    val clusters: List<ClusterEmbeddingFfi>,
)

/** Mockable boundary over `sherpa-onnx` so JVM unit tests avoid JNI `.so` loads. */
interface TapeSpeakerDiarizer {
    fun diarize(
        segModelPath: String,
        embModelPath: String,
        wavPath: String,
    ): DiarizationResult

    fun extractVoiceEmbedding(
        embModelPath: String,
        wavPath: String,
    ): FloatArray

    /** L2-normalized centroid over the audio inside [turns] of one WAV
     *  (ADR-0112 Slice 3 enrollment + "Remember this voice"). Capped at
     *  [MAX_CLUSTER_SAMPLES] (~20 s) so extraction stays bounded. */
    fun extractClusterEmbedding(
        embModelPath: String,
        wavPath: String,
        turns: List<SpeakerTurnFfi>,
        numThreads: Int,
    ): FloatArray
}

/**
 * Android `sherpa-onnx` 2.0.4 speaker diarization engine (ADR-0112 Slice 2).
 * Constructs `OfflineSpeakerDiarization` and `SpeakerEmbeddingExtractor` per
 * run and releases both in `finally` blocks so ~52 MB RAM returns immediately
 * to the OS. Matching, alignment, and `[MM:SS] Label: text` formatting run
 * exclusively inside `essencia_core::diarization` over UniFFI.
 */
class SherpaOnnxSpeakerDiarizer : TapeSpeakerDiarizer {

    override fun diarize(
        segModelPath: String,
        embModelPath: String,
        wavPath: String,
    ): DiarizationResult {
        require(File(segModelPath).isFile) { "segmentation model missing" }
        require(File(embModelPath).isFile) { "embedding model missing" }
        val samples = decodeWav16kMono(File(wavPath))
        if (samples.isEmpty()) {
            return DiarizationResult(emptyList(), emptyList())
        }
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
        val turns = runSegmentationAndClustering(segModelPath, embModelPath, samples, threads)
        if (turns.isEmpty()) {
            return DiarizationResult(emptyList(), emptyList())
        }
        val clusters = extractClusterCentroids(embModelPath, samples, turns, threads)
        return DiarizationResult(turns = turns, clusters = clusters)
    }

    override fun extractVoiceEmbedding(
        embModelPath: String,
        wavPath: String,
    ): FloatArray {
        require(File(embModelPath).isFile) { "embedding model missing" }
        val samples = decodeWav16kMono(File(wavPath))
        require(samples.isNotEmpty()) { "WAV file carries no audio" }
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
        val config = SpeakerEmbeddingExtractorConfig(
            model = embModelPath,
            numThreads = threads,
            debug = false,
            provider = "cpu",
        )
        val extractor = SpeakerEmbeddingExtractor(assetManager = null, config = config)
        return try {
            extractSingleEmbedding(extractor, samples)
                ?: throw IllegalStateException("speaker embedding extraction returned no vector")
        } finally {
            extractor.release()
        }
    }

    override fun extractClusterEmbedding(
        embModelPath: String,
        wavPath: String,
        turns: List<SpeakerTurnFfi>,
        numThreads: Int,
    ): FloatArray {
        require(File(embModelPath).isFile) { "embedding model missing" }
        val samples = decodeWav16kMono(File(wavPath))
        require(samples.isNotEmpty()) { "WAV file carries no audio" }
        val slices = collectClusterSlices(samples, turns, DIARIZATION_SAMPLE_RATE)
        require(slices.isNotEmpty()) { "no audio inside the selected span" }
        val threads = numThreads.coerceIn(1, 4)
        val config = SpeakerEmbeddingExtractorConfig(
            model = embModelPath,
            numThreads = threads,
            debug = false,
            provider = "cpu",
        )
        val extractor = SpeakerEmbeddingExtractor(assetManager = null, config = config)
        return try {
            centroidFromSlices(extractor, slices)
                ?: throw IllegalStateException("speaker embedding extraction returned no vector")
        } finally {
            extractor.release()
        }
    }

    private fun runSegmentationAndClustering(
        segModelPath: String,
        embModelPath: String,
        samples: FloatArray,
        threads: Int,
    ): List<SpeakerTurnFfi> {
        val config = OfflineSpeakerDiarizationConfig(
            segmentation = OfflineSpeakerSegmentationModelConfig(
                pyannote = OfflineSpeakerSegmentationPyannoteModelConfig(
                    model = segModelPath,
                    windowShiftRatio = 0.1f,
                ),
                numThreads = threads,
                debug = false,
                provider = "cpu",
            ),
            embedding = SpeakerEmbeddingExtractorConfig(
                model = embModelPath,
                numThreads = threads,
                debug = false,
                provider = "cpu",
            ),
            clustering = FastClusteringConfig(
                numClusters = -1,
                threshold = DIARIZATION_CLUSTER_THRESHOLD,
                computeConfidence = false,
            ),
            minDurationOn = DIARIZATION_MIN_DURATION_ON,
            minDurationOff = DIARIZATION_MIN_DURATION_OFF,
        )
        val diarizer = OfflineSpeakerDiarization(assetManager = null, config = config)
        return try {
            val rawSegments = diarizer.process(samples)
            rawSegments
                .filter { it.speaker >= 0 }
                .sortedBy { it.start }
                .map { seg ->
                    val startMs = (seg.start.coerceAtLeast(0f) * 1_000f).roundToLong().toULong()
                    val endMs = (seg.end.coerceAtLeast(0f) * 1_000f)
                        .roundToLong()
                        .toULong()
                        .coerceAtLeast(startMs)
                    SpeakerTurnFfi(
                        startMs = startMs,
                        endMs = endMs,
                        clusterId = seg.speaker.toUInt(),
                    )
                }
        } finally {
            diarizer.release()
        }
    }

    private fun extractClusterCentroids(
        embModelPath: String,
        samples: FloatArray,
        turns: List<SpeakerTurnFfi>,
        threads: Int,
    ): List<ClusterEmbeddingFfi> {
        val byCluster = turns.groupBy { it.clusterId }.toSortedMap()
        if (byCluster.isEmpty()) return emptyList()
        val embConfig = SpeakerEmbeddingExtractorConfig(
            model = embModelPath,
            numThreads = threads,
            debug = false,
            provider = "cpu",
        )
        val extractor = SpeakerEmbeddingExtractor(assetManager = null, config = embConfig)
        return try {
            buildList {
                for ((clusterId, clusterTurns) in byCluster) {
                    val speechMs = clusterTurns.sumOf {
                        (it.endMs - it.startMs).toLong().coerceAtLeast(0L)
                    }
                    if (speechMs < DIARIZATION_MIN_PROFILE_SPEECH_MS) continue
                    val slices = collectClusterSlices(samples, clusterTurns, DIARIZATION_SAMPLE_RATE)
                    val finalVec = centroidFromSlices(extractor, slices) ?: continue
                    add(
                        ClusterEmbeddingFfi(
                            clusterId = clusterId,
                            embedding = finalVec.toList(),
                            speechMs = speechMs.toULong(),
                        ),
                    )
                }
            }
        } finally {
            extractor.release()
        }
    }

    /** Running-average centroid over [slices]; falls back to one whole-span
     *  embedding when every slice is too short. Mirrors core centroid math. */
    private fun centroidFromSlices(
        extractor: SpeakerEmbeddingExtractor,
        slices: List<FloatArray>,
    ): FloatArray? {
        if (slices.isEmpty()) return null
        var centroid: FloatArray? = null
        var count = 0
        for (slice in slices) {
            if (slice.size < MIN_EMBED_SLICE_SAMPLES) continue
            val vec = extractSingleEmbedding(extractor, slice) ?: continue
            val merged = if (centroid == null) {
                count = 1
                vec
            } else {
                val next = mergeEmbeddingRunningAvg(centroid, count, vec)
                if (next != null) {
                    count++
                    next
                } else {
                    centroid
                }
            }
            centroid = merged
        }
        if (centroid == null) {
            val totalLen = slices.sumOf { it.size }
            val combined = FloatArray(totalLen)
            var offset = 0
            for (slice in slices) {
                slice.copyInto(combined, destinationOffset = offset)
                offset += slice.size
            }
            centroid = extractSingleEmbedding(extractor, combined)
        }
        return centroid
    }

    private fun extractSingleEmbedding(
        extractor: SpeakerEmbeddingExtractor,
        slice: FloatArray,
    ): FloatArray? {
        val stream = extractor.createStream()
        return try {
            stream.acceptWaveform(slice, DIARIZATION_SAMPLE_RATE)
            stream.inputFinished()
            if (!extractor.isReady(stream)) return null
            val raw = extractor.compute(stream)
            speakerEmbeddingDimensionError(raw.size)?.let { error ->
                throw IllegalStateException(error)
            }
            l2Normalize(raw)
        } finally {
            stream.release()
        }
    }
}

/** Honest dimension guard for custom speaker embedding ONNX outputs:
 *  core `speaker_profiles` expects 256 little-endian f32 values (1024 B). */
internal fun speakerEmbeddingDimensionError(actual: Int): String? =
    if (actual == DIARIZATION_EMBEDDING_DIM) {
        null
    } else {
        "Custom speaker embedding model must output 256-dim vectors (got $actual)."
    }

/** Pure L2 normalization helper matching `essencia_core::diarization::l2_normalize`. */
internal fun l2Normalize(vec: FloatArray): FloatArray? {
    var sumSq = 0.0
    for (v in vec) {
        if (!v.isFinite()) return null
        sumSq += v.toDouble() * v.toDouble()
    }
    val norm = sqrt(sumSq)
    if (norm <= 1e-12) return null
    return FloatArray(vec.size) { i -> (vec[i] / norm).toFloat() }
}

/** Pure running-average merge + L2 renormalization matching `essencia_core`. */
internal fun mergeEmbeddingRunningAvg(
    existing: FloatArray,
    existingCount: Int,
    next: FloatArray,
): FloatArray? {
    if (existing.size != next.size || existingCount <= 0) return null
    val total = (existingCount + 1).toFloat()
    val avg = FloatArray(existing.size) { i ->
        (existing[i] * existingCount + next[i]) / total
    }
    return l2Normalize(avg)
}

/** Encodes a 256-dim vector into the little-endian byte blob that
 *  `essencia_core::diarization::decode_embedding` accepts (1024 B). */
internal fun encodeEmbeddingBytes(vec: List<Float>): ByteArray {
    require(vec.size == DIARIZATION_EMBEDDING_DIM) {
        "embedding must be $DIARIZATION_EMBEDDING_DIM floats"
    }
    val buf = ByteBuffer.allocate(vec.size * 4).order(ByteOrder.LITTLE_ENDIAN)
    for (value in vec) {
        buf.putFloat(value)
    }
    return buf.array()
}

/** Collects non-overlapping turn slices capped at [MAX_CLUSTER_SAMPLES]. */
internal fun collectClusterSlices(
    samples: FloatArray,
    turns: List<SpeakerTurnFfi>,
    sampleRate: Int,
): List<FloatArray> {
    var remaining = MAX_CLUSTER_SAMPLES
    var lastEnd = 0
    val out = mutableListOf<FloatArray>()
    for (turn in turns) {
        if (remaining <= 0) break
        val rawStart = ((turn.startMs.toLong() * sampleRate) / 1_000L).toInt()
        val rawEnd = ((turn.endMs.toLong() * sampleRate) / 1_000L).toInt()
        val start = rawStart.coerceAtLeast(lastEnd).coerceAtMost(samples.size)
        val end = rawEnd.coerceAtMost(samples.size)
        if (end <= start) continue
        val take = (end - start).coerceAtMost(remaining)
        out += samples.copyOfRange(start, start + take)
        remaining -= take
        lastEnd = start + take
    }
    return out
}

/** Decodes a PCM/IEEE-float WAV file to 16 kHz mono `FloatArray` in `[-1, 1]`. */
internal fun decodeWav16kMono(file: File): FloatArray = decodeWavBytes16kMono(file.readBytes())

internal fun decodeWavBytes16kMono(bytes: ByteArray): FloatArray {
    require(bytes.size >= 12) { "not a WAV file" }
    require(String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF") { "not a RIFF file" }
    require(String(bytes, 8, 4, Charsets.US_ASCII) == "WAVE") { "not a WAVE file" }
    val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    var code = 0
    var channels = 0
    var sampleRate = 0
    var bits = 0
    var dataStart = -1
    var dataLen = 0
    var cursor = 12
    while (cursor + 8 <= bytes.size) {
        val id = String(bytes, cursor, 4, Charsets.US_ASCII)
        val size = buf.getInt(cursor + 4).toLong() and 0xffffffffL
        val start = cursor + 8
        val end = (start + size).coerceAtMost(bytes.size.toLong()).toInt()
        if (id == "fmt " && sampleRate == 0 && end - start >= 16) {
            val rawCode = buf.getShort(start).toInt() and 0xffff
            channels = buf.getShort(start + 2).toInt() and 0xffff
            sampleRate = buf.getInt(start + 4)
            bits = buf.getShort(start + 14).toInt() and 0xffff
            code = if (rawCode == 0xFFFE && end - start >= 26) {
                buf.getShort(start + 24).toInt() and 0xffff
            } else {
                rawCode
            }
        } else if (id == "data" && dataStart < 0) {
            dataStart = start
            dataLen = end - start
        }
        cursor = end + (size.toInt() and 1)
    }
    require(channels > 0 && sampleRate > 0 && dataStart >= 0) { "invalid WAV chunks" }
    val sampleBytes = when (code to bits) {
        1 to 8 -> 1
        1 to 16 -> 2
        1 to 24 -> 3
        1 to 32, 3 to 32 -> 4
        3 to 64 -> 8
        else -> throw IllegalArgumentException("unsupported WAV format ($code, $bits-bit)")
    }
    val frameBytes = sampleBytes * channels
    val frames = dataLen / frameBytes
    val mono = FloatArray(frames)
    for (f in 0 until frames) {
        val base = dataStart + f * frameBytes
        var sum = 0f
        for (ch in 0 until channels) {
            val at = base + ch * sampleBytes
            val sample = when (code to bits) {
                1 to 8 -> ((bytes[at].toInt() and 0xff) - 128) / 128f
                1 to 16 -> buf.getShort(at).toFloat() / 32_768f
                1 to 24 -> {
                    val raw = ((bytes[at].toInt() and 0xff) or
                        ((bytes[at + 1].toInt() and 0xff) shl 8) or
                        ((bytes[at + 2].toInt() and 0xff) shl 16)) shl 8 shr 8
                    raw / 8_388_608f
                }
                1 to 32 -> buf.getInt(at) / 2_147_483_648f
                3 to 32 -> buf.getFloat(at)
                3 to 64 -> buf.getDouble(at).toFloat()
                else -> 0f
            }
            sum += sample
        }
        mono[f] = sum / channels
    }
    if (sampleRate == DIARIZATION_SAMPLE_RATE || mono.isEmpty()) return mono
    return resampleLinear(mono, sampleRate, DIARIZATION_SAMPLE_RATE)
}

private fun resampleLinear(input: FloatArray, srcRate: Int, dstRate: Int): FloatArray {
    if (input.size <= 1 || srcRate == dstRate) return input
    val ratio = srcRate.toDouble() / dstRate.toDouble()
    val outLen = ((input.size.toDouble() * dstRate) / srcRate).roundToInt().coerceAtLeast(1)
    val last = input.size - 1
    return FloatArray(outLen) { i ->
        val pos = i * ratio
        val idx = pos.toInt()
        if (idx >= last) {
            input[last]
        } else {
            val frac = (pos - idx).toFloat()
            input[idx] * (1f - frac) + input[idx + 1] * frac
        }
    }
}
