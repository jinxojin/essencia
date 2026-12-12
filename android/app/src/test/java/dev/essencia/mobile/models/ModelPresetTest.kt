package dev.essencia.mobile.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-0081 preset storage/migration pure logic. */
class ModelPresetTest {

    private fun preset(
        id: String = "p1",
        name: String = "Big",
        text: String? = "custom:big.gguf",
        speech: String? = null,
        vision: String? = "qwen3.5-2b-mmproj-f16",
    ) = ModelPreset(id, name, text, speech, vision)

    @Test
    fun presetsRoundTripThroughSerialization() {
        val presets = listOf(
            preset(),
            preset(id = "p2", name = "Quiet", text = null, speech = "custom:w.bin", vision = null),
        )
        val restored = ModelRegistry.deserializePresets(
            ModelRegistry.serializePresets(presets),
        )
        assertEquals(presets, restored)
        assertEquals(emptyList<ModelPreset>(), ModelRegistry.deserializePresets(null))
        assertEquals(emptyList<ModelPreset>(), ModelRegistry.deserializePresets("  "))
        // Malformed lines are skipped, not fatal.
        assertEquals(
            listOf(presets[0]),
            ModelRegistry.deserializePresets("garbage\n" + ModelRegistry.serializePresets(listOf(presets[0]))),
        )
    }

    @Test
    fun migratedPresetPreservesOverridesOverPackSlots() {
        val overrides = mapOf(
            ModelTask.TEXT to "custom:big.gguf",
            ModelTask.SPEECH to null,
            ModelTask.VISION to null,
        )
        val migrated = ModelRegistry.migratedPreset(overrides, "lite")!!
        assertEquals(ModelRegistry.MIGRATED_PRESET_NAME, migrated.name)
        assertEquals("custom:big.gguf", migrated.textRef)
        // Unset slots fall back to the selected pack's catalog models.
        assertEquals("whisper-base-q5", migrated.speechRef)
        assertEquals("qwen3.5-0.8b-mmproj-f16", migrated.visionRef)
    }

    @Test
    fun migratedPresetIsNullWithoutOverrides() {
        val overrides = ModelTask.entries.associateWith { null }
        assertNull(ModelRegistry.migratedPreset(overrides, "standard"))
    }

    @Test
    fun presetNameValidationAndSanitization() {
        assertEquals("Give the preset a name.", ModelRegistry.presetNameError("", emptyList(), null))
        val existing = listOf(preset())
        assertEquals(
            "A preset with this name already exists.",
            ModelRegistry.presetNameError("big", existing, excludeId = null),
        )
        // Renaming a preset to its own name (any case) is allowed.
        assertNull(ModelRegistry.presetNameError("BIG", existing, excludeId = "p1"))
        assertNull(ModelRegistry.presetNameError("Other", existing, excludeId = null))

        assertEquals("My preset", ModelRegistry.sanitizePresetName("  My preset\n"))
        assertEquals("a b", ModelRegistry.sanitizePresetName("ab"))
        assertTrue(ModelRegistry.sanitizePresetName("x".repeat(80)).length == 48)
    }

    @Test
    fun refForAndWithRefCoverAllTasks() {
        val p = preset(speech = "custom:w.bin")
        assertEquals("custom:big.gguf", p.refFor(ModelTask.TEXT))
        assertEquals("custom:w.bin", p.refFor(ModelTask.SPEECH))
        val cleared = p.withRef(ModelTask.SPEECH, null)
        assertNull(cleared.speechRef)
        assertEquals("custom:big.gguf", cleared.textRef)
    }
}
