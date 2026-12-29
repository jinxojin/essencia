package dev.essencia.mobile.home

import android.content.Context
import android.content.ContextWrapper
import java.io.File
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.essencia_mobile.InferenceFfiException

/**
 * Experimental LiteRT-LM driver lifecycle (2026-12-19, revised after
 * device findings; MTP + custom-import slice 2026-12-20): the
 * GPU -> GPU+CPU -> CPU ladder with bounded per-rung variant retries
 * (MTP ON -> OFF, visionBackend -> null for text-only bundles),
 * native BenchmarkInfo metric preference, idempotent close,
 * never-close-failed-engine, probe(), and release-before-regenerate —
 * all against a fake factory, no native `.so`, pure JVM.
 */
class LiteRtEngineDriverTest {

    private class FakeSession(
        override val backendLabel: String,
        private val events: MutableList<String>,
        private val timedStats: LiteRtGenerationStats = LiteRtGenerationStats(
            tokenCount = 6,
            firstTokenMs = 120,
            decodeNs = 250_000_000L,
        ),
        override val supportsVision: Boolean = true,
        override val speculativeActive: Boolean = true,
        private val streamChunks: List<String> = listOf("Hello", " vault"),
        private val onGenerate: (() -> String)? = null,
    ) : LiteRtEngineSession {
        override fun generate(
            systemPrompt: String,
            userText: String,
            imagePath: String?,
            maxTokens: Int,
            temperature: Float,
        ): String {
            events += "generate:$backendLabel:$maxTokens"
            return onGenerate?.invoke() ?: "{\"title\":\"fake\"}"
        }

        override fun generateTimed(
            systemPrompt: String,
            userText: String,
            maxTokens: Int,
            temperature: Float,
        ): LiteRtGenerationStats {
            events += "generateTimed:$backendLabel:$maxTokens"
            // 6 tokens over 5 inter-token intervals of 50 ms each
            // (250 ms total) -> (6 - 1) / 0.25 s = 20 tok/s.
            return timedStats
        }

        override fun generateStream(
            systemPrompt: String,
            userText: String,
            maxTokens: Int,
            temperature: Float,
            topK: Int,
            cancelFlag: () -> Boolean,
            onToken: (String) -> Boolean,
        ): String {
            events += "generateStream:$backendLabel:$topK"
            // Mirrors the real session's stop semantics: append, then
            // hand the chunk to onToken; a true cancelFlag or a false
            // onToken return halts with the partial text kept.
            val accumulated = StringBuilder()
            for (chunk in streamChunks) {
                if (cancelFlag()) break
                accumulated.append(chunk)
                if (!onToken(chunk)) break
            }
            return accumulated.toString()
        }

        override fun close() {
            events += "close:$backendLabel"
        }
    }

    /** Factory that fails the attempts in [failLabels] (simulating an
       *  `initialize()` rejection) and records every attempt. */
    private class FakeFactory(
        val failLabels: Set<String>,
        val events: MutableList<String>,
        val timedStats: LiteRtGenerationStats = LiteRtGenerationStats(
            tokenCount = 6,
            firstTokenMs = 120,
            decodeNs = 250_000_000L,
        ),
        val supportsVision: Boolean = true,
        val speculativeActive: Boolean = true,
        val streamChunks: List<String> = listOf("Hello", " vault"),
        val onGenerate: (() -> String)? = null,
    ) : LiteRtSessionFactory {
        override fun create(
            modelPath: String,
            cacheDir: String,
            attempt: LiteRtBackendAttempt,
        ): LiteRtEngineSession {
            events += "init:${attempt.label}"
            if (attempt.label in failLabels) {
                throw RuntimeException("${attempt.label} backend unavailable")
            }
            return FakeSession(
                backendLabel = attempt.label,
                events = events,
                timedStats = timedStats,
                supportsVision = supportsVision,
                speculativeActive = speculativeActive,
                streamChunks = streamChunks,
                onGenerate = onGenerate,
            )
        }
    }

    private fun driver(
        failLabels: Set<String> = emptySet(),
        timedStats: LiteRtGenerationStats = LiteRtGenerationStats(
            tokenCount = 6,
            firstTokenMs = 120,
            decodeNs = 250_000_000L,
        ),
        supportsVision: Boolean = true,
        speculativeActive: Boolean = true,
        streamChunks: List<String> = listOf("Hello", " vault"),
        preferGpu: Boolean = true,
    ): Pair<LiteRtEngineDriver, MutableList<String>> {
        val events = mutableListOf<String>()
        val driver = LiteRtEngineDriver(
            modelFile = File("/models/litert/gemma-4-E2B-it.litertlm"),
            cacheDir = File("/cache"),
            sessionFactory = FakeFactory(
                failLabels,
                events,
                timedStats,
                supportsVision,
                speculativeActive,
                streamChunks,
            ),
            preferGpu = preferGpu,
        )
        return driver to events
    }

    @Test
    fun fallbackLadderIsGpuGpuCpu() {
        val attempts = LiteRtFallbackPlanner.attempts()
        assertEquals(
            listOf("GPU", "GPU+CPU", "CPU"),
            attempts.map { it.label },
        )
        assertEquals(
            listOf(LiteRtBackend.GPU to LiteRtBackend.GPU),
            listOf(attempts[0].text to attempts[0].vision),
        )
        assertEquals(
            LiteRtBackend.GPU,
            attempts[1].text,
        )
        assertEquals(
            LiteRtBackend.CPU,
            attempts[1].vision,
        )
        assertEquals(
            LiteRtBackend.CPU to LiteRtBackend.CPU,
            attempts[2].text to attempts[2].vision,
        )
    }

    @Test
    fun cpuOnlyLadderSkipsGpuWhenPreferGpuIsFalse() {
        val attempts = LiteRtFallbackPlanner.attempts(preferGpu = false)
        assertEquals(1, attempts.size)
        assertEquals("CPU", attempts[0].label)
        assertEquals(LiteRtBackend.CPU, attempts[0].text)
        assertEquals(LiteRtBackend.CPU, attempts[0].vision)

        val (drv, events) = driver(preferGpu = false)
        drv.generate("SYS", "USER", null, 512u, 0.1f, false)
        assertEquals(listOf("init:CPU", "generate:CPU:512"), events)
        assertTrue(events.none { it.contains("GPU") })
        drv.close()
    }

    @Test
    fun cpuBackendIsCappedAtFourThreads() {
        // The SDK's Backend.* classes are Java 25 bytecode and cannot
        // load on the JDK 21 unit-test JVM, so assert the constant that
        // backendOf() passes as Backend.CPU(threadCount = ...).
        assertEquals(4, LITERT_CPU_THREAD_COUNT)
    }

    private class FakeHolderContext(private val cache: File) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getCacheDir(): File = cache
    }

    @Test
    fun driverHolderReusesPerBackendPreferenceAndRecreatesOnSwitch() {
        val cache = java.nio.file.Files.createTempDirectory("litert-holder-test").toFile()
        val model = File(cache, "model.litertlm")
        val context = FakeHolderContext(cache)
        val events = mutableListOf<String>()
        val factory = FakeFactory(emptySet(), events)
        LiteRtDriverHolder.releaseNow()
        try {
            val cpu = LiteRtDriverHolder.acquire(context, model, preferGpu = false, sessionFactory = factory)
            assertSame(
                cpu,
                LiteRtDriverHolder.acquire(context, model, preferGpu = false, sessionFactory = factory),
            )
            assertFalse(cpu.isClosed)
            cpu.generate("SYS", "USER", null, 8u, 0.1f, false)
            assertEquals(listOf("init:CPU", "generate:CPU:8"), events)

            // false -> true closes the CPU driver and builds a GPU-first one.
            events.clear()
            val gpu = LiteRtDriverHolder.acquire(context, model, preferGpu = true, sessionFactory = factory)
            assertNotSame(cpu, gpu)
            assertTrue(cpu.isClosed)
            assertFalse(gpu.isClosed)
            gpu.generate("SYS", "USER", null, 8u, 0.1f, false)
            assertEquals("init:GPU", events.first { it.startsWith("init:") })

            // true -> false closes the GPU driver and builds a CPU-only one.
            events.clear()
            val cpu2 = LiteRtDriverHolder.acquire(context, model, preferGpu = false, sessionFactory = factory)
            assertNotSame(gpu, cpu2)
            assertTrue(gpu.isClosed)
            cpu2.generate("SYS", "USER", null, 8u, 0.1f, false)
            assertEquals(listOf("init:CPU", "generate:CPU:8"), events.filter { !it.startsWith("close:") })

            // releaseNow clears state: the next acquire is a fresh driver.
            LiteRtDriverHolder.releaseNow()
            assertTrue(cpu2.isClosed)
            val fresh = LiteRtDriverHolder.acquire(context, model, preferGpu = false, sessionFactory = factory)
            assertNotSame(cpu2, fresh)
            assertFalse(fresh.isClosed)
        } finally {
            LiteRtDriverHolder.releaseNow()
            cache.deleteRecursively()
        }
    }

    @Test
    fun variantPlanPutsMtpOnFirstAndDropsVisionForTextOnlyBundles() {
        // Vision-capable bundle: MTP ON with vision wins first, then
        // MTP OFF (no drafter), then the same pair without a vision
        // backend (vision init failure) — bounded, never unbounded.
        val gpu = LiteRtBackendAttempt("GPU", LiteRtBackend.GPU, LiteRtBackend.GPU)
        assertEquals(
            listOf(
                LiteRtEngineVariant(mtp = true, useVision = true),
                LiteRtEngineVariant(mtp = false, useVision = true),
                LiteRtEngineVariant(mtp = true, useVision = false),
                LiteRtEngineVariant(mtp = false, useVision = false),
            ),
            engineVariantsFor(gpu, LiteRtVisionProbe.DECLARED),
        )
        // Text-only bundle (metadata says no vision encoder): no
        // vision variants at all — visionBackend = null from the
        // first init, MTP ON still first.
        assertEquals(
            listOf(
                LiteRtEngineVariant(mtp = true, useVision = false),
                LiteRtEngineVariant(mtp = false, useVision = false),
            ),
            engineVariantsFor(gpu, LiteRtVisionProbe.TEXT_ONLY),
        )
        // Probe threw: optimistic vision, same bounded matrix.
        assertEquals(
            engineVariantsFor(gpu, LiteRtVisionProbe.DECLARED),
            engineVariantsFor(gpu, LiteRtVisionProbe.UNKNOWN),
        )
    }

    @Test
    fun visionProbeMappingIsHonest() {
        assertEquals(
            LiteRtVisionProbe.DECLARED,
            visionProbeResult(visionDeclared = true, probeThrew = false),
        )
        assertEquals(
            LiteRtVisionProbe.TEXT_ONLY,
            visionProbeResult(visionDeclared = false, probeThrew = false),
        )
        // A throwing metadata probe stays UNKNOWN (optimistic vision;
        // the factory's null-vision retry is the honest fallback).
        assertEquals(
            LiteRtVisionProbe.UNKNOWN,
            visionProbeResult(visionDeclared = null, probeThrew = true),
        )
    }

    @Test
    fun happyPathUsesFullGpuFirst() {
        val (drv, events) = driver()
        drv.generate("SYS", "USER", null, 1024u, 0.1f, false)
        assertEquals(listOf("init:GPU", "generate:GPU:1024"), events)
        assertEquals("GPU", drv.activeBackend)
        assertTrue(drv.initialized)
        assertNull(drv.lastError)
    }

    @Test
    fun gpuFailureFallsBackToGpuPlusCpuThenCpu() {
        val (drv, events) = driver(failLabels = setOf("GPU"))
        val reply = drv.generate(
            systemPrompt = "SYS",
            userText = "USER",
            imagePath = null,
            maxTokens = 512u,
            temperature = 0.1f,
            enableReasoning = false,
        )
        assertEquals("{\"title\":\"fake\"}", reply)
        assertEquals(
            listOf("init:GPU", "init:GPU+CPU", "generate:GPU+CPU:512"),
            events,
        )
        assertTrue(drv.initialized)
        assertEquals("GPU+CPU", drv.activeBackend)
        assertNull(drv.lastError)
        // The failed GPU attempt was never closed — its initialize()
        // threw, so there is no engine handle to close.
        assertFalse(events.contains("close:GPU"))
    }

    @Test
    fun gpuAndHybridFailureLandOnPureCpu() {
        val (drv, events) = driver(failLabels = setOf("GPU", "GPU+CPU"))
        drv.generate("SYS", "USER", null, 512u, 0.1f, false)
        assertEquals(
            listOf("init:GPU", "init:GPU+CPU", "init:CPU", "generate:CPU:512"),
            events,
        )
        assertEquals("CPU", drv.activeBackend)
    }

    @Test
    fun allAttemptsFailingSurfacesAnHonestLastError() {
        val (drv, events) = driver(
            failLabels = setOf("GPU", "GPU+CPU", "CPU"),
        )
        try {
            drv.generate("SYS", "USER", null, 512u, 0.1f, false)
            throw AssertionError("generate must fail when every attempt fails")
        } catch (e: InferenceFfiException.Failure) {
            assertTrue(e.message?.contains("GPU") == true)
            assertTrue(e.message?.contains("GPU+CPU") == true)
            assertTrue(e.message?.contains("CPU") == true)
            assertTrue(e.message?.contains("backend unavailable") == true)
        }
        assertFalse(drv.initialized)
        assertNull(drv.activeBackend)
        // lastError keeps the underlying per-attempt messages.
        assertTrue(drv.lastError?.contains("GPU backend unavailable") == true)
        assertTrue(drv.lastError?.contains("CPU backend unavailable") == true)
        // Nothing was ever created, so nothing was closed.
        assertEquals(
            listOf("init:GPU", "init:GPU+CPU", "init:CPU"),
            events,
        )
    }

    @Test
    fun probeReturnsSuccessWithActiveBackendLabel() {
        val (drv, events) = driver()
        val result = drv.probe()
        assertTrue(result is LiteRtProbeResult.Success)
        val success = result as LiteRtProbeResult.Success
        assertEquals("GPU", success.backendLabel)
        assertTrue(success.elapsedMs >= 0)
        // Engine check = discarded warmup, then a streamed,
        // per-token-timed turn on the ladder's first rung (bench
        // parity with llama.cpp: warmup prompt caps at 8 tokens,
        // timed turn at 96).
        assertEquals(
            listOf("init:GPU", "generate:GPU:8", "generateTimed:GPU:96"),
            events,
        )
        assertEquals(6, success.tokenCount)
        assertEquals(120L, success.firstTokenMs)
        // (tokenCount - 1) intervals: 5 / 0.25 s = 20 tok/s.
        assertEquals(20.0, success.decodeTokPerSec!!, 0.001)
        assertTrue(drv.initialized)
        assertNull(drv.lastError)
    }

    @Test
    fun probeWarmupPrecedesTimedTurn() {
        val (drv, events) = driver()
        drv.probe()
        // Warmup (non-streaming generate, 8-token cap) must run
        // strictly before the timed streamed turn — never after, and
        // never instead of it.
        val warmupIndex = events.indexOf("generate:GPU:8")
        val timedIndex = events.indexOf("generateTimed:GPU:96")
        assertTrue(warmupIndex >= 0)
        assertTrue(timedIndex > warmupIndex)
    }

    @Test
    fun probeDecodeRateUsesTokenCountMinusOneIntervals() {
        // 11 tokens over 10 intervals of 100 ms -> (11 - 1) / 1 s
        // = 10 tok/s (a tokenCount/decode math would claim 11).
        val (drv, _) = driver(
            timedStats = LiteRtGenerationStats(
                tokenCount = 11,
                firstTokenMs = 200,
                decodeNs = 1_000_000_000L,
            ),
        )
        val success = drv.probe() as LiteRtProbeResult.Success
        assertEquals(10.0, success.decodeTokPerSec!!, 0.001)
    }

    @Test
    fun probeHandlesSingleTokenWithoutDivisionByZero() {
        // tokenCount <= 1 has no inter-token interval: decode rate is
        // honestly null (formatLiteRtEngineCheck then omits it).
        val (drv, _) = driver(
            timedStats = LiteRtGenerationStats(
                tokenCount = 1,
                firstTokenMs = 300,
                decodeNs = 0L,
            ),
        )
        val success = drv.probe() as LiteRtProbeResult.Success
        assertEquals(1, success.tokenCount)
        assertNull(success.decodeTokPerSec)
    }

    @Test
    fun nativeBenchmarkMetricsWinOverChunkMath() {
        // MTP multi-token safety: 6 streamed chunks actually decoded 12
        // tokens at a native 45.3 tok/s — the native BenchmarkInfo
        // counters win over the chunk count and the (tokenCount - 1)
        // interval math (which would claim 20 tok/s over 6 chunks).
        val (drv, _) = driver(
            timedStats = LiteRtGenerationStats(
                tokenCount = 6,
                firstTokenMs = 120,
                decodeNs = 250_000_000L,
                nativeDecodeTokPerSec = 45.3,
                nativeDecodeTokenCount = 12,
            ),
        )
        val success = drv.probe() as LiteRtProbeResult.Success
        assertEquals(45.3, success.decodeTokPerSec!!, 0.001)
        assertEquals(12, success.tokenCount)
        assertTrue(success.elapsedMs >= 0)
    }

    @Test
    fun nonFiniteNativeRateFallsBackToChunkMath() {
        // A non-finite (or <= 0) native rate is never reported: the
        // monotonic chunk math takes over, with no division by zero.
        val (drv, _) = driver(
            timedStats = LiteRtGenerationStats(
                tokenCount = 11,
                firstTokenMs = 200,
                decodeNs = 1_000_000_000L,
                nativeDecodeTokPerSec = Double.NaN,
                nativeDecodeTokenCount = 0,
            ),
        )
        val success = drv.probe() as LiteRtProbeResult.Success
        assertEquals(10.0, success.decodeTokPerSec!!, 0.001)
        assertEquals(11, success.tokenCount)
    }

    @Test
    fun textOnlyAndMtpMarkersLandInProbeResultAndSummary() {
        // supportsVision = false + speculativeActive = false: the
        // summary gains the honest "text-only" marker and drops MTP.
        val (drv, _) = driver(supportsVision = false, speculativeActive = false)
        val success = drv.probe() as LiteRtProbeResult.Success
        assertFalse(success.supportsVision)
        assertFalse(success.speculativeActive)
        assertTrue(
            formatLiteRtEngineCheck(success).endsWith(" · text-only"),
        )
        // MTP active + vision-capable: the "MTP" marker shows.
        val (drv2, _) = driver(supportsVision = true, speculativeActive = true)
        val success2 = drv2.probe() as LiteRtProbeResult.Success
        assertTrue(success2.supportsVision)
        assertTrue(success2.speculativeActive)
        assertTrue(formatLiteRtEngineCheck(success2).endsWith(" · MTP"))
    }

    @Test
    fun engineCheckSummaryMatchesLlamaBenchShape() {
        val summary = formatLiteRtEngineCheck(
            LiteRtProbeResult.Success(
                backendLabel = "GPU",
                elapsedMs = 900,
                tokenCount = 6,
                firstTokenMs = 120,
                decodeTokPerSec = 20.4,
            ),
        )
        assertEquals("GPU · decode 20 tok/s · first token 120 ms · 6 tokens", summary)
    }

    @Test
    fun engineCheckSummaryOmitsDecodeWhenNotMeasurable() {
        val summary = formatLiteRtEngineCheck(
            LiteRtProbeResult.Success(
                backendLabel = "CPU",
                elapsedMs = 900,
                tokenCount = 1,
                firstTokenMs = 300,
                decodeTokPerSec = null,
            ),
        )
        assertEquals("CPU · first token 300 ms · 1 tokens", summary)
    }

    @Test
    fun probeReturnsFailureWithExactMessageWhenAllAttemptsFail() {
        val (drv, _) = driver(failLabels = setOf("GPU", "GPU+CPU", "CPU"))
        val result = drv.probe()
        assertTrue(result is LiteRtProbeResult.Failure)
        val failure = result as LiteRtProbeResult.Failure
        assertTrue(failure.message.contains("GPU backend unavailable"))
        assertTrue(failure.message.contains("CPU backend unavailable"))
        assertEquals(failure.message, drv.lastError)
        assertFalse(drv.initialized)
    }

    @Test
    fun probeAfterCloseIsAnHonestFailure() {
        val (drv, _) = driver()
        drv.close()
        val result = drv.probe()
        assertTrue(result is LiteRtProbeResult.Failure)
        assertTrue((result as LiteRtProbeResult.Failure).message.contains("closed"))
    }

    @Test
    fun releaseClosesSessionAndNextGenerateReInits() {
        val (drv, events) = driver()
        drv.generate("SYS", "USER", null, 512u, 0.1f, false)
        drv.release()
        assertFalse(drv.initialized)
        assertNull(drv.activeBackend)
        drv.generate("SYS", "USER", null, 512u, 0.1f, false)
        // Mutual exclusion proven: the engine is fully closed BEFORE
        // the next generation re-initializes it.
        assertEquals(
            listOf(
                "init:GPU",
                "generate:GPU:512",
                "close:GPU",
                "init:GPU",
                "generate:GPU:512",
            ),
            events,
        )
    }

    @Test
    fun closeIsIdempotentAndTerminal() {
        val (drv, events) = driver()
        drv.generate("SYS", "USER", null, 512u, 0.1f, false)
        drv.close()
        drv.close() // second close: no double-close, no throw
        drv.release() // release after close: no-op
        assertEquals(listOf("init:GPU", "generate:GPU:512", "close:GPU"), events)
        assertTrue(drv.isClosed)
        assertFalse(drv.initialized)
        try {
            drv.generate("SYS", "USER", null, 512u, 0.1f, false)
            throw AssertionError("generate after close must fail")
        } catch (e: InferenceFfiException.Failure) {
            assertTrue(e.message.contains("closed"))
        }
    }

    // -- Ask Vault streaming (ADR-0109 phase 4) ---------------------------

    @Test
    fun generateStreamDelegatesWithTopKAndAccumulatesEveryChunk() {
        val (drv, events) = driver()
        val pieces = mutableListOf<String>()
        val text = drv.generateStream("SYS", "USER", 512, 0.1f, 40, { false }) { piece ->
            pieces += piece
            true
        }
        assertEquals("Hello vault", text)
        assertEquals(listOf("Hello", " vault"), pieces)
        // Lazy init + the sampled stream turn on the ladder's first rung.
        assertEquals(listOf("init:GPU", "generateStream:GPU:40"), events)
    }

    @Test
    fun generateStreamStopsEarlyWhenCallbackReturnsFalse() {
        val (drv, _) = driver(streamChunks = listOf("Hello", " vault", "!"))
        val pieces = mutableListOf<String>()
        val text = drv.generateStream("SYS", "USER", 512, 0.1f, 1, { false }) { piece ->
            pieces += piece
            pieces.size < 2
        }
        // The partial text is kept (cancellation is never an error) and
        // the third chunk is never decoded.
        assertEquals("Hello vault", text)
        assertEquals(listOf("Hello", " vault"), pieces)
    }

    @Test
    fun generateStreamRespectsCancelFlagFromTheFirstChunk() {
        val (drv, _) = driver()
        val pieces = mutableListOf<String>()
        val text = drv.generateStream("SYS", "USER", 512, 0.1f, 40, { true }) { piece ->
            pieces += piece
            true
        }
        assertEquals("", text)
        assertTrue(pieces.isEmpty())
    }

    @Test
    fun generateStreamAfterCloseIsAnHonestFailure() {
        val (drv, _) = driver()
        drv.close()
        try {
            drv.generateStream("SYS", "USER", 512, 0.1f, 40, { false }) { true }
            throw AssertionError("generateStream after close must fail")
        } catch (e: InferenceFfiException.Failure) {
            assertTrue(e.message.contains("closed"))
        }
    }

    @Test
    fun generateFailureRecordsLastErrorClearsOnSuccessAndIgnoresCancel() {
        var shouldThrow = true
        val events = mutableListOf<String>()
        val drv = LiteRtEngineDriver(
            modelFile = File("/models/litert/gemma-4-E2B-it.litertlm"),
            cacheDir = File("/cache"),
            sessionFactory = FakeFactory(
                failLabels = emptySet(),
                events = events,
                onGenerate = {
                    if (shouldThrow) throw IllegalStateException("native OOM")
                    "{\"title\":\"ok\"}"
                },
            ),
        )
        // Runtime error populates lastError.
        try {
            drv.generate("SYS", "USER", null, 64u, 0.1f, false)
            throw AssertionError("generate must propagate session error")
        } catch (e: InferenceFfiException.Failure) {
            assertTrue(e.message.contains("native OOM"))
        }
        assertEquals("native OOM", drv.lastError)

        // Subsequent clean generation clears lastError.
        shouldThrow = false
        assertEquals("{\"title\":\"ok\"}", drv.generate("SYS", "USER", null, 64u, 0.1f, false))
        assertEquals(null, drv.lastError)

        // Cancelled failure never populates lastError.
        shouldThrow = true
        val cancelDrv = LiteRtEngineDriver(
            modelFile = File("/models/litert/gemma-4-E2B-it.litertlm"),
            cacheDir = File("/cache"),
            sessionFactory = FakeFactory(
                failLabels = emptySet(),
                events = mutableListOf(),
            ),
        )
        cancelDrv.requestCaptureCancel()
        try {
            cancelDrv.generate("SYS", "USER", null, 64u, 0.1f, false)
            throw AssertionError("cancelled generate must fail")
        } catch (e: InferenceFfiException.Failure) {
            assertTrue(e.message.contains("cancelled"))
        }
        assertEquals(null, cancelDrv.lastError)
    }
}
