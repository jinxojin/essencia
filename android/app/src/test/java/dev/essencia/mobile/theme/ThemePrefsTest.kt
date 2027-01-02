package dev.essencia.mobile.theme

import org.junit.Assert.assertEquals
import org.junit.Test

class ThemePrefsTest {
    @Test
    fun fromStorageParsesKnownValuesAndDefaultsToSystem() {
        assertEquals(ThemeMode.System, ThemeMode.fromStorage("system"))
        assertEquals(ThemeMode.Light, ThemeMode.fromStorage("light"))
        assertEquals(ThemeMode.Dark, ThemeMode.fromStorage("dark"))
        assertEquals(ThemeMode.System, ThemeMode.fromStorage(null))
        assertEquals(ThemeMode.System, ThemeMode.fromStorage(""))
        assertEquals(ThemeMode.System, ThemeMode.fromStorage("oled"))
        assertEquals(ThemeMode.System, ThemeMode.fromStorage("DARK"))
    }

    @Test
    fun resolvePaletteCoversAllModeExtraDarkAndSystemDarkCombinations() {
        assertEquals(
            EssenciaPalette.Light,
            ThemePrefs.resolvePalette(ThemeMode.Light, extraDark = false, systemDark = false),
        )
        assertEquals(
            EssenciaPalette.Light,
            ThemePrefs.resolvePalette(ThemeMode.Light, extraDark = true, systemDark = true),
        )
        assertEquals(
            EssenciaPalette.Dark,
            ThemePrefs.resolvePalette(ThemeMode.Dark, extraDark = false, systemDark = false),
        )
        assertEquals(
            EssenciaPalette.ExtraDark,
            ThemePrefs.resolvePalette(ThemeMode.Dark, extraDark = true, systemDark = false),
        )
        assertEquals(
            EssenciaPalette.Light,
            ThemePrefs.resolvePalette(ThemeMode.System, extraDark = false, systemDark = false),
        )
        assertEquals(
            EssenciaPalette.Light,
            ThemePrefs.resolvePalette(ThemeMode.System, extraDark = true, systemDark = false),
        )
        assertEquals(
            EssenciaPalette.Dark,
            ThemePrefs.resolvePalette(ThemeMode.System, extraDark = false, systemDark = true),
        )
        assertEquals(
            EssenciaPalette.ExtraDark,
            ThemePrefs.resolvePalette(ThemeMode.System, extraDark = true, systemDark = true),
        )
    }
}
