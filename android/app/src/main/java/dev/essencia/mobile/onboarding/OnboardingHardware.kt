package dev.essencia.mobile.onboarding

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import dev.essencia.mobile.models.ModelsDiskProbe
import dev.essencia.mobile.models.NativeCpuGate
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Which Local Models tier onboarding offers first (ADR-0108 phase 3). */
enum class OnboardingTier { LITE, STANDARD }

/**
 * Total-RAM floor (MiB) for the Standard tier: the built-in Gemma 4 E2B
 * bundle recommends 8 GB+ ([dev.essencia.mobile.models.LiteRtPreset.DESCRIPTION]);
 * 7,000 MiB is the honest floor that also covers devices marketed as
 * "8 GB" reporting slightly less installed memory.
 */
const val STANDARD_MIN_RAM_MIB = 7_000L

/** Device-capability snapshot for the tier recommendation. Pure data —
 *  produced by [OnboardingHardware.probeHardwareProfile], consumed by
 *  [recommendOnboardingTier]. */
data class HardwareProfile(
    val totalRamMiB: Long,
    val freeStorageBytes: Long,
    val cpuSupported: Boolean,
    val meteredNetwork: Boolean,
)

/**
 * Pure tier recommendation: Standard requires BOTH the RAM floor and
 * native CPU support — the arm64 engine binary is compiled for
 * armv8.2 dotprod + fp16 ([dev.essencia.mobile.models.NativeCpuGate]),
 * so an unsupported CPU can never run the Standard bundle regardless of
 * RAM. Everything else is Lite. Free storage and network metering are
 * informational only (later phase copy) and never change the verdict.
 */
fun recommendOnboardingTier(profile: HardwareProfile): OnboardingTier =
    if (profile.totalRamMiB >= STANDARD_MIN_RAM_MIB && profile.cpuSupported) {
        OnboardingTier.STANDARD
    } else {
        OnboardingTier.LITE
    }

/**
 * IO-safe hardware probe (ADR-0108 phase 3): RAM via ActivityManager,
 * free storage under the models directory, the native CPU gate, and
 * network metering via ConnectivityManager. Runs on [ioDispatcher] and
 * resolves [Context.getApplicationContext] first, so callers can never
 * leak an Activity. Every probe degrades honestly to zero/false on
 * failure — no fabricated values, no crash on the launch path.
 */
object OnboardingHardware {

    private const val BYTES_PER_MIB = 1024L * 1024L

    suspend fun probeHardwareProfile(
        context: Context,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): HardwareProfile = withContext(ioDispatcher) {
        val appContext = context.applicationContext
        HardwareProfile(
            totalRamMiB = totalRamMiB(appContext),
            freeStorageBytes = runCatching {
                ModelsDiskProbe.availableStorageBytes(File(appContext.filesDir, "models"))
            }.getOrDefault(0L),
            cpuSupported = runCatching { NativeCpuGate.deviceSupported() }.getOrDefault(false),
            meteredNetwork = isMetered(appContext),
        )
    }

    private fun totalRamMiB(context: Context): Long = runCatching {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val info = ActivityManager.MemoryInfo()
        manager?.getMemoryInfo(info)
        info.totalMem / BYTES_PER_MIB
    }.getOrDefault(0L)

    /**
     * Metered-network detection, honestly: a missing ConnectivityManager
     * or no active network means metering cannot be confirmed, so this
     * reports false instead of fabricating a warning. The call itself is
     * guarded because [ConnectivityManager.isActiveNetworkMetered] may
     * throw when no network is active.
     */
    private fun isMetered(context: Context): Boolean {
        val manager =
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
        val hasActiveNetwork = runCatching { manager.activeNetwork != null }.getOrDefault(false)
        if (!hasActiveNetwork) return false
        return runCatching { manager.isActiveNetworkMetered }.getOrDefault(false)
    }
}