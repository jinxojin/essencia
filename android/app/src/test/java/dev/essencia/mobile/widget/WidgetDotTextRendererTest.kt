package dev.essencia.mobile.widget

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pure unit tests for [WidgetDotTextRenderer]: whitespace/uppercase label
 * normalization and proportional auto-fit clamping (no Robolectric).
 */
class WidgetDotTextRendererTest {

    @Test
    fun labelTrimsCollapsesWhitespaceAndUppercases() {
        assertEquals("ALL CLEAR", WidgetDotTextRenderer.formatWidgetDotLabel("  All   clear\t"))
        assertEquals(
            "OVERDUE · MON 14:00",
            WidgetDotTextRenderer.formatWidgetDotLabel("Overdue ·  Mon\n14:00"),
        )
        assertEquals(
            "All clear",
            WidgetDotTextRenderer.formatWidgetDotLabel("  All   clear  ", uppercase = false),
        )
        assertEquals("", WidgetDotTextRenderer.formatWidgetDotLabel("   \t\n "))
    }

    @Test
    fun fitScalesProportionallyAndClampsAtMinScale() {
        val requested = 20f
        // Fits unchanged.
        assertEquals(requested, WidgetDotTextRenderer.fitWidgetDotTextSize(requested, 80f, 100f), 0.001f)
        assertEquals(requested, WidgetDotTextRenderer.fitWidgetDotTextSize(requested, 100f, 100f), 0.001f)
        // Proportional shrink between 1.0 and 0.60.
        assertEquals(16f, WidgetDotTextRenderer.fitWidgetDotTextSize(requested, 125f, 100f), 0.001f)
        // Clamped at 60% floor.
        assertEquals(
            requested * WidgetDotTextRenderer.MIN_SCALE,
            WidgetDotTextRenderer.fitWidgetDotTextSize(requested, 300f, 100f),
            0.001f,
        )
        // Degenerate zero inputs fall back to the floor.
        assertEquals(
            requested * WidgetDotTextRenderer.MIN_SCALE,
            WidgetDotTextRenderer.fitWidgetDotTextSize(requested, 0f, 100f),
            0.001f,
        )
        assertEquals(
            requested * WidgetDotTextRenderer.MIN_SCALE,
            WidgetDotTextRenderer.fitWidgetDotTextSize(requested, 80f, 0f),
            0.001f,
        )
    }

    @Test
    fun rendererConstantsMatchSpec() {
        assertEquals(0.60f, WidgetDotTextRenderer.MIN_SCALE, 0.0001f)
        assertEquals(24, WidgetDotTextRenderer.CACHE_LIMIT)
    }

    @Test
    fun colonCenterOffsetShiftsLowColonToDigitMidpoint() {
        // Low-sitting colon (midpoint -6) lifts 4px to match digits (midpoint -10).
        assertEquals(
            -4f,
            WidgetDotTextRenderer.colonCenterOffsetY(
                digitTop = -20,
                digitBottom = 0,
                colonTop = -14,
                colonBottom = 2,
            ),
            0.0001f,
        )
        // Already centered colon (midpoint -10) stays put.
        assertEquals(
            0f,
            WidgetDotTextRenderer.colonCenterOffsetY(
                digitTop = -20,
                digitBottom = 0,
                colonTop = -16,
                colonBottom = -4,
            ),
            0.0001f,
        )
    }
}
