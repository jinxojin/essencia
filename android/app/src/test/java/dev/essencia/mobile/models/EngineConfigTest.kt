package dev.essencia.mobile.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-0084 engine-configuration defaults, clamps, and sanitizing. */
class EngineConfigTest {

    @Test
    fun defaultsMatchPreviousEngineBehaviour() {
        val config = EngineConfig()
        assertEquals("", config.extraInstructions)
        assertEquals(4096, config.contextTokens)
        assertEquals(1024, config.maxTokens)
        assertEquals(0.1f, config.temperature)
    }

    @Test
    fun clampsAcceptOnlyOfferedOptions() {
        assertEquals(4096, EngineConfig.clampContextTokens(4096))
        assertEquals(8192, EngineConfig.clampContextTokens(8192))
        assertEquals(4096, EngineConfig.clampContextTokens(0))
        assertEquals(4096, EngineConfig.clampContextTokens(999_999))

        assertEquals(512, EngineConfig.clampMaxTokens(512))
        assertEquals(2048, EngineConfig.clampMaxTokens(2048))
        assertEquals(1024, EngineConfig.clampMaxTokens(-1))

        assertEquals(0.1f, EngineConfig.clampTemperature(0.1f))
        assertEquals(0.3f, EngineConfig.clampTemperature(0.32f))
        assertEquals(0.6f, EngineConfig.clampTemperature(5f))
    }

    @Test
    fun extraInstructionsSanitizedAndCapped() {
        assertEquals(
            "Keep titles short.\nSecond line",
            EngineConfig.sanitizeExtraInstructions(
                "  Keep titles short.\nSecond line  ",
            ),
        )
        val cleaned = EngineConfig.sanitizeExtraInstructions(
            "a\u0007b\tc",
        )
        assertEquals("ab\tc", cleaned)
        val long = EngineConfig.sanitizeExtraInstructions("x".repeat(900))
        assertTrue(long.length == EngineConfig.MAX_EXTRA_INSTRUCTIONS_CHARS)
    }
}
