package dev.essencia.mobile.pairing

import org.junit.Assert.assertEquals
import org.junit.Test

class PairingExposureTest {

    @Test
    fun stepsFollowDeviceStepAndClampToRange() {
        // 0.5 EV steps, +/-6 available: -1.5 EV default -> -3 steps.
        assertEquals(-3, exposureCompensationSteps(-1.5f, 0.5f, -6, 6))
        assertEquals(2, exposureCompensationSteps(1.0f, 0.5f, -6, 6))
        assertEquals(0, exposureCompensationSteps(0f, 0.5f, -6, 6))
        // Clamped to the device's negative range.
        assertEquals(-4, exposureCompensationSteps(-3.0f, 0.5f, -4, 6))
        // Third-stop devices round to the nearest step
        // (-4.5 ties round up to -4).
        assertEquals(-4, exposureCompensationSteps(-1.5f, 1f / 3f, -12, 12))
    }

    @Test
    fun unusableDeviceReportsZeroSteps() {
        assertEquals(0, exposureCompensationSteps(-1.5f, 0f, -6, 6))
        assertEquals(0, exposureCompensationSteps(-1.5f, 0.5f, 0, 0))
        assertEquals(0, exposureCompensationSteps(-1.5f, -0.5f, -6, 6))
    }

    @Test
    fun formatShowsSignedOneDecimalEv() {
        assertEquals("-1.5 EV", formatExposureEv(-1.5f))
        assertEquals("+1.0 EV", formatExposureEv(1.0f))
        assertEquals("-3.0 EV", formatExposureEv(PAIRING_CAPTURE_MIN_EV))
    }

    @Test
    fun focusPreferencePicksMacroThenContinuous() {
        assertEquals(
            "macro",
            chooseScannerFocusMode(listOf("auto", "macro", "continuous-picture")),
        )
        assertEquals(
            "continuous-picture",
            chooseScannerFocusMode(listOf("auto", "continuous-picture")),
        )
        assertEquals("auto", chooseScannerFocusMode(listOf("auto")))
        assertEquals(null, chooseScannerFocusMode(listOf("fixed", "infinity")))
        assertEquals(null, chooseScannerFocusMode(emptyList()))
    }

    @Test
    fun tapAreaCentresOnTapAndClampsInsidePreviewSpace() {
        // Centre tap of a 1000x1000 viewfinder rect.
        val centre = tapAreaSpec(500f, 500f, 0, 0, 1000, 1000)
        assertEquals(TapAreaSpec(-200, -200, 200, 200), centre)
        assertEquals(1000, centre.weight)
        // Corner taps clamp the ±200 box inside ±1000.
        assertEquals(
            TapAreaSpec(-1000, -1000, -600, -600),
            tapAreaSpec(0f, 0f, 0, 0, 1000, 1000),
        )
        assertEquals(
            TapAreaSpec(600, 600, 1000, 1000),
            tapAreaSpec(1000f, 1000f, 0, 0, 1000, 1000),
        )
        // Offset rect (viewfinder inside the view): tap at its
        // centre maps to preview centre.
        assertEquals(
            TapAreaSpec(-200, -200, 200, 200),
            tapAreaSpec(500f, 700f, 100, 200, 900, 1200),
        )
    }

    @Test
    fun tapFocusPrefersSingleShotModes() {
        assertEquals(
            "macro",
            chooseTapFocusMode(listOf("continuous-picture", "macro", "auto")),
        )
        assertEquals(
            "auto",
            chooseTapFocusMode(listOf("continuous-picture", "auto")),
        )
        assertEquals(
            "continuous-picture",
            chooseTapFocusMode(listOf("continuous-picture", "edof")),
        )
        assertEquals(null, chooseTapFocusMode(listOf("infinity")))
    }

    @Test
    fun defaultIsScreenFriendlyAndInsideAdjustableRange() {
        assertEquals(-1.5f, PAIRING_CAPTURE_DEFAULT_EV)
        assertEquals(
            true,
            PAIRING_CAPTURE_DEFAULT_EV in PAIRING_CAPTURE_MIN_EV..PAIRING_CAPTURE_MAX_EV,
        )
    }
}
