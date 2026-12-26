package dev.essencia.mobile.home

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Process
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.BenchmarkInfo
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.ModelInfo
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.SpeculativeDecodingConfig
import com.google.ai.edge.litertlm.SpeculativeDecodingMode
import com.google.ai.edge.litertlm.ThinkingConfig
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import uniffi.essencia_mobile.ExternalLlmDriver
import uniffi.essencia_mobile.InferenceFfiException

/** Logcat tag for exact JNI init errors (`adb logcat -s EssenciaLiteRt:*`). */
private const val LITERT_LOG_TAG = "EssenciaLiteRt"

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

/**
 * Experimental LiteRT-LM engine driver (built-in Gemma 4 E2B or an
 * imported `.litertlm` bundle), exposed to Rust as the UniFFI
 * `ExternalLlmDriver` foreign callback so every prompt stage still
 * runs through pipeline.rs/extraction.rs — only the raw generation
 * call crosses into this class.
 *
 * Lifecycle rules (all engine calls live on ONE single-thread
 * executor, so Rust's IO thread never touches native state directly):
 * - init walks the GPU -> GPU+CPU -> CPU ladder; a failed attempt's
 *   engine is never closed (its `initialize()` threw — `close()`
 *   would throw too), it is simply dropped; every attempt failure is
 *   recorded in [lastError] and logged to `EssenciaLiteRt`;
 * - `initialized`/`closed` are tracked so [release]/[close] are
 *   idempotent and never double-close;
 * - [release] is the RAM mutual-exclusion hook: the Rust pipeline
 *   calls it before whisper loads, so the two engines never hold
 *   model memory at once (the next generate re-inits lazily);
 * - `audioBackend = null` and `ThinkingConfig(enableThinking = false)`
 *   are pinned: Whisper handles audio for every engine, and the
 *   extraction prompts own the JSON contract.
 */
internal class LiteRtEngineDriver(
    private val modelFile: File,
    private val cacheDir: File,
    private val sessionFactory: LiteRtSessionFactory = AndroidLiteRtSessionFactory(),
    private val preferGpu: Boolean = true,
) : ExternalLlmDriver {

    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(
            {
                if (!preferGpu) {
                    runCatching {
                        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                    }
                }
                runnable.run()
            },
            "essencia-litert-engine",
        ).apply { isDaemon = true }
    }

    // All mutation happens inside executor tasks (single thread) or
    // before the executor starts; reads from other threads go through
    // the volatile snapshots below for Settings diagnostics.
    private var session: LiteRtEngineSession? = null
    private var closed = false

    @Volatile
    var initialized: Boolean = false
        private set

    @Volatile
    var activeBackend: String? = null
        private set

    @Volatile
    var lastError: String? = null
        private set

    /** True after [close] ran (terminal: no further use). */
    val isClosed: Boolean get() = closed

    override fun generate(
        systemPrompt: String,
        userText: String,
        imagePath: String?,
        maxTokens: UInt,
        temperature: Float,
        enableReasoning: Boolean,
    ): String {
        if (closed) throw InferenceFfiException.Failure("LiteRT-LM engine is closed")
        return try {
            executor.submit<String> {
                if (!preferGpu) {
                    runCatching {
                        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                    }
                }
                val active = ensureReady()
                active.generate(
                    systemPrompt = systemPrompt,
                    userText = userText,
                    imagePath = imagePath,
                    maxTokens = maxTokens.toInt().coerceAtLeast(1),
                    temperature = temperature,
                )
            }.get()
        } catch (e: ExecutionException) {
            throw InferenceFfiException.Failure(
                e.cause?.message?.takeIf { it.isNotBlank() } ?: "generation failed",
            )
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InferenceFfiException.Failure("generation interrupted")
        }
    }

    /** Ask Vault grounded streaming turn (ADR-0109 §5): one grounded
      *  Q&A turn on the driver's single-thread executor with each
      *  decoded chunk pushed through [onToken]; [cancelFlag]/`false`
      *  from [onToken] stop the stream early and the partial text is
      *  returned. Same executor serialization as [generate] — the
      *  caller runs this off the main thread. */
    fun generateStream(
        systemPrompt: String,
        userText: String,
        maxTokens: Int,
        temperature: Float,
        topK: Int,
        cancelFlag: () -> Boolean,
        onToken: (String) -> Boolean,
    ): String {
        if (closed) throw InferenceFfiException.Failure("LiteRT-LM engine is closed")
        return try {
            executor.submit<String> {
                val active = ensureReady()
                active.generateStream(
                    systemPrompt = systemPrompt,
                    userText = userText,
                    maxTokens = maxTokens.coerceAtLeast(1),
                    temperature = temperature,
                    topK = topK,
                    cancelFlag = cancelFlag,
                    onToken = onToken,
                )
            }.get()
        } catch (e: ExecutionException) {
            throw InferenceFfiException.Failure(
                e.cause?.message?.takeIf { it.isNotBlank() } ?: "generation failed",
            )
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InferenceFfiException.Failure("generation interrupted")
        }
    }

    /** Synchronous engine check (Settings "Test engine"): initializes
      *  if needed, runs a discarded warmup turn (kernels/allocator hot,
      *  same as the llama.cpp bench warmup), then one streamed
      *  text-only generation on the driver's single-thread executor
      *  timed per token — the llama.cpp bench parity (decode tok/s over
      *  the (tokenCount - 1) inter-token intervals + first-token ms),
      *  with no threads/prefill claims the SDK cannot back. Never
      *  throws — every failure comes back as [LiteRtProbeResult.Failure]
      *  and lands in [lastError] for the inline UI + logcat. */
    fun probe(): LiteRtProbeResult {
        if (closed) return LiteRtProbeResult.Failure("LiteRT-LM engine is closed")
        return try {
            executor.submit<LiteRtProbeResult> {
                try {
                    val active = ensureReady()
                    // Discarded warmup turn: first inference after init
                    // pays JIT/allocator/kernel warmup; the timed turn
                    // must not measure that.
                    active.generate(
                        systemPrompt = "",
                        userText = LITERT_WARMUP_PROMPT,
                        imagePath = null,
                        maxTokens = LITERT_WARMUP_MAX_TOKENS,
                        temperature = 0.0f,
                    )
                    val timedStartedAt = System.currentTimeMillis()
                    val stats = active.generateTimed(
                        systemPrompt = "",
                        userText = LITERT_PROBE_PROMPT,
                        maxTokens = LITERT_PROBE_MAX_TOKENS,
                        temperature = 0.0f,
                    )
                    lastError = null
                    // MTP-safe token count: the native benchmark's
                    // decode count wins when populated (one streamed
                    // chunk may carry several speculative tokens);
                    // the chunk count is the fallback only.
                    val tokenCount = if (stats.nativeDecodeTokenCount > 0) {
                        stats.nativeDecodeTokenCount
                    } else {
                        stats.tokenCount
                    }
                    // Native BenchmarkInfo rate first (litertlm-android
                    // 0.21.0 counts every speculative token, so it never
                    // under-reports MTP multi-token chunks); strictly
                    // (tokenCount - 1) inter-token intervals otherwise —
                    // token 0 ends the prefill wait, it is not decode.
                    val nativeRate = stats.nativeDecodeTokPerSec
                    val decodeTokPerSec = if (
                        nativeRate != null &&
                        nativeRate.isFinite() &&
                        nativeRate > 0.0
                    ) {
                        nativeRate
                    } else if (tokenCount > 1 && stats.decodeNs > 0L) {
                        (tokenCount - 1) * 1_000_000_000.0 / stats.decodeNs.toDouble()
                    } else {
                        null
                    }
                    LiteRtProbeResult.Success(
                        backendLabel = active.backendLabel,
                        // Wall time of the timed turn itself — the
                        // warmup and init stay outside the measurement.
                        elapsedMs = System.currentTimeMillis() - timedStartedAt,
                        tokenCount = tokenCount,
                        firstTokenMs = stats.firstTokenMs,
                        decodeTokPerSec = decodeTokPerSec,
                        supportsVision = active.supportsVision,
                        speculativeActive = active.speculativeActive,
                    )
                } catch (e: Throwable) {
                    val message = e.message?.takeIf { it.isNotBlank() }
                        ?: e.javaClass.simpleName
                    lastError = message
                    LiteRtProbeResult.Failure(message)
                }
            }.get()
        } catch (e: ExecutionException) {
            LiteRtProbeResult.Failure(
                e.cause?.message?.takeIf { it.isNotBlank() } ?: "probe failed",
            )
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            LiteRtProbeResult.Failure("probe interrupted")
        }
    }

    /** RAM mutual-exclusion hook (Rust calls this before whisper):
      *  close the engine, keep the driver reusable (next generate
      *  re-inits). Idempotent; never throws. */
    override fun release() {
        if (closed) return
        try {
            executor.submit { closeSessionInternal() }.get()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: ExecutionException) {
            // Session close is best-effort; a stuck native close must
            // never fail the whisper stage that follows.
            lastError = e.cause?.message
        }
    }

    /** Terminal teardown (engine switch away from Experimental):
      *  idempotent, shuts the executor down after the close task. */
    fun close() {
        if (closed) return
        closed = true
        try {
            executor.submit { closeSessionInternal() }.get()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: ExecutionException) {
            lastError = e.cause?.message
        } finally {
            executor.shutdown()
        }
    }

    /** Executor-internal: init walking the GPU -> GPU+CPU -> CPU ladder. */
    private fun ensureReady(): LiteRtEngineSession {
        session?.let { return it }
        // Device finding: Engine.initialize() writes compiled cache
        // files; a missing directory fails every backend before it
        // can run. Create it defensively (CaptureProcessor also hands
        // in an already-created dir under context.cacheDir).
        cacheDir.mkdirs()
        val errors = mutableListOf<String>()
        for (attempt in LiteRtFallbackPlanner.attempts(preferGpu)) {
            try {
                val created = sessionFactory.create(
                    modelPath = modelFile.absolutePath,
                    cacheDir = cacheDir.absolutePath,
                    attempt = attempt,
                )
                session = created
                initialized = true
                runCatching {
                    Log.i(
                        LITERT_LOG_TAG,
                        "initialized backend=${created.backendLabel} preferGpu=$preferGpu",
                    )
                }
                activeBackend = created.backendLabel
                lastError = null
                return created
            } catch (e: Throwable) {
                // Failed attempt: never close() it (its initialize()
                // threw; Engine.close() would throw IllegalStateException
                // on an uninitialized engine). Drop and try next.
                val detail = "${attempt.label}: ${e.message ?: e.javaClass.simpleName}"
                errors += detail
                // Exact JNI error to `adb logcat -s EssenciaLiteRt:*`.
                // runCatching: android.util.Log is not mocked in plain
                // JVM unit tests — logging must never break a test.
                runCatching { Log.e(LITERT_LOG_TAG, detail) }
                initialized = false
                activeBackend = null
            }
        }
        val summary = errors.joinToString("; ")
        lastError = summary
        throw LiteRtInitException(summary)
    }

    /** Executor-internal: release the session; idempotent. */
    private fun closeSessionInternal() {
        val current = session
        session = null
        initialized = false
        activeBackend = null
        if (current != null) {
            runCatching { current.close() }
        }
    }

    /** Init exhaustion: every backend attempt failed. Carries the
      *  secret-free per-backend errors for the Settings status. */
    class LiteRtInitException(message: String) : Exception(message)
}

/**
 * Real SDK factory: builds one [Engine] per rung, walking the bounded
 * [engineVariantsFor] variant plan (MTP ON -> MTP OFF -> vision-less
 * retries) until `initialize()` succeeds. A failed variant's engine is
 * never closed (its handle is null after a thrown initialize) — it is
 * simply dropped for GC; total exhaustion propagates to the driver,
 * which walks [LiteRtFallbackPlanner.attempts].
 */
internal class AndroidLiteRtSessionFactory : LiteRtSessionFactory {
    @OptIn(ExperimentalApi::class)
    override fun create(
        modelPath: String,
        cacheDir: String,
        attempt: LiteRtBackendAttempt,
    ): LiteRtEngineSession {
        // Defensive: initialize() writes compiled cache files here.
        File(cacheDir).mkdirs()
        // Text-only bundles: probe the bundle metadata once per rung;
        // a confirmed text-only bundle omits visionBackend from the
        // first init instead of paying a failed vision init.
        val visionProbe = probeVisionModel(modelPath)
        var lastError: Throwable? = null
        for (variant in engineVariantsFor(attempt, visionProbe)) {
            val visionBackend = if (variant.useVision && attempt.vision != null) {
                backendOf(attempt.vision)
            } else {
                null
            }
            val engine = Engine(
                EngineConfig(
                    modelPath = modelPath,
                    backend = backendOf(attempt.text),
                    // Text-only fallback: null omits the vision
                    // encoder entirely (verified 0.21.0 API).
                    visionBackend = visionBackend,
                    // Pinned: Whisper (native_whisper) owns audio for
                    // every engine — LiteRT-LM never gets an audio backend.
                    audioBackend = null,
                    maxNumTokens = LITERT_MAX_NUM_TOKENS,
                    cacheDir = cacheDir,
                    // MTP speculative decoding (litertlm-android
                    // 0.21.0): ON first, OFF when the bundle has no MTP
                    // drafter (initialize() throws) — logged below.
                    speculativeDecodingConfig = speculativeConfigOf(variant.mtp),
                ),
            )
            try {
                // Native BenchmarkInfo counters are read ONLY inside
                // Engine.initialize() (javap-verified on the 0.21.0 api
                // jar), so the gate must be on for the duration of init —
                // toggling it later around conversations is ineffective.
                val prevBenchmark = ExperimentalFlags.enableBenchmark
                ExperimentalFlags.enableBenchmark = true
                try {
                    // Throws LiteRtLmJniException / IllegalStateException /
                    // UnsatisfiedLinkError on an unusable variant.
                    engine.initialize()
                } finally {
                    ExperimentalFlags.enableBenchmark = prevBenchmark
                }
                return AndroidLiteRtSession(
                    engine = engine,
                    label = attempt.label,
                    supportsVision = visionBackend != null,
                    speculativeActive = variant.mtp,
                )
            } catch (e: Throwable) {
                lastError = e
                // Every fallback is visible in `adb logcat -s
                // EssenciaLiteRt:*` — runCatching keeps JVM tests safe.
                runCatching {
                    Log.w(
                        LITERT_LOG_TAG,
                        "${attempt.label} variant mtp=${variant.mtp} " +
                            "vision=${variant.useVision} failed: " +
                            "${e.message ?: e.javaClass.simpleName}",
                    )
                }
            }
        }
        throw lastError ?: IllegalStateException("${attempt.label} engine init failed")
    }

    /** Bundle metadata probe: does the `.litertlm` declare a vision
     *  encoder? Auto-close + runCatching — a probe that throws stays
     *  UNKNOWN (optimistic vision, null-vision retry covers it). */
    private fun probeVisionModel(modelPath: String): LiteRtVisionProbe = runCatching {
        ModelInfo.from(modelPath).use { info ->
            visionProbeResult(info.inputModalities().vision, probeThrew = false)
        }
    }.getOrElse { LiteRtVisionProbe.UNKNOWN }

    companion object {
        /** KV-cache budget pinned by the task contract. */
        const val LITERT_MAX_NUM_TOKENS = 4096
    }
}

/** MTP speculative-decoding config for one variant: ON requests the
 *  multi-token drafter (lenience default), OFF is standard decoding. */
internal fun speculativeConfigOf(mtp: Boolean): SpeculativeDecodingConfig =
    SpeculativeDecodingConfig(
        mode = if (mtp) SpeculativeDecodingMode.ON else SpeculativeDecodingMode.OFF,
    )

/** CPU thread cap so background captures leave cores for the UI. */
internal const val LITERT_CPU_THREAD_COUNT = 4

/** Pure mapping: ladder backend -> SDK backend instance. */
internal fun backendOf(backend: LiteRtBackend): Backend = when (backend) {
    LiteRtBackend.GPU -> Backend.GPU()
    LiteRtBackend.CPU -> Backend.CPU(threadCount = LITERT_CPU_THREAD_COUNT)
}

/** Session over a fully-initialized [Engine]: one conversation per
 *  generation (system instruction + single user turn), closed right
 *  after so the KV cache never accumulates across captures. [label]
 *  is the ladder rung that produced this session ("GPU", "GPU+CPU",
 *  "CPU") — reported by probe()/activeBackend. [supportsVision] false
 *  marks a text-only bundle; [speculativeActive] marks the MTP
 *  drafter that initialized. */
internal class AndroidLiteRtSession(
    private val engine: Engine,
    private val label: String,
    override val supportsVision: Boolean = true,
    override val speculativeActive: Boolean = false,
) : LiteRtEngineSession {
    override val backendLabel: String get() = label

    override fun generate(
        systemPrompt: String,
        userText: String,
        imagePath: String?,
        maxTokens: Int,
        temperature: Float,
    ): String {
        if (imagePath != null && !supportsVision) {
            // Honest rejection instead of a native crash: the selected
            // bundle has no vision encoder (visionBackend = null).
            throw IllegalStateException(
                "selected LiteRT-LM bundle is text-only (no vision encoder)",
            )
        }
        val userContents = if (imagePath != null) {
            // Device finding: blob paths are extensionless and
            // full-resolution; Content.ImageFile risks patch-limit
            // OOMs and decode failures. Decode regardless of
            // extension, downscale to <= 896 px, encode PNG bytes,
            // and put the image BEFORE the text turn.
            Contents.of(
                Content.ImageBytes(encodeImageForLitert(imagePath)),
                Content.Text(userText),
            )
        } else {
            Contents.of(userText)
        }
        val conversation = newConversation(systemPrompt, maxTokens, temperature)
        try {
            val reply = conversation.sendMessage(Message.user(userContents))
            return reply.contents.contents
                .mapNotNull { content -> (content as? Content.Text)?.text }
                .joinToString("")
        } finally {
            closeQuietly(conversation)
        }
    }

    @OptIn(ExperimentalApi::class)
    override fun generateTimed(
        systemPrompt: String,
        userText: String,
        maxTokens: Int,
        temperature: Float,
    ): LiteRtGenerationStats {
        // Benchmark gating lives at Engine.initialize() (the factory):
        // the SDK reads ExperimentalFlags.enableBenchmark only there, so
        // toggling it around the conversation below is ineffective.
        val conversation = newConversation(systemPrompt, maxTokens, temperature)
        var tokenCount = 0
        // Monotonic clock: wall time can jump (NTP); nanoTime cannot.
        val startNs = System.nanoTime()
        var firstTokenNs = -1L
        var lastTokenNs = -1L
        val streamError = arrayOfNulls<Throwable>(1)
        val done = CountDownLatch(1)
        var benchmark: BenchmarkInfo? = null
        try {
            conversation.sendMessageStream(
                Contents.of(userText),
                object : MessageCallback {
                    override fun onMessage(message: Message) {
                        // End-of-turn messages carry a finishReason
                        // and no content — never tokens.
                        if (message.finishReason != null) return
                        val chunk = message.contents.contents
                            .mapNotNull { content -> (content as? Content.Text)?.text }
                            .joinToString("")
                        if (chunk.isEmpty()) return
                        val now = System.nanoTime()
                        if (firstTokenNs < 0) firstTokenNs = now
                        lastTokenNs = now
                        tokenCount++
                    }

                    override fun onDone() {
                        done.countDown()
                    }

                    override fun onError(throwable: Throwable) {
                        streamError[0] = throwable
                        done.countDown()
                    }
                },
            )
            if (!done.await(LITERT_PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw IllegalStateException(
                    "engine check stream timed out after ${LITERT_PROBE_TIMEOUT_SECONDS}s",
                )
            }
            streamError[0]?.let { throw it }
            // Native counters (MTP-safe): read while the conversation
            // is still alive; a missing/zero report simply leaves the
            // chunk-based math in charge.
            benchmark = runCatching { conversation.getBenchmarkInfo() }.getOrNull()
            // Truthful visibility of the native report (or its absence);
            // runCatching keeps JVM unit tests safe.
            runCatching {
                val b = benchmark
                if (b != null) {
                    Log.i(
                        LITERT_LOG_TAG,
                        "benchmarkInfo decodeTokens=${b.lastDecodeTokenCount} " +
                            "decodeTokPerSec=${b.lastDecodeTokensPerSecond} " +
                            "prefillTokens=${b.lastPrefillTokenCount} " +
                            "ttftS=${b.timeToFirstTokenInSecond}",
                    )
                } else {
                    Log.w(LITERT_LOG_TAG, "benchmarkInfo unavailable (null report) — chunk-math fallback")
                }
            }
        } finally {
            closeQuietly(conversation)
        }
        return LiteRtGenerationStats(
            tokenCount = tokenCount,
            firstTokenMs = if (firstTokenNs < 0) 0 else (firstTokenNs - startNs) / 1_000_000L,
            decodeNs = if (lastTokenNs > firstTokenNs) lastTokenNs - firstTokenNs else 0L,
            nativeDecodeTokPerSec = benchmark?.lastDecodeTokensPerSecond,
            nativeDecodeTokenCount = benchmark?.lastDecodeTokenCount ?: 0,
        )
    }

    /** Ask Vault grounded streaming (ADR-0109 §5): one conversation,
      *  streamed turn. Each content chunk is appended to the accumulator
      *  and pushed through [onToken]; a `false` return or a true
      *  [cancelFlag] cancels via [Conversation.cancelProcess] from the
      *  executor thread (never `close()` inside the native callback,
      *  which deadlocks litertlm-android on the next turn), waits a
      *  bounded grace window for `onDone`/`onError`, and closes the
      *  conversation once in `finally`. Partial text is returned — a
      *  stop is never an error, while a genuine stream failure still
      *  throws. Sampling: [topK] > 1 steers the conversational reply;
      *  extraction never comes through here. */
    @OptIn(ExperimentalApi::class)
    override fun generateStream(
        systemPrompt: String,
        userText: String,
        maxTokens: Int,
        temperature: Float,
        topK: Int,
        cancelFlag: () -> Boolean,
        onToken: (String) -> Boolean,
    ): String {
        val conversation = newConversation(systemPrompt, maxTokens, temperature, topK)
        val accumulated = StringBuffer()
        val done = CountDownLatch(1)
        val streamError = arrayOfNulls<Throwable>(1)
        val stopped = AtomicBoolean(false)
        val deadlineNs = System.nanoTime() +
            TimeUnit.SECONDS.toNanos(LITERT_ASK_STREAM_TIMEOUT_SECONDS)
        try {
            conversation.sendMessageStream(
                Contents.of(userText),
                object : MessageCallback {
                    override fun onMessage(message: Message) {
                        if (stopped.get()) return
                        // End-of-turn messages carry a finishReason
                        // and no content — never tokens.
                        if (message.finishReason != null) return
                        val chunk = message.contents.contents
                            .mapNotNull { content -> (content as? Content.Text)?.text }
                            .joinToString("")
                        if (chunk.isEmpty()) return
                        if (cancelFlag()) {
                            // Stop during prefill or right before this
                            // chunk: do not append or invoke onToken;
                            // let the executor thread run cancelProcess().
                            stopped.set(true)
                            return
                        }
                        accumulated.append(chunk)
                        if (!onToken(chunk)) {
                            // Never call close() or cancelProcess() from
                            // inside the native callback thread (deadlocks
                            // litertlm-android's conversation mutex).
                            stopped.set(true)
                        }
                    }

                    override fun onDone() {
                        done.countDown()
                    }

                    override fun onError(throwable: Throwable) {
                        streamError[0] = throwable
                        done.countDown()
                    }
                },
            )
            // Poll in short slices so Stop works both mid-stream AND
            // during prefill ("Thinking…") before the first token,
            // calling cancelProcess() strictly from this executor thread.
            var timedOut = false
            while (!done.await(LITERT_STREAM_POLL_MS, TimeUnit.MILLISECONDS)) {
                if (stopped.get() || cancelFlag()) {
                    stopped.set(true)
                    runCatching { if (conversation.isAlive) conversation.cancelProcess() }
                    done.await(LITERT_CANCEL_GRACE_SECONDS, TimeUnit.SECONDS)
                    break
                }
                if (System.nanoTime() >= deadlineNs) {
                    timedOut = true
                    runCatching { if (conversation.isAlive) conversation.cancelProcess() }
                    done.await(LITERT_CANCEL_GRACE_SECONDS, TimeUnit.SECONDS)
                    break
                }
            }
            if (timedOut && !stopped.get()) {
                throw IllegalStateException(
                    "ask stream timed out after ${LITERT_ASK_STREAM_TIMEOUT_SECONDS}s",
                )
            }
            // A cancel race may surface as a stream error after the
            // stop — the partial text stays honest, the error does not.
            streamError[0]?.let { if (!stopped.get()) throw it }
        } finally {
            closeQuietly(conversation)
        }
        return accumulated.toString()
    }

    override fun close() {
        engine.close()
    }

    /** One-shot conversation with the extraction-pinned config. */
    private fun newConversation(
        systemPrompt: String,
        maxTokens: Int,
        temperature: Float,
    ) = newConversation(systemPrompt, maxTokens, temperature, topK = 1)

    /** One-shot conversation; [topK] 1 is the greedy extraction pin
      *  (deterministic JSON), > 1 enables the Ask Vault's sampled
      *  conversational decode. Thinking stays pinned off everywhere —
      *  the prompts own the answer contract, not the runtime. */
    private fun newConversation(
        systemPrompt: String,
        maxTokens: Int,
        temperature: Float,
        topK: Int,
    ) = engine.createConversation(
        ConversationConfig(
            systemInstruction = Contents.of(systemPrompt),
            // Greedy decode (topK 1): extraction JSON must be
            // deterministic; temperature only steers any fallback
            // sampling the runtime applies.
            samplerConfig = SamplerConfig(
                topK = topK.coerceAtLeast(1),
                topP = 1.0,
                temperature = temperature.coerceIn(0f, 2f).toDouble(),
            ),
            // Pinned off: the pipeline prompts own the JSON
            // contract; thinking tokens would break it.
            thinkingConfig = ThinkingConfig(enableThinking = false),
            maxOutputToken = maxTokens.coerceAtLeast(1),
            // Mirror the engine-level MTP choice that initialized
            // (0.21.0 ConversationConfig knob) — ON when the drafter
            // stayed active, OFF when the bundle fell back.
            speculativeDecodingConfig = speculativeConfigOf(speculativeActive),
        ),
    )

    private fun closeQuietly(conversation: Conversation) {
        if (conversation.isAlive) {
            runCatching { conversation.close() }
        }
    }
}

/** Longest-side cap for multimodal input (LiteRT-LM patch budget). */
internal const val LITERT_MAX_IMAGE_DIM = 896

/** Engine-check probe turns (llama.cpp bench parity). The warmup turn
 *  is discarded — first inference after init pays JIT/allocator/kernel
 *  warmup, and the timed turn must not measure it. The timed turn is a
 *  fixed ~256-token passage (prefill-dominated, like a real extraction
 *  prompt) followed by "Count from 1 to 60" so the decode rate is
 *  measurable over ~60+ tokens. */
internal const val LITERT_WARMUP_PROMPT = "Reply OK."
internal const val LITERT_WARMUP_MAX_TOKENS = 8
internal const val LITERT_PROBE_PROMPT =
    "You are calibrating a local inference engine on a phone. The following passage is a fixed, deliberate measurement workload: read all of it, then count upward from one.\n" +
        "Essencia keeps every capture on the device first and syncs later. A capture may be text, an audio recording, or a photograph. The phone transcribes audio locally, describes photographs locally, and extracts titles, notes, and tags locally before anything leaves the device. Sync carries sealed bytes to the desktop and back without ever exposing the vault key. The home screen lists what is due today, what is overdue, and what is coming up this week. The library shows every capture in a two column masonry grid, and the inspector sheet opens any item for editing. Search runs over titles, notes, and tags with the same text the extraction pipeline produced. Models, pairing, trash, and appearance settings each live in their own screen so the main tabs stay quiet. The engine check measures prefill and decode throughput so the calibration can pick the fastest backend honestly.\n" +
        "Prefill throughput counts the tokens this prompt consumes per second. Decode throughput counts the tokens the answer produces per second. The engine check ignores the end-of-turn message inside the timed loop so the measurement always covers the streamed token count.\n" +
        "Count from 1 to 60, one number per line."
internal const val LITERT_PROBE_MAX_TOKENS = 96
internal const val LITERT_PROBE_TIMEOUT_SECONDS = 120L

/** Wall-clock cap for one Ask Vault streamed turn (ADR-0109 §5): a
 *  grounded 1–3 sentence answer at the ask token cap cannot approach
 *  this; exceeding it is an honest stream failure, never a hang. */
internal const val LITERT_ASK_STREAM_TIMEOUT_SECONDS = 120L

/** Poll slice for [AndroidLiteRtSession.generateStream] so mid-stream
 *  and prefill cancellation reach `cancelProcess()` promptly. */
internal const val LITERT_STREAM_POLL_MS = 100L

/** Bounded grace wait after `cancelProcess()` for `onDone`/`onError`
 *  before `finally` calls `conversation.close()`. */
internal const val LITERT_CANCEL_GRACE_SECONDS = 10L

/** Decode [imagePath] (extension-independent), downscale so the
 *  longest side is <= [maxDim], and return PNG bytes for
 *  `Content.ImageBytes`. Bitmaps are recycled; throws on decode
 *  failure so the driver's ladder/generation error path sees it. */
internal fun encodeImageForLitert(
    imagePath: String,
    maxDim: Int = LITERT_MAX_IMAGE_DIM,
): ByteArray {
    val decoded = BitmapFactory.decodeFile(imagePath)
        ?: throw IllegalStateException("image decode failed: $imagePath")
    val longest = maxOf(decoded.width, decoded.height)
    val scaled = if (longest <= maxDim) {
        decoded
    } else {
        val ratio = maxDim.toFloat() / longest.toFloat()
        Bitmap.createScaledBitmap(
            decoded,
            maxOf(1, (decoded.width * ratio).toInt()),
            maxOf(1, (decoded.height * ratio).toInt()),
            true,
        )
    }
    val bytes = ByteArrayOutputStream().use { stream ->
        if (!scaled.compress(Bitmap.CompressFormat.PNG, 100, stream)) {
            throw IllegalStateException("image PNG encode failed: $imagePath")
        }
        stream.toByteArray()
    }
    if (scaled !== decoded) scaled.recycle()
    decoded.recycle()
    return bytes
}
