package dev.essencia.mobile.library

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure zoom/pan math for the full-screen image viewer: fit sizing,
 *  pan clamping at the edges, and double-tap focal offset. */
class ImageViewerTest {

    @Test
    fun fitSizeLetterboxesToContainer() {
        // Portrait screenshot in a portrait container fills width.
        val fit = viewerFitSize(1080f, 2400f, 1080, 2392)
        assertEquals(1080f, fit.width, 0.01f)
        assertTrue(fit.height <= 2400f)
        // Landscape image in a portrait container is width-bound.
        val wide = viewerFitSize(1080f, 2400f, 2000, 1000)
        assertEquals(1080f, wide.width, 0.01f)
        assertEquals(540f, wide.height, 0.01f)
    }

    @Test
    fun fitSizeDegenerateInputsAreZero() {
        assertEquals(Size.Zero, viewerFitSize(0f, 100f, 100, 100))
        assertEquals(Size.Zero, viewerFitSize(100f, 100f, 0, 100))
    }

    @Test
    fun panClampsToScaledOverflow() {
        val container = Size(100f, 100f)
        val fit = Size(100f, 50f) // image fills width, letterboxed vertically
        // Scale 2: horizontal overflow 100 -> max pan ±50; vertical
        // scaled height is 100 == container -> locked to 0.
        val clamped = clampViewerPan(Offset(999f, 999f), 2f, container, fit)
        assertEquals(50f, clamped.x, 0.01f)
        assertEquals(0f, clamped.y, 0.01f)
        val clampedNeg = clampViewerPan(Offset(-999f, -5f), 2f, container, fit)
        assertEquals(-50f, clampedNeg.x, 0.01f)
        assertEquals(0f, clampedNeg.y, 0.01f)
    }

    @Test
    fun panIsZeroAtFitScale() {
        val clamped = clampViewerPan(
            Offset(30f, 30f),
            1f,
            Size(100f, 100f),
            Size(100f, 100f),
        )
        assertEquals(Offset.Zero, clamped)
    }

    @Test
    fun doubleTapOffsetKeepsTappedPointStationary() {
        val container = Size(200f, 400f)
        // Tap right-of-center: zooming must pan left by (tap-center)*(s-1).
        val offset = viewerDoubleTapOffset(Offset(150f, 200f), container, 2.5f)
        assertEquals(-75f, offset.x, 0.01f)
        assertEquals(0f, offset.y, 0.01f)
        // Center tap needs no pan.
        assertEquals(
            Offset.Zero,
            viewerDoubleTapOffset(Offset(100f, 200f), container, 2.5f),
        )
    }
}
