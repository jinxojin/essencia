package dev.essencia.mobile.components

import android.os.Build
import android.view.HapticFeedbackConstants
import org.junit.Assert.assertEquals
import org.junit.Test

/** Tier mapping (2026-12-24 interactions handout): every [EssenciaHaptic]
 *  tier resolves to the right [HapticFeedbackConstants] on API 29, API 30,
 *  and API 34+, with honest fallbacks below the constants' introduction. */
class EssenciaHapticsTest {

    @Test
    fun api29UsesPreSegmentFallbacks() {
        val sdk = 29
        assertEquals(HapticFeedbackConstants.CLOCK_TICK, EssenciaHaptics.resolveConstant(EssenciaHaptic.Tick, sdk))
        assertEquals(HapticFeedbackConstants.CONTEXT_CLICK, EssenciaHaptics.resolveConstant(EssenciaHaptic.Tap, sdk))
        assertEquals(HapticFeedbackConstants.CONTEXT_CLICK, EssenciaHaptics.resolveConstant(EssenciaHaptic.ToggleOn, sdk))
        assertEquals(HapticFeedbackConstants.CLOCK_TICK, EssenciaHaptics.resolveConstant(EssenciaHaptic.ToggleOff, sdk))
        assertEquals(HapticFeedbackConstants.VIRTUAL_KEY, EssenciaHaptics.resolveConstant(EssenciaHaptic.Confirm, sdk))
        assertEquals(HapticFeedbackConstants.LONG_PRESS, EssenciaHaptics.resolveConstant(EssenciaHaptic.Reject, sdk))
    }

    @Test
    fun api30GainsConfirmAndReject() {
        val sdk = Build.VERSION_CODES.R
        assertEquals(HapticFeedbackConstants.CLOCK_TICK, EssenciaHaptics.resolveConstant(EssenciaHaptic.Tick, sdk))
        assertEquals(HapticFeedbackConstants.CONTEXT_CLICK, EssenciaHaptics.resolveConstant(EssenciaHaptic.Tap, sdk))
        assertEquals(HapticFeedbackConstants.CONTEXT_CLICK, EssenciaHaptics.resolveConstant(EssenciaHaptic.ToggleOn, sdk))
        assertEquals(HapticFeedbackConstants.CLOCK_TICK, EssenciaHaptics.resolveConstant(EssenciaHaptic.ToggleOff, sdk))
        assertEquals(HapticFeedbackConstants.CONFIRM, EssenciaHaptics.resolveConstant(EssenciaHaptic.Confirm, sdk))
        assertEquals(HapticFeedbackConstants.REJECT, EssenciaHaptics.resolveConstant(EssenciaHaptic.Reject, sdk))
    }

    @Test
    fun api34UsesSegmentTickAndToggleConstants() {
        val sdk = Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        assertEquals(HapticFeedbackConstants.SEGMENT_FREQUENT_TICK, EssenciaHaptics.resolveConstant(EssenciaHaptic.Tick, sdk))
        assertEquals(HapticFeedbackConstants.CONTEXT_CLICK, EssenciaHaptics.resolveConstant(EssenciaHaptic.Tap, sdk))
        assertEquals(HapticFeedbackConstants.TOGGLE_ON, EssenciaHaptics.resolveConstant(EssenciaHaptic.ToggleOn, sdk))
        assertEquals(HapticFeedbackConstants.TOGGLE_OFF, EssenciaHaptics.resolveConstant(EssenciaHaptic.ToggleOff, sdk))
        assertEquals(HapticFeedbackConstants.CONFIRM, EssenciaHaptics.resolveConstant(EssenciaHaptic.Confirm, sdk))
        assertEquals(HapticFeedbackConstants.REJECT, EssenciaHaptics.resolveConstant(EssenciaHaptic.Reject, sdk))
    }
}