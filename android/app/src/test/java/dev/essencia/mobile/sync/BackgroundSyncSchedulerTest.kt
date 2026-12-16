package dev.essencia.mobile.sync

import java.io.File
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

    private fun locate(relativePath: String): File {
        val start = System.getProperty("user.dir") ?: error("user.dir unavailable")
        var dir: File? = File(start)
        while (dir != null) {
            listOf(
                File(dir, relativePath),
                File(dir, "android/$relativePath"),
                File(dir, "app/$relativePath"),
                File(dir, "android/app/$relativePath"),
            ).firstOrNull { it.isFile }?.let { return it }
            dir = dir.parentFile
        }
        error("could not locate $relativePath from ${System.getProperty("user.dir")}")
    }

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

    @Test
    fun jobIsPersistedAcrossRebootAndPermissionIsDeclared() {
        // Code inspection: without `setPersisted(true)` JobScheduler
        // drops job 4701 at reboot, silently killing the user's
        // explicit opt-in until Settings is opened again. Without
        // RECEIVE_BOOT_COMPLETED the framework refuses to persist
        // the job at schedule time.
        val scheduler = locate("src/main/java/dev/essencia/mobile/sync/BackgroundSyncScheduler.kt")
            .readText()
        assertTrue(
            "schedule() must call setPersisted(true)",
            scheduler.contains(".setPersisted(true)"),
        )
        val manifest = locate("src/main/AndroidManifest.xml").readText()
        assertTrue(
            "manifest must declare RECEIVE_BOOT_COMPLETED for persisted jobs",
            manifest.contains("android.permission.RECEIVE_BOOT_COMPLETED"),
        )
    }
}
