package dev.essencia.mobile.onboarding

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
    fun standardFloorIs7000Mib() {
        assertEquals(7_000L, STANDARD_MIN_RAM_MIB)
    }

    @Test
    fun recommendLiteOn6GbRam() {
        // 6 GB = 6144 MiB, below the 7,000 MiB floor.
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
    fun recommendStandardOn8GbWithSupportedCpu() {
        assertEquals(
            OnboardingTier.STANDARD,
            recommendOnboardingTier(profile(8 * 1024L)),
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
    fun recommendLiteWhenCpuUnsupportedEvenWith8Gb() {
        // The arm64 Standard bundle cannot run without the native CPU
        // features — RAM size alone must never promote to Standard.
        assertEquals(
            OnboardingTier.LITE,
            recommendOnboardingTier(profile(8 * 1024L, cpuSupported = false)),
        )
    }

    @Test
    fun recommendIgnoresStorageAndMeteredNetwork() {
        val roomy = recommendOnboardingTier(profile(8 * 1024L))
        val squeezed = recommendOnboardingTier(
            profile(8 * 1024L, freeStorageBytes = 0L, meteredNetwork = true),
        )
        assertEquals(roomy, squeezed)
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
        // started the server and the current connection is strictly new
        // relative to the mount baseline — a stale lastConnectedClient
        // on a revisit must never exit the tour immediately.
        assertTrue(
            "no client at mount, a fresh one connects",
            shouldAutoFinishMcp(startedInOnboarding = true, initialClientAtMs = null, currentClientAtMs = 123L),
        )
        assertTrue(
            "a client newer than the mount baseline",
            shouldAutoFinishMcp(startedInOnboarding = true, initialClientAtMs = 100L, currentClientAtMs = 200L),
        )
        assertFalse(
            "a stale client from mount never exits a revisit",
            shouldAutoFinishMcp(startedInOnboarding = true, initialClientAtMs = 100L, currentClientAtMs = 100L),
        )
        assertFalse(
            "a server this step never started belongs to the owner",
            shouldAutoFinishMcp(startedInOnboarding = false, initialClientAtMs = null, currentClientAtMs = 123L),
        )
        assertFalse(
            "no current client means nothing to finish on",
            shouldAutoFinishMcp(startedInOnboarding = true, initialClientAtMs = null, currentClientAtMs = null),
        )
    }

    private companion object {
        const val DEFAULT_STORAGE_BYTES = 64L * 1024L * 1024L * 1024L
    }
}