package dev.essencia.mobile

import dev.essencia.mobile.capture.CropCorner
import dev.essencia.mobile.capture.NormRect
import dev.essencia.mobile.capture.PixelRect
import dev.essencia.mobile.capture.clampNormRect
import dev.essencia.mobile.capture.cropToPixels
import dev.essencia.mobile.capture.fitImageRect
import dev.essencia.mobile.capture.resizeCropRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CropRectTest {

    @Test
    fun fitCentresWideImageVertically() {
        // 16:9 image in a tall container: full width, centred vertically.
        val r = fitImageRect(1600f, 3200f, 16f / 9f)
        assertEquals(1600f, r.width, 0.01f)
        assertEquals(900f, r.height, 0.01f)
        assertEquals(0f, r.left, 0.01f)
        assertEquals(1150f, r.top, 0.01f)
    }

    @Test
    fun fitCentresTallImageHorizontally() {
        val r = fitImageRect(1000f, 1000f, 0.5f)
        assertEquals(500f, r.width, 0.01f)
        assertEquals(1000f, r.height, 0.01f)
        assertEquals(250f, r.left, 0.01f)
        assertEquals(0f, r.top, 0.01f)
    }

    @Test
    fun fitExactAspectFillsContainer() {
        val r = fitImageRect(1080f, 2392f, 1080f / 2392f)
        assertEquals(1080f, r.width, 0.5f)
        assertEquals(2392f, r.height, 0.5f)
        assertEquals(0f, r.left, 0.5f)
        assertEquals(0f, r.top, 0.5f)
    }

    @Test
    fun fitDegenerateSizesAreEmpty() {
        assertEquals(0f, fitImageRect(0f, 100f, 1f).width, 0.01f)
        assertEquals(0f, fitImageRect(100f, 100f, 0f).width, 0.01f)
    }

    @Test
    fun clampKeepsRectInsideAndEnforcesMinimum() {
        val r = clampNormRect(NormRect(-0.5f, 0.95f, 1.5f, 1.2f))
        assertEquals(0f, r.left, 0.001f)
        assertEquals(1f, r.right, 0.001f)
        // Height (0.25) is preserved; the rect slides up into bounds.
        assertEquals(0.75f, r.top, 0.001f)
        assertEquals(1f, r.bottom, 0.001f)
        // Tiny rect grows to the minimum, anchored at its corner.
        val tiny = clampNormRect(NormRect(0.5f, 0.5f, 0.52f, 0.53f))
        assertEquals(0.10f, tiny.width, 0.001f)
        assertEquals(0.10f, tiny.height, 0.001f)
        assertEquals(0.5f, tiny.left, 0.001f)
    }

    @Test
    fun clampSwapsInvertedEdgesInsteadOfFlippingSide() {
        // A corner dragged past the opposite edge inverts the rect;
        // clamping swaps the edges back (same span, same side).
        val r = clampNormRect(NormRect(0.8f, 0.7f, 0.2f, 0.3f))
        assertEquals(0.2f, r.left, 0.001f)
        assertEquals(0.8f, r.right, 0.001f)
        assertEquals(0.3f, r.top, 0.001f)
        assertEquals(0.7f, r.bottom, 0.001f)
    }

    @Test
    fun resizeCornerPastOppositeEdgeSticksAtMinimum() {
        val crop = NormRect(0.2f, 0.2f, 0.8f, 0.8f)
        // Top-left dragged beyond the bottom-right corner: sticks at
        // min-size distance from the opposite edges, no flip.
        val r = resizeCropRect(crop, CropCorner.TOP_LEFT, 0.95f, 0.95f)
        assertEquals(0.7f, r.left, 0.001f)
        assertEquals(0.7f, r.top, 0.001f)
        assertEquals(0.8f, r.right, 0.001f)
        assertEquals(0.8f, r.bottom, 0.001f)
        // Bottom-right dragged outside the image clamps to the bounds.
        val r2 = resizeCropRect(crop, CropCorner.BOTTOM_RIGHT, 1.5f, -0.5f)
        assertEquals(0.2f, r2.left, 0.001f)
        assertEquals(0.2f, r2.top, 0.001f)
        assertEquals(1f, r2.right, 0.001f)
        assertEquals(0.3f, r2.bottom, 0.001f)
    }

    @Test
    fun resizeCornerNormalDrag() {
        val crop = NormRect(0.2f, 0.2f, 0.8f, 0.8f)
        val r = resizeCropRect(crop, CropCorner.TOP_LEFT, 0.1f, 0.3f)
        assertEquals(0.1f, r.left, 0.001f)
        assertEquals(0.3f, r.top, 0.001f)
        assertEquals(0.8f, r.right, 0.001f)
        assertEquals(0.8f, r.bottom, 0.001f)
        val r2 = resizeCropRect(crop, CropCorner.BOTTOM_RIGHT, 0.9f, 0.6f)
        assertEquals(0.2f, r2.left, 0.001f)
        assertEquals(0.2f, r2.top, 0.001f)
        assertEquals(0.9f, r2.right, 0.001f)
        assertEquals(0.6f, r2.bottom, 0.001f)
    }

    @Test
    fun fullRectIsDetected() {
        assertTrue(NormRect.FULL.isFull())
        assertTrue(NormRect(0.002f, 0f, 0.999f, 1f).isFull())
        assertTrue(!NormRect(0f, 0f, 0.999f, 0.9f).isFull())
    }

    @Test
    fun pixelsForFullAndHalfCrops() {
        assertEquals(
            PixelRect(0, 0, 1080, 2392),
            cropToPixels(NormRect.FULL, 1080, 2392),
        )
        assertEquals(
            PixelRect(270, 598, 540, 1196),
            cropToPixels(NormRect(0.25f, 0.25f, 0.75f, 0.75f), 1080, 2392),
        )
    }

    @Test
    fun pixelsClampAtEdges() {
        // Oversized rect slides back inside at full size (0.42²).
        val r = cropToPixels(NormRect(0.98f, 0.98f, 1.4f, 1.4f), 1000, 2000)
        assertEquals(580, r.left)
        assertEquals(1160, r.top)
        assertEquals(420, r.width)
        assertEquals(840, r.height)
    }
}
