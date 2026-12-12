package dev.essencia.mobile.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-0066: orbit warp + rounded-rect perimeter math (pure). */
class ProcessingBorderTest {

    @Test
    fun warpEndpointsWrap() {
        assertEquals(0f, processingOrbitWarpedFraction(0f), 1e-4f)
        assertEquals(0f, processingOrbitWarpedFraction(1f), 1e-4f)
        assertEquals(0f, processingOrbitWarpedFraction(2f), 1e-4f)
    }

    @Test
    fun warpIsSlowAtTopFastAtBottom() {
        val topDelta = processingOrbitWarpedFraction(0.02f) -
            processingOrbitWarpedFraction(0f)
        val bottomDelta = processingOrbitWarpedFraction(0.52f) -
            processingOrbitWarpedFraction(0.50f)
        // Derivative 1−k at the top vs 1+k at the bottom: >2× quicker.
        assertTrue(
            "bottom $bottomDelta should far exceed top $topDelta",
            bottomDelta > topDelta * 2f,
        )
        assertTrue(topDelta > 0f)
    }

    @Test
    fun warpQuarterPhaseValue() {
        // sin(2π·0.25)=1 → s = 0.25 − k/(2π).
        val expected = 0.25f -
            PROCESSING_ORBIT_SPEED_WARP / (2f * Math.PI.toFloat())
        assertEquals(
            expected,
            processingOrbitWarpedFraction(0.25f),
            1e-4f,
        )
    }

    @Test
    fun warpMonotonicAroundTheLoop() {
        var prev = processingOrbitWarpedFraction(0f)
        for (i in 1..99) {
            val cur = processingOrbitWarpedFraction(i / 100f)
            assertTrue("phase ${i / 100f} went backwards", cur > prev)
            prev = cur
        }
    }

    @Test
    fun perimeterClockwiseOnSharpRect() {
        // 100×100, r=0: quarters at corners, eighths at edge midpoints.
        fun p(f: Float) = roundedRectPerimeterPoint(100f, 100f, 0f, f)
        assertEquals(0f, p(0f).x, 0.01f)
        assertEquals(0f, p(0f).y, 0.01f)
        // Top edge moves right (clockwise).
        assertEquals(50f, p(0.125f).x, 0.01f)
        assertEquals(0f, p(0.125f).y, 0.01f)
        // Right edge falls.
        assertEquals(100f, p(0.375f).x, 0.01f)
        assertEquals(50f, p(0.375f).y, 0.01f)
        // Bottom edge moves left.
        assertEquals(50f, p(0.625f).x, 0.01f)
        assertEquals(100f, p(0.625f).y, 0.01f)
        // Left edge climbs.
        assertEquals(0f, p(0.875f).x, 0.01f)
        assertEquals(50f, p(0.875f).y, 0.01f)
    }

    @Test
    fun perimeterRoundedArcMidpoint() {
        // 100×100, r=10: top straight 80, arc π/2·10≈15.708,
        // total = 320 + 4·15.708 ≈ 382.83. Arc midpoint fraction:
        val total = 320f + 4f * (Math.PI / 2.0 * 10.0).toFloat()
        val f = (80f + 15.708f / 2f) / total
        val p = roundedRectPerimeterPoint(100f, 100f, 10f, f)
        // Centre (90,10) + 10·(cos−45°, sin−45°).
        assertEquals(97.07f, p.x, 0.1f)
        assertEquals(2.93f, p.y, 0.1f)
    }

    @Test
    fun perimeterStartAndRadiusClamp() {
        val start = roundedRectPerimeterPoint(80f, 120f, 8f, 0f)
        assertEquals(8f, start.x, 0.01f)
        assertEquals(0f, start.y, 0.01f)
        // Radius clamps to min(w,h)/2 instead of inverting straights.
        val clamped = roundedRectPerimeterPoint(40f, 100f, 500f, 0.3f)
        assertTrue(clamped.x in 0f..40f)
        assertTrue(clamped.y in 0f..100f)
    }
}
