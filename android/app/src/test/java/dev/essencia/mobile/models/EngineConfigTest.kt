package dev.essencia.mobile.models

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        assertTrue(config.autoDiscardScreenshots)
    }

    @Test
    fun autoDiscardScreenshotsPersistsAndResets() {
        val context = FakeEngineConfigContext()
        // Unwritten store loads the default (on).
        assertTrue(EngineConfigStore.load(context).autoDiscardScreenshots)
        // Off persists and survives a reload.
        EngineConfigStore.save(
            context,
            EngineConfigStore.load(context).copy(autoDiscardScreenshots = false),
        )
        assertFalse(EngineConfigStore.load(context).autoDiscardScreenshots)
        // Back on, and reset restores the default.
        EngineConfigStore.save(
            context,
            EngineConfigStore.load(context).copy(autoDiscardScreenshots = true),
        )
        assertTrue(EngineConfigStore.load(context).autoDiscardScreenshots)
        EngineConfigStore.reset(context)
        assertTrue(EngineConfigStore.load(context).autoDiscardScreenshots)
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
    fun reasoningIsOffForLiteAndRespectsToggleOtherwise() {
        assertEquals(false, EngineConfig.effectiveReasoning("lite", true))
        assertEquals(true, EngineConfig.effectiveReasoning("standard", true))
        assertEquals(false, EngineConfig.effectiveReasoning("standard", false))
        assertEquals(true, EngineConfig.effectiveReasoning(null, true))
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

    @Test
    fun draftKeepsWhitespaceWhileTyping() {
        // Field-reported 2026-12-15: the editor ran the trimmed
        // save-path sanitizer on every keystroke, so trailing
        // spaces and paragraph breaks vanished as fast as they
        // were typed. The draft must keep them verbatim…
        assertEquals(
            "Keep titles short.\n\n  ",
            EngineConfig.sanitizeExtraInstructionsDraft(
                "Keep titles short.\n\n  ",
            ),
        )
        assertEquals(" a b ", EngineConfig.sanitizeExtraInstructionsDraft(" a b "))
        // …while sharing the control-char filter and the cap.
        assertEquals("ab\tc", EngineConfig.sanitizeExtraInstructionsDraft("a\u0007b\tc"))
        val long = EngineConfig.sanitizeExtraInstructionsDraft("x".repeat(900))
        assertEquals(EngineConfig.MAX_EXTRA_INSTRUCTIONS_CHARS, long.length)
        // And the persisted path still trims what the draft kept.
        assertEquals(
            "Keep titles short.",
            EngineConfig.sanitizeExtraInstructions(
                EngineConfig.sanitizeExtraInstructionsDraft("Keep titles short.  "),
            ),
        )
    }
}

/** JVM-safe Context: in-memory SharedPreferences only. */
private class FakeEngineConfigContext : ContextWrapper(null) {
    private val prefs = EngineConfigTestPrefs()

    override fun getApplicationContext(): Context = this
    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = prefs
}

/** Minimal in-memory [SharedPreferences] — same strict-fake pattern
 *  as ModelsControllerTest (no Robolectric in this suite); uniquely
 *  named so it never collides with that file's private fake. */
private class EngineConfigTestPrefs : SharedPreferences {
    private val values = mutableMapOf<String, Any?>()

    override fun getAll(): MutableMap<String, *> = values

    override fun getString(key: String, defValue: String?): String? =
        values[key] as? String ?: defValue

    override fun getStringSet(
        key: String,
        defValues: MutableSet<String>?,
    ): MutableSet<String>? {
        val stored = values[key]
        if (stored is Set<*>) return stored.mapTo(mutableSetOf()) { it as String }
        return defValues
    }

    override fun getInt(key: String, defValue: Int): Int = values[key] as? Int ?: defValue

    override fun getLong(key: String, defValue: Long): Long = values[key] as? Long ?: defValue

    override fun getFloat(key: String, defValue: Float): Float = values[key] as? Float ?: defValue

    override fun getBoolean(key: String, defValue: Boolean): Boolean =
        values[key] as? Boolean ?: defValue

    override fun contains(key: String): Boolean = key in values

    override fun edit(): SharedPreferences.Editor = FakeEditor()

    override fun registerOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) = Unit

    override fun unregisterOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) = Unit

    private inner class FakeEditor : SharedPreferences.Editor {
        private val staged = mutableMapOf<String, Any?>()
        private val dropped = mutableSetOf<String>()
        private var cleared = false

        override fun putString(key: String, value: String?) = apply { staged[key] = value }

        override fun putStringSet(key: String, set: MutableSet<String>?) =
            apply { staged[key] = set }

        override fun putInt(key: String, value: Int) = apply { staged[key] = value }

        override fun putLong(key: String, value: Long) = apply { staged[key] = value }

        override fun putFloat(key: String, value: Float) = apply { staged[key] = value }

        override fun putBoolean(key: String, value: Boolean) = apply { staged[key] = value }

        override fun remove(key: String) = apply {
            staged.remove(key)
            dropped += key
        }

        override fun clear() = apply { cleared = true }

        override fun commit(): Boolean {
            flush()
            return true
        }

        override fun apply() {
            flush()
        }

        private fun flush() {
            if (cleared) values.clear()
            dropped.forEach { values.remove(it) }
            staged.forEach { (key, value) -> values[key] = value }
            cleared = false
            dropped.clear()
            staged.clear()
        }
    }
}
