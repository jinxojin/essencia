package dev.essencia.mobile

import dev.essencia.mobile.models.NativeCpuGate
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CpuFeatureGateTest {

    private fun cpuinfo(features: String): String =
        "processor\t: 0\nFeatures\t\t: $features\nCPU implementer\t: 0x41\n"

    @Test
    fun dotprodPlusHalfPrecisionPasses() {
        assertTrue(
            NativeCpuGate.featuresPresent(
                cpuinfo("fp asimd evtstrm aes pmull sha1 sha2 crc32 asimddp asimdhp fphp"),
            ),
        )
    }

    @Test
    fun fphpAloneWithDotprodPasses() {
        assertTrue(NativeCpuGate.featuresPresent(cpuinfo("asimddp fphp")))
    }

    @Test
    fun missingDotprodFails() {
        assertFalse(NativeCpuGate.featuresPresent(cpuinfo("fp asimd fphp asimdhp")))
    }

    @Test
    fun missingHalfPrecisionFails() {
        assertFalse(NativeCpuGate.featuresPresent(cpuinfo("fp asimd asimddp")))
    }

    @Test
    fun noFeaturesLineFails() {
        assertFalse(NativeCpuGate.featuresPresent("processor\t: 0\n"))
        assertFalse(NativeCpuGate.featuresPresent(""))
    }

    @Test
    fun similarFlagNamesDoNotFalsePositive() {
        // Token-exact matching: asimddpx must not satisfy asimddp.
        assertFalse(NativeCpuGate.featuresPresent(cpuinfo("asimddpx fphpy")))
    }
}
