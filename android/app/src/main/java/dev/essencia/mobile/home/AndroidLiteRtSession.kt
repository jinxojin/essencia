package dev.essencia.mobile.home

import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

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
            val text = reply.contents.contents
                .mapNotNull { content -> (content as? Content.Text)?.text }
                .joinToString("")
            
            // Check for empty/blank reply and log finishReason metadata.
            if (text.isBlank()) {
                Log.w(LITERT_LOG_TAG, "empty reply finishReason=${reply.finishReason}")
                throw IllegalStateException("empty reply (finishReason=${reply.finishReason})")
            }
            
            val finish = reply.finishReason?.trim()?.lowercase()
            if (finish != null && finish != "stop") {
                Log.w(
                    LITERT_LOG_TAG,
                    "non-stop finishReason=${reply.finishReason} maxOutputToken=$maxTokens chars=${text.length}",
                )
            }
            
            return text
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
      *  conversation once — when the native stream has finished, and if
      *  it has not finished when the stream method returns, the close is
      *  deferred to [closeExecutor] so a stuck native callback can never
      *  block the caller. Partial text is returned — a stop is never an
      *  error, while a genuine stream failure still throws. Sampling:
      *  [topK] > 1 steers the conversational reply; extraction never
      *  comes through here. */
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
        // Deadlock-safe close (2026-12-30 Pass 1.3): the native stream
        // may still own the conversation callback when this method
        // returns (a stuck cancelProcess), so `close()` is deferred to
        // the daemon close executor once the native side finishes.
        val nativeFinished = AtomicBoolean(false)
        val deferClose = AtomicBoolean(false)
        var streamStarted = false
        val deadlineNs = System.nanoTime() +
            TimeUnit.SECONDS.toNanos(LITERT_ASK_STREAM_TIMEOUT_SECONDS)
        try {
            conversation.sendMessageStream(
                Contents.of(userText),
                object : MessageCallback {
                    override fun onMessage(message: Message) {
                        // Stop during prefill or mid-stream: never
                        // accumulate or push a late chunk — the executor
                        // thread runs cancelProcess() for the stop.
                        if (stopped.get() || cancelFlag()) {
                            stopped.set(true)
                            return
                        }
                        // End-of-turn messages carry a finishReason
                        // and no content — never tokens.
                        if (message.finishReason != null) return
                        val chunk = message.contents.contents
                            .mapNotNull { content -> (content as? Content.Text)?.text }
                            .joinToString("")
                        if (chunk.isEmpty()) return
                        accumulated.append(chunk)
                        if (!onToken(chunk)) {
                            // Never call close() or cancelProcess() from
                            // inside the native callback thread (deadlocks
                            // litertlm-android's conversation mutex).
                            stopped.set(true)
                        }
                    }

                    override fun onDone() {
                        nativeFinished.set(true)
                        done.countDown()
                        if (deferClose.compareAndSet(true, false)) {
                            closeExecutor.execute { closeQuietly(conversation) }
                        }
                    }

                    override fun onError(throwable: Throwable) {
                        streamError[0] = throwable
                        nativeFinished.set(true)
                        done.countDown()
                        if (deferClose.compareAndSet(true, false)) {
                            closeExecutor.execute { closeQuietly(conversation) }
                        }
                    }
                },
            )
            streamStarted = true
            // Poll in short slices so Stop works both mid-stream AND
            // during prefill ("Thinking…") before the first token,
            // calling cancelProcess() strictly from this executor thread.
            var timedOut = false
            while (!done.await(LITERT_STREAM_POLL_MS, TimeUnit.MILLISECONDS)) {
                if (stopped.get() || cancelFlag()) {
                    stopped.set(true)
                    runCatching { if (conversation.isAlive) conversation.cancelProcess() }
                    done.await(LITERT_CANCEL_GRACE_MS, TimeUnit.MILLISECONDS)
                    break
                }
                if (System.nanoTime() >= deadlineNs) {
                    timedOut = true
                    runCatching { if (conversation.isAlive) conversation.cancelProcess() }
                    done.await(LITERT_CANCEL_GRACE_MS, TimeUnit.MILLISECONDS)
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
            // Close exactly once: inline when the stream never started
            // or the native side already finished; otherwise defer to
            // [closeExecutor] (re-checking the finish flag so a finish
            // racing this block still lands the close).
            if (!streamStarted || nativeFinished.get()) {
                closeQuietly(conversation)
            } else {
                deferClose.set(true)
                if (nativeFinished.get() && deferClose.compareAndSet(true, false)) {
                    closeQuietly(conversation)
                }
            }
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

    companion object {
        /** Daemon single-thread executor for deferred conversation
          *  closes (2026-12-30 Pass 1.3): a cancelled stream whose native
          *  callback is still stuck must never block the caller's thread
          *  in `finally` — the close runs here once the native side
          *  finishes. Daemon so a pending close never holds the process. */
        private val closeExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "essencia-litert-close").apply { isDaemon = true }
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
 *  before the deferred close runs (2026-12-30 Pass 1.3: shortened from
 *  10 s — a cancelled turn returns promptly, and any late native finish
 *  is absorbed by the deferred-close executor). */
internal const val LITERT_CANCEL_GRACE_MS = 1_500L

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
