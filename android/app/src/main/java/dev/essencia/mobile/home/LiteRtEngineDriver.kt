package dev.essencia.mobile.home

import android.os.Process
import android.util.Log
import java.io.File
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import uniffi.essencia_mobile.ExternalLlmDriver
import uniffi.essencia_mobile.InferenceFfiException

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

    /** Cooperative Stop for capture processing (inspector): checked on the
      *  executor thread before the engine call AND again on the late
      *  result, so a cancelled run never feeds stale text into the
      *  pipeline. The driver itself is never torn down — [LiteRtDriverHolder]
      *  keeps its resident engine and compiled cache healthy. */
    private val captureCancelled = AtomicBoolean(false)

    /** Flags the in-flight (or next) capture generation as cancelled. */
    fun requestCaptureCancel() {
        captureCancelled.set(true)
    }

    /** Clears the flag for the next capture run (called before a new
      *  process starts, so a stale Stop never aborts a fresh run). */
    fun clearCaptureCancel() {
        captureCancelled.set(false)
    }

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
                // Stop before any session work: a cancelled run never
                // initializes or generates, and the honest Failure unwinds
                // the pipeline's retry ladder without engine time.
                if (captureCancelled.get()) {
                    throw InferenceFfiException.Failure("capture processing cancelled")
                }
                val active = ensureReady()
                val reply = try {
                    active.generate(
                        systemPrompt = systemPrompt,
                        userText = userText,
                        imagePath = imagePath,
                        maxTokens = maxTokens.toInt().coerceAtLeast(1),
                        temperature = temperature,
                    )
                } catch (e: Throwable) {
                    if (captureCancelled.get()) {
                        throw InferenceFfiException.Failure("capture processing cancelled")
                    }
                    val detail = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                    lastError = detail
                    runCatching { Log.e(LITERT_LOG_TAG, "generate failed: $detail") }
                    throw InferenceFfiException.Failure(detail)
                }
                // Late-output guard: a Stop that landed mid-generation
                // discards the reply instead of returning it to the
                // pipeline (the resident engine stays healthy either way).
                if (captureCancelled.get()) {
                    throw InferenceFfiException.Failure("capture processing cancelled")
                }
                lastError = null
                reply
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
                // Instant-Stop gate (2026-12-30 Pass 1.3): a cancel that
                // landed before this task ran never initializes or
                // streams — the honest empty partial stops the turn.
                if (cancelFlag()) return@submit ""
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

