package dev.essencia.mobile.home

import java.util.Locale

/** Logcat tag for exact JNI init errors (`adb logcat -s EssenciaLiteRt:*`). */
internal const val LITERT_LOG_TAG = "EssenciaLiteRt"

/** LiteRT-LM backend choice for one engine slot (experimental
 *  engine, 2026-12-19). */
enum class LiteRtBackend(val label: String) {
    GPU("GPU"),
    CPU("CPU"),
}

/** One init attempt: the text + vision backend pair tried together.
 *  The factory walks bounded [LiteRtEngineVariant] retries inside one
 *  rung (MTP ON -> MTP OFF for bundles without an MTP drafter;
 *  visionBackend -> null for text-only bundles) before the driver
 *  moves to the next backend rung. */
data class LiteRtBackendAttempt(
    val label: String,
    val text: LiteRtBackend,
    val vision: LiteRtBackend?,
)

/** Pure fallback planning: the three-step ladder the driver walks on
 *  init. Unit-tested without any native library. */
object LiteRtFallbackPlanner {
    fun attempts(preferGpu: Boolean = true): List<LiteRtBackendAttempt> =
        if (preferGpu) {
            listOf(
                LiteRtBackendAttempt("GPU", LiteRtBackend.GPU, LiteRtBackend.GPU),
                LiteRtBackendAttempt("GPU+CPU", LiteRtBackend.GPU, LiteRtBackend.CPU),
                LiteRtBackendAttempt("CPU", LiteRtBackend.CPU, LiteRtBackend.CPU),
            )
        } else {
            listOf(
                LiteRtBackendAttempt("CPU", LiteRtBackend.CPU, LiteRtBackend.CPU),
            )
        }
}

/** One engine init inside a rung: the MTP speculative-decoding mode
 *  and whether the vision backend is requested at all. */
data class LiteRtEngineVariant(val mtp: Boolean, val useVision: Boolean)

/** Pure per-rung variant plan walked inside one factory create():
 *  MTP ON first, then MTP OFF when the bundle has no MTP drafter, then
 *  the same pair with visionBackend = null when the vision init fails
 *  (text-only bundle). Text-only probes (or a null ladder vision slot)
 *  skip the vision variants outright — bounded, never unbounded. */
internal fun engineVariantsFor(
    attempt: LiteRtBackendAttempt,
    visionProbe: LiteRtVisionProbe,
): List<LiteRtEngineVariant> {
    val wantVision = attempt.vision != null && visionProbe != LiteRtVisionProbe.TEXT_ONLY
    val variants = mutableListOf<LiteRtEngineVariant>()
    for (useVision in listOf(wantVision, false)) {
        for (mtp in listOf(true, false)) {
            val variant = LiteRtEngineVariant(mtp = mtp, useVision = useVision)
            if (variant !in variants) variants += variant
        }
    }
    return variants
}

/** Outcome of the pure [visionProbeResult] decision the factory makes
 *  per attempt: use the attempt's vision backend, omit it (the bundle
 *  is text-only), or keep it optimistically because the metadata probe
 *  threw (a failed vision init then retries with visionBackend = null
 *  inside the factory). */
enum class LiteRtVisionProbe { DECLARED, TEXT_ONLY, UNKNOWN }

/** Pure vision-capability mapping from the SDK metadata probe:
 *  `null` info (probe threw) stays UNKNOWN — optimistic vision, with
 *  the factory's null-vision retry as the honest fallback. */
internal fun visionProbeResult(visionDeclared: Boolean?, probeThrew: Boolean): LiteRtVisionProbe = when {
    probeThrew -> LiteRtVisionProbe.UNKNOWN
    visionDeclared == true -> LiteRtVisionProbe.DECLARED
    else -> LiteRtVisionProbe.TEXT_ONLY
}

/** Result of [LiteRtEngineDriver.probe] for the Test engine UI. */
sealed interface LiteRtProbeResult {
    data class Success(
        val backendLabel: String,
        val elapsedMs: Long,
        val tokenCount: Int,
        val firstTokenMs: Long,
        val decodeTokPerSec: Double?,
        /** False when the active bundle has no vision encoder (the
         *  factory dropped visionBackend); drives the "text-only"
         *  marker in [formatLiteRtEngineCheck]. */
        val supportsVision: Boolean = true,
        /** True when MTP speculative decoding stayed active (the ON
         *  rung initialized); the marker for "MTP" in
         *  [formatLiteRtEngineCheck]. */
        val speculativeActive: Boolean = false,
    ) : LiteRtProbeResult

    data class Failure(val message: String) : LiteRtProbeResult
}

/** Timing of one streamed generation (engine-check parity with the
 *  llama.cpp bench, `essencia-inference/src/bench.rs`): the SDK
 *  streams one decoded token per `onMessage` chunk (end-of-turn
 *  messages carry a `finishReason` and no content and are skipped),
 *  so chunk count IS the token count — the same measure the Gallery
 *  metrics tracker uses for TTFT. Nanosecond precision: the decode
 *  window is the (tokenCount - 1) inter-token interval, so ms would
 *  quantize short windows. With MTP speculative decoding a chunk may
 *  carry several tokens, so the native `BenchmarkInfo` counters
 *  ([nativeDecodeTokenCount]/[nativeDecodeTokPerSec], litertlm-android
 *  0.21.0) win whenever they are populated — the chunk math is the
 *  fallback only. */
data class LiteRtGenerationStats(
    val tokenCount: Int,
    val firstTokenMs: Long,
    val decodeNs: Long,
    /** Native decode rate (tok/s) from `Conversation.getBenchmarkInfo()`;
     *  null when the SDK did not report one. */
    val nativeDecodeTokPerSec: Double? = null,
    /** Native decode token count (MTP-safe); 0 when not reported. */
    val nativeDecodeTokenCount: Int = 0,
)

/** Engine-check summary in the llama.cpp bench shape
 *  (`{backend} · decode X tok/s · first token Y ms`); threads/prefill
 *  are omitted honestly — the LiteRT SDK exposes neither a thread
 *  count nor a prompt tokenizer. Pure — unit-tested. */
internal fun formatLiteRtEngineCheck(result: LiteRtProbeResult.Success): String =
    buildString {
        append(result.backendLabel)
        result.decodeTokPerSec?.let {
            append(" · decode ").append(String.format(Locale.US, "%.0f", it)).append(" tok/s")
        }
        append(" · first token ").append(result.firstTokenMs).append(" ms")
        append(" · ").append(result.tokenCount).append(" tokens")
        if (!result.supportsVision) append(" · text-only")
        if (result.speculativeActive) append(" · MTP")
    }

/**
 * One initialized LiteRT-LM engine + its one-shot generation. The
 * driver only ever sees this interface, so JVM unit tests run the
 * whole lifecycle (GPU->CPU fallback, idempotent close, never closing
 * a failed engine) against a fake — no `.so` needed.
 */
internal interface LiteRtEngineSession {
    val backendLabel: String

    /** False when the bundle has no vision encoder (the factory
     *  omitted visionBackend); [generate] then rejects an imagePath
     *  with an honest error instead of a native crash. */
    val supportsVision: Boolean

    /** True when MTP speculative decoding is active for this session
     *  (the factory's ON attempt initialized; an MTP-less bundle fell
     *  back to OFF). Reported by probe()/the engine-check summary. */
    val speculativeActive: Boolean

    fun generate(
        systemPrompt: String,
        userText: String,
        imagePath: String?,
        maxTokens: Int,
        temperature: Float,
    ): String

    /** Streaming variant for the engine check: same one-shot turn,
     *  but timed per token (TTFT + decode window). Text-only. */
    fun generateTimed(
        systemPrompt: String,
        userText: String,
        maxTokens: Int,
        temperature: Float,
    ): LiteRtGenerationStats

    /** Streaming variant for the grounded Ask Vault (ADR-0109 §5):
     *  same one-shot turn, but each decoded chunk goes to [onToken].
     *  Returning `false` from [onToken], or [cancelFlag] turning true,
     *  stops the stream early — the conversation is closed and the
     *  partial accumulated text is returned (cancellation is never an
     *  error). [topK] > 1 enables sampling for conversational replies;
     *  extraction stays strictly greedy via [generate]. Text-only. */
    fun generateStream(
        systemPrompt: String,
        userText: String,
        maxTokens: Int,
        temperature: Float,
        topK: Int,
        cancelFlag: () -> Boolean,
        onToken: (String) -> Boolean,
    ): String

    fun close()
}

/** Creates sessions for one ladder attempt. Throws on any failure
 *  (init rejected, JNI error, missing native lib); the driver walks
 *  [LiteRtFallbackPlanner.attempts] until one succeeds. */
internal fun interface LiteRtSessionFactory {
    fun create(
        modelPath: String,
        cacheDir: String,
        attempt: LiteRtBackendAttempt,
    ): LiteRtEngineSession
}

