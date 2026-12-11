package dev.essencia.mobile.models

import android.os.Build
import java.io.File

/**
 * Runtime gate for the native text engine (ADR-0008 slice 3).
 *
 * The arm64 build is compiled with
 * `GGML_CPU_ARM_ARCH=armv8.2-a+dotprod+fp16` (Gradle cargo-ndk env),
 * so the engine must only load on CPUs reporting the matching
 * features in `/proc/cpuinfo`: `asimddp` (ARMv8.2 dot-product) plus
 * `fphp` or `asimdhp` (half-precision). Loading on a CPU without
 * them would execute unsupported instructions. On unsupported
 * devices the shell passes no model path and processing honestly
 * uses the deterministic fallback. On x86_64 the ARM kernels are
 * not compiled in, so the gate passes trivially.
 */
object NativeCpuGate {

    fun featuresPresent(cpuinfo: String): Boolean {
        val flagsLine = cpuinfo.lineSequence()
            .firstOrNull { it.startsWith("Features") || it.startsWith("flags") }
            ?: return false
        val flags = flagsLine.split(':', limit = 2)
            .getOrElse(1) { flagsLine }
            .trim()
            .split(Regex("\\s+"))
            .toSet()
        val hasDotProd = "asimddp" in flags
        val hasHalfPrecision = "fphp" in flags || "asimdhp" in flags
        return hasDotProd && hasHalfPrecision
    }

    fun deviceSupported(): Boolean {
        val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: return false
        if (abi == "x86_64" || abi == "x86") return true
        val cpuinfo = try {
            File("/proc/cpuinfo").readText()
        } catch (e: Exception) {
            return false
        }
        return featuresPresent(cpuinfo)
    }
}
