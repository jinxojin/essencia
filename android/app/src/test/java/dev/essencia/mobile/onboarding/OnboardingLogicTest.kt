package dev.essencia.mobile.onboarding

import dev.essencia.mobile.models.CustomModel
import dev.essencia.mobile.models.CustomModelKind
import dev.essencia.mobile.models.LiteRtImportedModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure onboarding logic (ADR-0108 phase 3): every branch of the tier
 * recommendation and the first-launch gate. JVM-only — no Android
 * runtime, no disk, no fakes.
 */
class OnboardingLogicTest {

    private fun profile(
        totalRamMiB: Long,
        cpuSupported: Boolean = true,
        freeStorageBytes: Long = DEFAULT_STORAGE_BYTES,
        meteredNetwork: Boolean = false,
    ) = HardwareProfile(
        totalRamMiB = totalRamMiB,
        freeStorageBytes = freeStorageBytes,
        cpuSupported = cpuSupported,
        meteredNetwork = meteredNetwork,
    )

    @Test
    fun standardFloorIs11000Mib() {
        assertEquals(11_000L, STANDARD_MIN_RAM_MIB)
    }

    @Test
    fun recommendLiteOn8GbRamOrLess() {
        // 8 GB = 8192 MiB (devices report ~7400-7800 MiB) stays on Lite.
        assertEquals(
            OnboardingTier.LITE,
            recommendOnboardingTier(profile(8 * 1024L)),
        )
        assertEquals(
            OnboardingTier.LITE,
            recommendOnboardingTier(profile(6 * 1024L)),
        )
    }

    @Test
    fun recommendStandardAtExactFloorBoundary() {
        assertEquals(
            OnboardingTier.STANDARD,
            recommendOnboardingTier(profile(STANDARD_MIN_RAM_MIB)),
        )
    }

    @Test
    fun recommendStandardOn12GbWithSupportedCpu() {
        assertEquals(
            OnboardingTier.STANDARD,
            recommendOnboardingTier(profile(12 * 1024L)),
        )
    }

    @Test
    fun recommendLiteJustBelowFloor() {
        assertEquals(
            OnboardingTier.LITE,
            recommendOnboardingTier(profile(STANDARD_MIN_RAM_MIB - 1)),
        )
    }

    @Test
    fun recommendLiteWhenCpuUnsupportedEvenWith12Gb() {
        // The arm64 Standard bundle cannot run without the native CPU
        // features — RAM size alone must never promote to Standard.
        assertEquals(
            OnboardingTier.LITE,
            recommendOnboardingTier(profile(12 * 1024L, cpuSupported = false)),
        )
    }

    @Test
    fun recommendIgnoresStorageAndMeteredNetwork() {
        val roomy = recommendOnboardingTier(profile(12 * 1024L))
        val squeezed = recommendOnboardingTier(
            profile(12 * 1024L, freeStorageBytes = 0L, meteredNetwork = true),
        )
        assertEquals(roomy, squeezed)
    }

    @Test
    fun customModelStatusReportsMissingAndIncompatibleRoles() {
        val qwen08 = CustomModel("Qwen3.5 0.8B", "Qwen3.5-0.8B-Q6_K.gguf", CustomModelKind.GGUF_TEXT, 1L)
        val mmproj2b = CustomModel("mmproj 2B", "mmproj-Qwen3.5-2B-F16.gguf", CustomModelKind.GGUF_VISION, 1L)
        val mmproj08 = CustomModel("mmproj 0.8B", "mmproj-Qwen3.5-0.8B-F16.gguf", CustomModelKind.GGUF_VISION, 1L)
        val whisper = CustomModel("Whisper base", "ggml-base-q5_1.bin", CustomModelKind.WHISPER_BIN, 1L)
        val litert = LiteRtImportedModel("custom-gemma.litertlm", "Custom Gemma", 1L)

        // Text only: vision and speech show missing.
        val textOnly = summarizeCustomModels(listOf(qwen08), emptyList(), emptySet())
        assertEquals("Qwen3.5 0.8B", textOnly.text.detectedName)
        assertNull(textOnly.vision.detectedName)
        assertNull(textOnly.speech.detectedName)
        assertTrue(textOnly.warnings.isEmpty())

        // Vision without text: honest warning.
        val visionOnly = summarizeCustomModels(listOf(mmproj08), emptyList(), emptySet())
        assertTrue(visionOnly.warnings.any { it.contains("needs a matching GGUF text model") })

        // Mismatched 0.8B text + 2B projector: incompatible warning.
        val mismatch = summarizeCustomModels(listOf(qwen08, mmproj2b, whisper), emptyList(), emptySet())
        assertEquals("Whisper base", mismatch.speech.detectedName)
        assertTrue(mismatch.warnings.any { it.contains("do not match") })

        // Matching 0.8B text + 0.8B projector: zero warnings.
        val matched = summarizeCustomModels(listOf(qwen08, mmproj08, whisper), emptyList(), emptySet())
        assertTrue(matched.warnings.isEmpty())

        // LiteRT bundle + GGUF vision projector: incompatible warning.
        val mixed = summarizeCustomModels(listOf(mmproj08), listOf(litert), emptySet())
        assertTrue(mixed.vision.detectedName!!.startsWith("Built-in"))
        assertTrue(mixed.warnings.any { it.contains("not compatible") })
    }

    @Test
    fun customSelectionSkipsTierDownload() {
        // 2026-12-22 polish: selecting imported custom models flips the
        // CTA to a plain "Continue" and never runs the tier installers;
        // a tier selection with missing files still downloads first, and
        // a fully installed tier reads "Continue".
        assertFalse(
            "custom selection never installs a tier",
            onboardingCtaInstallsTier(usingCustom = true),
        )
        assertTrue(
            "a tier selection keeps the tier installers",
            onboardingCtaInstallsTier(usingCustom = false),
        )
        assertEquals(
            "Continue",
            onboardingCtaLabel(tierAlreadyInstalled = false, usingCustom = true),
        )
        assertEquals(
            "Download & continue",
            onboardingCtaLabel(tierAlreadyInstalled = false, usingCustom = false),
        )
        assertEquals(
            "Continue",
            onboardingCtaLabel(tierAlreadyInstalled = true, usingCustom = false),
        )
    }

    @Test
    fun showOnFreshInstall() {
        assertTrue(shouldShowOnboarding(false, false, false))
    }

    @Test
    fun hideWhenAlreadyCompleted() {
        assertFalse(shouldShowOnboarding(true, false, false))
    }

    @Test
    fun hideWhenExistingUserData() {
        assertFalse(shouldShowOnboarding(false, true, false))
    }

    @Test
    fun hideOnColdCapturePayloadLaunch() {
        // Cold ACTION_SEND / ACTION_ASSIST start: the user has an
        // immediate capture task — the tour must never intercept it.
        assertFalse(shouldShowOnboarding(false, false, true))
    }

    @Test
    fun hideWhenCompletedWithExistingDataAndPayload() {
        assertFalse(shouldShowOnboarding(true, true, true))
    }

    @Test
    fun exitMarksOnlyFirstLaunchSkipOrFinish() {
        // ADR-0108 phase 4: Skip/Finish mark the tour completed on a
        // first launch only; revisit mode and Back exits never touch the
        // persisted flag.
        assertTrue(onboardingExitMarksCompleted(revisit = false, skipOrFinish = true))
        assertFalse(onboardingExitMarksCompleted(revisit = true, skipOrFinish = true))
        assertFalse(onboardingExitMarksCompleted(revisit = false, skipOrFinish = false))
    }

    @Test
    fun skipAdvancesOneStepAndExitsOnlyOnLast() {
        // ADR-0108 phase 4 fix: Skip steps forward one step at a time;
        // only the last step returns null (the shell exits there).
        assertEquals(OnboardingStep.CAPTURE, nextOnboardingStep(OnboardingStep.MODEL))
        assertEquals(OnboardingStep.SYNC, nextOnboardingStep(OnboardingStep.CAPTURE))
        assertEquals(OnboardingStep.MCP, nextOnboardingStep(OnboardingStep.SYNC))
        assertNull("the last step has no successor", nextOnboardingStep(OnboardingStep.MCP))
    }

    @Test
    fun stopUnusedMcpOnlyWhenTourStartedItWithoutClientsOnExit() {
        // ADR-0108 phase 4 fix: the exit safety fires only when all four
        // conditions hold — a server this tour started, no authenticated
        // client ever connected, still running/starting, and the exit is
        // not a Finish (Finish keeps an owner-started server).
        assertTrue(
            shouldStopUnusedMcpOnExit(
                startedInOnboarding = true,
                clientConnected = false,
                runningOrStarting = true,
                finishPreservesServer = false,
            ),
        )
        assertFalse(
            "a server the tour never started belongs to the owner",
            shouldStopUnusedMcpOnExit(
                startedInOnboarding = false,
                clientConnected = false,
                runningOrStarting = true,
                finishPreservesServer = false,
            ),
        )
        assertFalse(
            "a connected client keeps the server alive",
            shouldStopUnusedMcpOnExit(
                startedInOnboarding = true,
                clientConnected = true,
                runningOrStarting = true,
                finishPreservesServer = false,
            ),
        )
        assertFalse(
            "an already-stopped server needs no stop",
            shouldStopUnusedMcpOnExit(
                startedInOnboarding = true,
                clientConnected = false,
                runningOrStarting = false,
                finishPreservesServer = false,
            ),
        )
        assertFalse(
            "Finish preserves a server the owner started on purpose",
            shouldStopUnusedMcpOnExit(
                startedInOnboarding = true,
                clientConnected = false,
                runningOrStarting = true,
                finishPreservesServer = true,
            ),
        )
    }

    @Test
    fun mcpAutoFinishOnlyOnFreshClientWhenTourStartedServer() {
        // 2026-12-22 polish: auto-finish fires only when this step
        // started the server, the current connection is strictly new
        // relative to the mount baseline (a stale lastConnectedClient
        // on a revisit must never exit the tour immediately), AND the
        // owner applied a scope selection — the Permissions box is the
        // step's decision point, so an auto-exit never skips it.
        assertTrue(
            "no client at mount, a fresh one connects after scope selection",
            shouldAutoFinishMcp(
                startedInOnboarding = true,
                initialClientAtMs = null,
                currentClientAtMs = 123L,
                scopesApplied = true,
            ),
        )
        assertTrue(
            "a client newer than the mount baseline",
            shouldAutoFinishMcp(
                startedInOnboarding = true,
                initialClientAtMs = 100L,
                currentClientAtMs = 200L,
                scopesApplied = true,
            ),
        )
        assertFalse(
            "a stale client from mount never exits a revisit",
            shouldAutoFinishMcp(
                startedInOnboarding = true,
                initialClientAtMs = 100L,
                currentClientAtMs = 100L,
                scopesApplied = true,
            ),
        )
        assertFalse(
            "a server this step never started belongs to the owner",
            shouldAutoFinishMcp(
                startedInOnboarding = false,
                initialClientAtMs = null,
                currentClientAtMs = 123L,
                scopesApplied = true,
            ),
        )
        assertFalse(
            "no current client means nothing to finish on",
            shouldAutoFinishMcp(
                startedInOnboarding = true,
                initialClientAtMs = null,
                currentClientAtMs = null,
                scopesApplied = true,
            ),
        )
        assertFalse(
            "no scope selection yet — auto-finish must not skip the box",
            shouldAutoFinishMcp(
                startedInOnboarding = true,
                initialClientAtMs = null,
                currentClientAtMs = 123L,
                scopesApplied = false,
            ),
        )
    }

    @Test
    fun mcpPermissionsBoxOnlyAfterSuccessfulClientConnection() {
        // 2026-12-22 maintainer decision: the scope-selection box is
        // invisible until the server runs AND a client connected.
        assertTrue(shouldShowMcpPermissions(serverRunning = true, clientConnected = true))
        assertFalse(
            "a running server with no client keeps the initial state",
            shouldShowMcpPermissions(serverRunning = true, clientConnected = false),
        )
        assertFalse(
            "a stale client record never shows the box on a stopped server",
            shouldShowMcpPermissions(serverRunning = false, clientConnected = true),
        )
        assertFalse(
            "nothing running and nothing connected",
            shouldShowMcpPermissions(serverRunning = false, clientConnected = false),
        )
    }

    private companion object {
        const val DEFAULT_STORAGE_BYTES = 64L * 1024L * 1024L * 1024L
    }
}