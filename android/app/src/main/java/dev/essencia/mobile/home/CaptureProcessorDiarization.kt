package dev.essencia.mobile.home

import android.content.Context
import android.util.Log
import dev.essencia.mobile.capture.TapeSpeakerDiarizer
import dev.essencia.mobile.capture.parseTimestampMarkers
import dev.essencia.mobile.models.ModelRegistry
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import uniffi.essencia_core.CaptureFfi
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_core.TapeSegmentFfi
import uniffi.essencia_mobile.TransportHandle
import uniffi.essencia_mobile.formatPlainTimedTranscriptWithMarkers

internal data class TapeTranscriptPrep(
    val isTape: Boolean,
    val precomputedTranscript: String?,
    val priorTapeSegments: List<TapeSegmentFfi>?,
    val tapeSegmentsModified: Boolean,
    val nonSpeechDetected: Boolean,
)

/**
 * Prepares a Tape capture's precomputed transcript via chunked timed
 * Whisper and optional `sherpa-onnx` speaker diarization. Preserves the
 * pre-diarization RAM handoff, cancellation checks, and rollback snapshot.
 */
internal suspend fun prepareTapeTranscript(
    context: Context,
    note: CaptureFfi,
    blobDir: String,
    selection: ProcessSelection,
    retranscribeAudio: Boolean,
    currentTransport: TransportHandle,
    getHandle: () -> CoreHandle?,
    speakerDiarizer: TapeSpeakerDiarizer,
    cancelled: AtomicBoolean,
    unloadEngineBlocking: () -> Unit,
    setDiarizeStage: (ProcessingStage?) -> Unit,
): TapeTranscriptPrep {
    val isTape = note.tags.any {
        it.equals("tape", ignoreCase = true) ||
            it.equals("meeting", ignoreCase = true)
    }
    val audioFilePath = note.audioPath?.takeIf { File(it).isFile }
        ?: note.audioAsset?.let { hash ->
            File(blobDir, hash).takeIf { it.isFile }?.absolutePath
        }
    val registry = ModelRegistry(context)
    val speakerModelPaths = registry.resolveSpeakerModelPaths()
    var precomputedTranscript: String? = null
    var priorTapeSegments: List<TapeSegmentFfi>? = null
    var tapeSegmentsModified = false
    var nonSpeechText: String? = null
    if (shouldRunTapeDiarization(
            isTape = isTape,
            hasAudio = audioFilePath != null,
            existingTranscript = note.transcript,
            retranscribeAudio = retranscribeAudio,
            diarizationEnabled = selection.engineConfig.tapeDiarizationEnabled,
            hasSpeakerModels = speakerModelPaths != null,
            hasSpeechModel = selection.speechModelPath.isNotEmpty(),
        )
    ) {
        val sttThreads = selection.textThreadsBatch
            .coerceAtLeast(selection.textThreads)
            .coerceAtLeast(1)
            .toUInt()
        // Pre-diarization RAM handoff (2027-01-01):
        // chunked Whisper + sherpa-onnx diarization must
        // never stack on top of a resident llama.cpp /
        // LiteRT-LM engine — free it fully first; the
        // Stage 2 pass below reloads the selected text
        // engine as needed. Non-Tape captures keep their
        // warm resident LLM (this block is Tape-only).
        unloadEngineBlocking()
        val timedResult = runCatching {
            currentTransport.transcribeWavChunkedTimed(
                captureId = note.id,
                speechModelPath = selection.speechModelPath,
                wavPath = audioFilePath!!,
                threads = sttThreads,
                initialPrompt = null,
            )
        }
        if (cancelled.get()) {
            throw CancellationException("capture processing cancelled")
        }
        val timedSegments = timedResult.getOrNull()
        if (timedResult.isFailure) {
            val errClass = timedResult.exceptionOrNull()?.javaClass?.simpleName
                ?: "unknown"
            Log.w(
                "CaptureProcessor",
                "timed whisper failed ($errClass); falling back to standard transcribe",
            )
        } else if (!timedSegments.isNullOrEmpty()) {
            val detectedNonSpeech = nonSpeechJoinedTranscript(timedSegments)
            nonSpeechText = detectedNonSpeech
            if (detectedNonSpeech != null) {
                Log.i(
                    "CaptureProcessor",
                    "skipping speaker diarization for bracket-only non-speech transcript",
                )
                precomputedTranscript = detectedNonSpeech
            } else {
                setDiarizeStage(ProcessingStage(note.id, "diarize", 0, 0))
                val diarizeResult = try {
                    runCatching {
                        speakerDiarizer.diarize(
                            segModelPath = speakerModelPaths!!.segmentationPath,
                            embModelPath = speakerModelPaths.embeddingPath,
                            wavPath = audioFilePath!!,
                        )
                    }
                } finally {
                    setDiarizeStage(null)
                }
                if (cancelled.get()) {
                    throw CancellationException("capture processing cancelled")
                }
                val diarized = diarizeResult.getOrNull()
                val currentCore = getHandle()
                if (diarized != null && diarized.turns.isNotEmpty() &&
                    currentCore != null
                ) {
                    if (note.aiStatus == "completed") {
                        priorTapeSegments = runCatching {
                            currentCore.listTapeSegments(note.id)
                        }.getOrNull()
                    }
                    val alignedResult = runCatching {
                        currentCore.alignAndStoreTapeSpeakers(
                            captureId = note.id,
                            timedSegments = timedSegments,
                            turns = diarized.turns,
                            clusters = diarized.clusters,
                        )
                    }
                    precomputedTranscript = alignedResult.getOrNull()
                        ?.takeIf { it.isNotBlank() }
                    if (precomputedTranscript != null) {
                        tapeSegmentsModified = true
                    } else {
                        restoreTapeSegmentsIfModified(
                            currentCore,
                            note.id,
                            priorTapeSegments,
                        )
                        Log.w(
                            "CaptureProcessor",
                            "speaker alignment fallback (${alignedResult.exceptionOrNull()?.javaClass?.simpleName ?: "empty"})",
                        )
                        precomputedTranscript =
                            formatPlainTimedTranscriptWithMarkers(
                                timedSegments,
                                dev.essencia.mobile.capture.parseTimestampMarkers(note.body)
                                    .map { it.timestampMs.toULong() },
                            )
                    }
                } else {
                    val reason = diarizeResult.exceptionOrNull()?.javaClass?.simpleName
                        ?: "turns=0"
                    Log.w(
                        "CaptureProcessor",
                        "speaker diarization fallback ($reason)",
                    )
                    precomputedTranscript = formatPlainTimedTranscriptWithMarkers(
                        timedSegments,
                        dev.essencia.mobile.capture.parseTimestampMarkers(note.body)
                            .map { it.timestampMs.toULong() },
                    )
                }
            }
        }
    }
    return TapeTranscriptPrep(
        isTape = isTape,
        precomputedTranscript = precomputedTranscript,
        priorTapeSegments = priorTapeSegments,
        tapeSegmentsModified = tapeSegmentsModified,
        nonSpeechDetected = nonSpeechText != null,
    )
}
