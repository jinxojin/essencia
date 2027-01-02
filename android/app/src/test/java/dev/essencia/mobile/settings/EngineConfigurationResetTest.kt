package dev.essencia.mobile.settings

import dev.essencia.mobile.models.EngineConfig
import dev.essencia.mobile.models.InferenceEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineConfigurationResetTest {

    @Test
    fun hasCustomTuningIgnoresSiblingSettings() {
        val defaults = EngineConfig()
        val withOnlySiblingChanges = defaults.copy(
            autoDiscardScreenshots = !defaults.autoDiscardScreenshots,
            liteRtCaptureUseGpu = !defaults.liteRtCaptureUseGpu,
            engine = InferenceEngine.LITERT_EXPERIMENTAL,
            activeLiteRtPresetId = "custom.litertlm",
        )
        assertFalse(hasCustomTuning(withOnlySiblingChanges))
    }

    @Test
    fun hasCustomTuningDetectsEachTuningField() {
        val defaults = EngineConfig()
        assertTrue(hasCustomTuning(defaults.copy(extraInstructions = "Short titles")))
        assertTrue(hasCustomTuning(defaults.copy(contextTokens = 8192)))
        assertTrue(hasCustomTuning(defaults.copy(maxTokens = 2048)))
        assertTrue(hasCustomTuning(defaults.copy(enableReasoning = true)))
        assertTrue(hasCustomTuning(defaults.copy(temperature = 0.6f)))
    }

    @Test
    fun resetTuningFieldsPreservesSiblingSettings() {
        val defaults = EngineConfig()
        val customized = EngineConfig(
            extraInstructions = "Prefer concise bullets",
            contextTokens = 16384,
            maxTokens = 2048,
            temperature = 0.6f,
            enableReasoning = true,
            autoDiscardScreenshots = false,
            liteRtCaptureUseGpu = true,
            engine = InferenceEngine.LITERT_EXPERIMENTAL,
            activeLiteRtPresetId = "custom.litertlm",
        )

        val reset = resetTuningFields(customized)

        assertEquals(defaults.extraInstructions, reset.extraInstructions)
        assertEquals(defaults.contextTokens, reset.contextTokens)
        assertEquals(defaults.maxTokens, reset.maxTokens)
        assertEquals(defaults.enableReasoning, reset.enableReasoning)
        assertEquals(defaults.temperature, reset.temperature)
        assertEquals(false, reset.autoDiscardScreenshots)
        assertEquals(true, reset.liteRtCaptureUseGpu)
        assertEquals(InferenceEngine.LITERT_EXPERIMENTAL, reset.engine)
        assertEquals("custom.litertlm", reset.activeLiteRtPresetId)
        assertFalse(hasCustomTuning(reset))
    }
}
