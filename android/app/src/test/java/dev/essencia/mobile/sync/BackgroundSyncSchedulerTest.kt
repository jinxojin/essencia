package dev.essencia.mobile.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Platform JobScheduler contract for the opt-in periodic sync:
 * 15-minute interval (the platform minimum) under a stable job id.
 * The network constraint (Wi-Fi only) and scheduling itself need
 * the framework and are verified by the manifest + code inspection.
 */
class BackgroundSyncSchedulerTest {

    @Test
    fun periodicIntervalIsFifteenMinutes() {
        assertEquals(15L * 60L * 1000L, BackgroundSyncScheduler.INTERVAL_MS)
    }

    @Test
    fun jobIdIsStable() {
        assertEquals(4701, BackgroundSyncScheduler.JOB_ID)
    }

    @Test
    fun intervalMeetsPlatformMinimum() {
        // JobScheduler rejects periodic intervals below 15 minutes.
        assertTrue(BackgroundSyncScheduler.INTERVAL_MS >= 15L * 60L * 1000L)
    }
}
