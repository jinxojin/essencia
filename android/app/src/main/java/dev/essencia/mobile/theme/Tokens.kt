package dev.essencia.mobile.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit

/**
 * Essencia design tokens — the public token API.
 *
 * Canonical values (three palettes, spacing, radius, type sizes) are
 * generated into `GeneratedTokens.kt` by `scripts/gen_tokens.py` from the
 * desktop `design/TOKENS.toml` (single source of truth) and delegated here;
 * `TokensParityTest` verifies every delegated value against that file.
 * `Tokens.kt` and the generated `GeneratedTokens.kt` are the only files
 * allowed to contain hex color literals (enforced by DesignRulesTest).
 * Change tokens in TOKENS.toml first, then regenerate.
 *
 * Mobile-only additions, pending desktop TOKENS.toml entries:
 * `highlightFill` / `highlightInk` (ADR-0071, Light values amended
 * by ADR-0074) — the selected-state fill and the ink drawn on it;
 * Light takes Essential Yellow + ink, Dark/ExtraDark keep the light
 * fill. And `greyStrong` (ADR-0072) — one grey level darker than
 * `dividerStrong`, retained as the strongest grey fill tier.
 * And `widgetSurface` (ADR-0097) — homescreen widget card fill:
 * white in Light, `#1B1B1B` in Dark/ExtraDark (maintainer-
 * selected to match neighboring widgets' dark grey; the
 * resource mirrors live in drawable-night/bg_widget_card.xml).
 * These live here, not in the generated file. ParityTest only checks
 * fields present in the TOML, so they do not drift it.
 */
data class EssenciaColorPalette(
    val background: Color,
    val surface: Color,
    val surfaceRaised: Color,
    val textDisplay: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val dividerSubtle: Color,
    val dividerStrong: Color,
    val accent: Color,
    val accentText: Color,
    val accentInk: Color,
    val focusRing: Color,
    val success: Color,
    val warning: Color,
    val error: Color,
    val essentialYellow: Color,
    val essentialYellowInk: Color,
    val essentialYellowText: Color,
    val essentialYellowSurface: Color,
    /** Selected-state fill (Primary buttons, selected pills/tabs, switch-on). */
    val highlightFill: Color,
    /** Text/icon ink on [highlightFill]. */
    val highlightInk: Color,
    /**
     * One neutral grey level darker than [dividerStrong] (ADR-0072):
     * the strongest grey fill tier. Light's [highlightFill] takes this
     * level; Dark/ExtraDark define it for palette completeness.
     */
    val greyStrong: Color,
    /**
     * Homescreen widget card fill (ADR-0097): white in Light,
     * `#1B1B1B` in Dark/ExtraDark. Mobile-only pending a desktop
     * TOKENS.toml entry; widget drawables mirror these values.
     */
    val widgetSurface: Color,
)

object EssenciaTokens {
    val Light: EssenciaColorPalette = EssenciaColorPalette(
        background = GeneratedPalettes.Light.background,
        surface = GeneratedPalettes.Light.surface,
        surfaceRaised = GeneratedPalettes.Light.surfaceRaised,
        textDisplay = GeneratedPalettes.Light.textDisplay,
        textPrimary = GeneratedPalettes.Light.textPrimary,
        textSecondary = GeneratedPalettes.Light.textSecondary,
        textMuted = GeneratedPalettes.Light.textMuted,
        dividerSubtle = GeneratedPalettes.Light.dividerSubtle,
        dividerStrong = GeneratedPalettes.Light.dividerStrong,
        accent = GeneratedPalettes.Light.accent,
        accentText = GeneratedPalettes.Light.accentText,
        accentInk = GeneratedPalettes.Light.accentInk,
        focusRing = GeneratedPalettes.Light.focusRing,
        success = GeneratedPalettes.Light.success,
        warning = GeneratedPalettes.Light.warning,
        error = GeneratedPalettes.Light.error,
        essentialYellow = GeneratedPalettes.Light.essentialYellow,
        essentialYellowInk = GeneratedPalettes.Light.essentialYellowInk,
        essentialYellowText = GeneratedPalettes.Light.essentialYellowText,
        essentialYellowSurface = GeneratedPalettes.Light.essentialYellowSurface,
        // Essential Yellow fill with ink-black text (ADR-0074):
        // white ink measured 1.64:1 (illegible); ink on yellow is
        // 11.49:1. Same values as essentialYellow/essentialYellowInk.
        highlightFill = Color(0xFFF5C400),
        highlightInk = Color(0xFF111111),
        greyStrong = Color(0xFF999999),
        widgetSurface = Color(0xFFFFFFFF),
    )

    val Dark: EssenciaColorPalette = EssenciaColorPalette(
        background = GeneratedPalettes.Dark.background,
        surface = GeneratedPalettes.Dark.surface,
        surfaceRaised = GeneratedPalettes.Dark.surfaceRaised,
        textDisplay = GeneratedPalettes.Dark.textDisplay,
        textPrimary = GeneratedPalettes.Dark.textPrimary,
        textSecondary = GeneratedPalettes.Dark.textSecondary,
        textMuted = GeneratedPalettes.Dark.textMuted,
        dividerSubtle = GeneratedPalettes.Dark.dividerSubtle,
        dividerStrong = GeneratedPalettes.Dark.dividerStrong,
        accent = GeneratedPalettes.Dark.accent,
        accentText = GeneratedPalettes.Dark.accentText,
        accentInk = GeneratedPalettes.Dark.accentInk,
        focusRing = GeneratedPalettes.Dark.focusRing,
        success = GeneratedPalettes.Dark.success,
        warning = GeneratedPalettes.Dark.warning,
        error = GeneratedPalettes.Dark.error,
        essentialYellow = GeneratedPalettes.Dark.essentialYellow,
        essentialYellowInk = GeneratedPalettes.Dark.essentialYellowInk,
        essentialYellowText = GeneratedPalettes.Dark.essentialYellowText,
        essentialYellowSurface = GeneratedPalettes.Dark.essentialYellowSurface,
        highlightFill = Color(0xFFEDEDED),
        highlightInk = Color(0xFF111111),
        greyStrong = Color(0xFF555555),
        widgetSurface = Color(0xFF1B1B1B),
    )

    val ExtraDark: EssenciaColorPalette = EssenciaColorPalette(
        background = GeneratedPalettes.ExtraDark.background,
        surface = GeneratedPalettes.ExtraDark.surface,
        surfaceRaised = GeneratedPalettes.ExtraDark.surfaceRaised,
        textDisplay = GeneratedPalettes.ExtraDark.textDisplay,
        textPrimary = GeneratedPalettes.ExtraDark.textPrimary,
        textSecondary = GeneratedPalettes.ExtraDark.textSecondary,
        textMuted = GeneratedPalettes.ExtraDark.textMuted,
        dividerSubtle = GeneratedPalettes.ExtraDark.dividerSubtle,
        dividerStrong = GeneratedPalettes.ExtraDark.dividerStrong,
        accent = GeneratedPalettes.ExtraDark.accent,
        accentText = GeneratedPalettes.ExtraDark.accentText,
        accentInk = GeneratedPalettes.ExtraDark.accentInk,
        focusRing = GeneratedPalettes.ExtraDark.focusRing,
        success = GeneratedPalettes.ExtraDark.success,
        warning = GeneratedPalettes.ExtraDark.warning,
        error = GeneratedPalettes.ExtraDark.error,
        essentialYellow = GeneratedPalettes.ExtraDark.essentialYellow,
        essentialYellowInk = GeneratedPalettes.ExtraDark.essentialYellowInk,
        essentialYellowText = GeneratedPalettes.ExtraDark.essentialYellowText,
        essentialYellowSurface = GeneratedPalettes.ExtraDark.essentialYellowSurface,
        highlightFill = Color(0xFFEDEDED),
        highlightInk = Color(0xFF000000),
        greyStrong = Color(0xFF4D4D4D),
        widgetSurface = Color(0xFF1B1B1B),
    )
}

/**
 * Spacing steps from [GeneratedSpacing] (TOKENS.toml [spacing], 4dp grid).
 *
 * Values are measured geometry in places — dock, composer, search parity —
 * never rescale casually.
 *
 * Grouping rhythm (ADR-0093): xs = tight pairs (title↔description),
 * sm = within-cluster + divider groups (sm+hairline+sm), smd =
 * header→first control, md = card padding + between-card gaps.
 * lg/xl stay out of cards/pages; related sits close, unrelated apart.
 */
object EssenciaSpacing {
    val xs: Dp = GeneratedSpacing.xs
    val sm: Dp = GeneratedSpacing.sm
    val smd: Dp = GeneratedSpacing.smd
    val md: Dp = GeneratedSpacing.md
    val mlg: Dp = GeneratedSpacing.mlg
    val lg: Dp = GeneratedSpacing.lg
    val xl: Dp = GeneratedSpacing.xl
    val xxl: Dp = GeneratedSpacing.xxl
    val xxxl: Dp = GeneratedSpacing.xxxl
}

/**
 * Radii from [GeneratedRadius] (TOKENS.toml [radius]:
 * none/small/medium/pill, parity-tested against desktop). `medium` is
 * the surface radius (cards/panels): overwritten 8 → 20 canonical on
 * both platforms 2026-12-14 (ADR-0095), closing the ADR-0094 mobile
 * `card` divergence — there is no separate card token anymore.
 */
object EssenciaRadius {
    val none: Dp = GeneratedRadius.none
    val small: Dp = GeneratedRadius.small
    val medium: Dp = GeneratedRadius.medium
    val pill: Dp = GeneratedRadius.pill
}

/** Type sizes from [GeneratedTypeSizes] (TOKENS.toml [typography.desktop], sp on mobile). */
object EssenciaTypeSizes {
    val display: TextUnit = GeneratedTypeSizes.display
    val xl: TextUnit = GeneratedTypeSizes.xl
    val lg: TextUnit = GeneratedTypeSizes.lg
    val md: TextUnit = GeneratedTypeSizes.md
    val body: TextUnit = GeneratedTypeSizes.body
    val small: TextUnit = GeneratedTypeSizes.small
    val caption: TextUnit = GeneratedTypeSizes.caption
}