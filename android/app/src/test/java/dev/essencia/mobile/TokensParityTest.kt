package dev.essencia.mobile

import androidx.compose.ui.graphics.Color
import dev.essencia.mobile.theme.EssenciaColorPalette
import dev.essencia.mobile.theme.EssenciaRadius
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTokens
import dev.essencia.mobile.theme.EssenciaTypeSizes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rollout #1 parity: every hex color, spacing step, radius, and type size
 * in desktop `design/TOKENS.toml` must match `theme/Tokens.kt` 1:1 across
 * all three palettes. Skips cleanly when the sibling desktop checkout is
 * absent (fresh clone / CI without the sibling).
 */
class TokensParityTest {

    private fun locateTokensToml(): File? {
        System.getenv("ESSENCIA_DESKTOP_REPO")
            ?.let { File(it, "design/TOKENS.toml") }
            ?.takeIf { it.isFile }
            ?.let { return it }
        var dir: File? = File(System.getProperty("user.dir"))
        while (dir != null) {
            val direct = File(dir, "essencia-desktop/design/TOKENS.toml")
            if (direct.isFile) return direct
            dir = dir.parentFile
        }
        return null
    }

    /** Minimal section/key parser for the flat TOKENS.toml shape (no deps). */
    private class Parsed(
        val colors: Map<String, Map<String, String>>,
        val spacing: Map<String, Int>,
        val radius: Map<String, Int>,
        val typeSizes: Map<String, Int>,
    )

    private fun parse(file: File): Parsed {
        val colors = mutableMapOf<String, MutableMap<String, String>>()
        val spacing = mutableMapOf<String, Int>()
        val radius = mutableMapOf<String, Int>()
        val typeSizes = mutableMapOf<String, Int>()
        var section = ""
        val header = Regex("^\\[([^\\]]+)\\]")
        val kv = Regex("^([A-Za-z_][A-Za-z0-9_]*)\\s*=\\s*(.+)$")
        for (rawLine in file.readLines()) {
            val line = stripComment(rawLine).trim()
            if (line.isEmpty()) continue
            val headerMatch = header.matchEntire(line)
            if (headerMatch != null) {
                section = headerMatch.groupValues[1].trim()
                continue
            }
            val match = kv.matchEntire(line) ?: continue
            val key = match.groupValues[1]
            val value = match.groupValues[2].trim().removeSurrounding("\"")
            when (section) {
                "colors.light", "colors.dark", "colors.extra_dark" -> {
                    colors.getOrPut(section) { mutableMapOf() }[key] = value
                }
                "spacing" -> spacing[key] = value.toIntOrNull() ?: error("bad spacing $key=$value")
                "radius" -> radius[key] = value.toIntOrNull() ?: error("bad radius $key=$value")
                "typography.desktop" -> {
                    typeSizes[key] = value.toIntOrNull() ?: error("bad type size $key=$value")
                }
            }
        }
        return Parsed(colors, spacing, radius, typeSizes)
    }

    /** Cuts a `#` comment that is outside double quotes (hex values contain #). */
    private fun stripComment(line: String): String {
        var inQuotes = false
        for ((index, ch) in line.withIndex()) {
            when {
                ch == '"' -> inQuotes = !inQuotes
                ch == '#' && !inQuotes -> return line.substring(0, index)
            }
        }
        return line
    }

    private fun colorField(palette: EssenciaColorPalette, key: String): Color = when (key) {
        "background" -> palette.background
        "surface" -> palette.surface
        "surface_raised" -> palette.surfaceRaised
        "text_display" -> palette.textDisplay
        "text_primary" -> palette.textPrimary
        "text_secondary" -> palette.textSecondary
        "text_muted" -> palette.textMuted
        "divider_subtle" -> palette.dividerSubtle
        "divider_strong" -> palette.dividerStrong
        "accent" -> palette.accent
        "accent_text" -> palette.accentText
        "accent_ink" -> palette.accentInk
        "focus_ring" -> palette.focusRing
        "success" -> palette.success
        "warning" -> palette.warning
        "error" -> palette.error
        "essential_yellow" -> palette.essentialYellow
        "essential_yellow_ink" -> palette.essentialYellowInk
        "essential_yellow_text" -> palette.essentialYellowText
        "essential_yellow_surface" -> palette.essentialYellowSurface
        else -> error("no EssenciaColorPalette field for token $key")
    }

    private fun hexToColor(hex: String): Color {
        require(hex.matches(Regex("^#[0-9A-Fa-f]{6}$"))) { "bad hex token: $hex" }
        val rgb = hex.removePrefix("#").toLong(16)
        return Color(0xFF000000L or rgb)
    }

    @Test
    fun tokensKt_matchesDesktopTokensToml() {
        val toml = locateTokensToml()
        if (toml == null) {
            // Sibling checkout absent (CI/fresh clone): skip cleanly.
            return
        }
        val parsed = parse(toml)

        val palettes = mapOf(
            "colors.light" to EssenciaTokens.Light,
            "colors.dark" to EssenciaTokens.Dark,
            "colors.extra_dark" to EssenciaTokens.ExtraDark,
        )
        assertEquals("all 3 palettes present", palettes.keys, parsed.colors.keys)
        for ((section, palette) in palettes) {
            val entries = parsed.colors.getValue(section)
            assertEquals("$section token count", 20, entries.size)
            for ((key, hex) in entries) {
                assertEquals("$section/$key", hexToColor(hex), colorField(palette, key))
            }
        }

        val spacingByKey = mapOf(
            "xs" to EssenciaSpacing.xs,
            "sm" to EssenciaSpacing.sm,
            "smd" to EssenciaSpacing.smd,
            "md" to EssenciaSpacing.md,
            "mlg" to EssenciaSpacing.mlg,
            "lg" to EssenciaSpacing.lg,
            "xl" to EssenciaSpacing.xl,
            "xxl" to EssenciaSpacing.xxl,
            "xxxl" to EssenciaSpacing.xxxl,
        )
        assertEquals(spacingByKey.keys, parsed.spacing.keys)
        for ((key, dp) in spacingByKey) {
            assertEquals("spacing/$key", parsed.spacing.getValue(key).toFloat(), dp.value)
        }

        val radiusByKey = mapOf(
            "none" to EssenciaRadius.none,
            "small" to EssenciaRadius.small,
            "medium" to EssenciaRadius.medium,
            "pill" to EssenciaRadius.pill,
        )
        assertEquals(radiusByKey.keys, parsed.radius.keys)
        for ((key, dp) in radiusByKey) {
            assertEquals("radius/$key", parsed.radius.getValue(key).toFloat(), dp.value)
        }

        val typeByKey = mapOf(
            "display" to EssenciaTypeSizes.display,
            "xl" to EssenciaTypeSizes.xl,
            "lg" to EssenciaTypeSizes.lg,
            "md" to EssenciaTypeSizes.md,
            "body" to EssenciaTypeSizes.body,
            "small" to EssenciaTypeSizes.small,
            "caption" to EssenciaTypeSizes.caption,
        )
        assertEquals(typeByKey.keys, parsed.typeSizes.keys)
        for ((key, sp) in typeByKey) {
            assertEquals("typography.desktop/$key", parsed.typeSizes.getValue(key).toFloat(), sp.value)
        }

        assertTrue("parity assertions actually ran", parsed.colors.size == 3)
    }
}
