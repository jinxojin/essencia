package dev.essencia.mobile.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Essencia design tokens — the ONLY file allowed to contain hex color
 * literals (enforced by DesignRulesTest).
 *
 * Source of truth: desktop `design/TOKENS.toml`. Values are mirrored 1:1
 * and verified by TokensParityTest against that file. Change tokens in
 * TOKENS.toml first, then mirror them here.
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
 * ParityTest only checks fields present in the TOML, so these do
 * not drift it.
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
        background = Color(0xFFF2F2F2),
        surface = Color(0xFFFFFFFF),
        surfaceRaised = Color(0xFFEAEAEA),
        textDisplay = Color(0xFF111111),
        textPrimary = Color(0xFF1C1C1C),
        textSecondary = Color(0xFF666666),
        textMuted = Color(0xFF8C8C8C),
        dividerSubtle = Color(0xFFE2E2E2),
        dividerStrong = Color(0xFFCCCCCC),
        accent = Color(0xFFD71921),
        accentText = Color(0xFFC2141C),
        accentInk = Color(0xFFFFFFFF),
        focusRing = Color(0xFF2563EB),
        success = Color(0xFF15803D),
        warning = Color(0xFFB45309),
        error = Color(0xFFC2141C),
        essentialYellow = Color(0xFFF5C400),
        essentialYellowInk = Color(0xFF111111),
        essentialYellowText = Color(0xFF7A5900),
        essentialYellowSurface = Color(0xFFFDF6D8),
        // Essential Yellow fill with ink-black text (ADR-0074):
        // white ink measured 1.64:1 (illegible); ink on yellow is
        // 11.49:1. Same values as essentialYellow/essentialYellowInk.
        highlightFill = Color(0xFFF5C400),
        highlightInk = Color(0xFF111111),
        greyStrong = Color(0xFF999999),
        widgetSurface = Color(0xFFFFFFFF),
    )

    val Dark: EssenciaColorPalette = EssenciaColorPalette(
        background = Color(0xFF111111),
        surface = Color(0xFF1A1A1A),
        surfaceRaised = Color(0xFF242424),
        textDisplay = Color(0xFFFFFFFF),
        textPrimary = Color(0xFFEDEDED),
        textSecondary = Color(0xFF9A9A9A),
        textMuted = Color(0xFF6B6B6B),
        dividerSubtle = Color(0xFF2A2A2A),
        dividerStrong = Color(0xFF3D3D3D),
        accent = Color(0xFFD71921),
        accentText = Color(0xFFFF4438),
        accentInk = Color(0xFFFFFFFF),
        focusRing = Color(0xFF3B82F6),
        success = Color(0xFF22C55E),
        warning = Color(0xFFF59E0B),
        error = Color(0xFFFF4438),
        essentialYellow = Color(0xFFFFD400),
        essentialYellowInk = Color(0xFF111111),
        essentialYellowText = Color(0xFFFFD400),
        essentialYellowSurface = Color(0xFF2B2510),
        highlightFill = Color(0xFFEDEDED),
        highlightInk = Color(0xFF111111),
        greyStrong = Color(0xFF555555),
        widgetSurface = Color(0xFF1B1B1B),
    )

    val ExtraDark: EssenciaColorPalette = EssenciaColorPalette(
        background = Color(0xFF000000),
        surface = Color(0xFF0E0E0E),
        surfaceRaised = Color(0xFF171717),
        textDisplay = Color(0xFFFFFFFF),
        textPrimary = Color(0xFFEDEDED),
        textSecondary = Color(0xFF8C8C8C),
        textMuted = Color(0xFF5A5A5A),
        dividerSubtle = Color(0xFF222222),
        dividerStrong = Color(0xFF333333),
        accent = Color(0xFFD71921),
        accentText = Color(0xFFFF4438),
        accentInk = Color(0xFFFFFFFF),
        focusRing = Color(0xFF3B82F6),
        success = Color(0xFF22C55E),
        warning = Color(0xFFF59E0B),
        error = Color(0xFFFF4438),
        essentialYellow = Color(0xFFFFD400),
        essentialYellowInk = Color(0xFF111111),
        essentialYellowText = Color(0xFFFFD400),
        essentialYellowSurface = Color(0xFF221D0A),
        highlightFill = Color(0xFFEDEDED),
        highlightInk = Color(0xFF000000),
        greyStrong = Color(0xFF4D4D4D),
        widgetSurface = Color(0xFF1B1B1B),
    )
}

/** Spacing scale from TOKENS.toml [spacing] (4dp grid). */
/**
 * Spacing steps (values are measured geometry in places — dock,
 * composer, search parity — never rescale casually).
 *
 * Grouping rhythm (ADR-0093): xs = tight pairs (title↔description),
 * sm = within-cluster + divider groups (sm+hairline+sm), smd =
 * header→first control, md = card padding + between-card gaps.
 * lg/xl stay out of cards/pages; related sits close, unrelated apart.
 */
object EssenciaSpacing {
    val xs: Dp = 4.dp
    val sm: Dp = 8.dp
    val smd: Dp = 12.dp
    val md: Dp = 16.dp
    val mlg: Dp = 20.dp
    val lg: Dp = 24.dp
    val xl: Dp = 32.dp
    val xxl: Dp = 48.dp
    val xxxl: Dp = 64.dp
}

/**
 * Radii from TOKENS.toml [radius] (none/small/medium/pill,
 * parity-tested against desktop). `medium` is the surface
 * radius (cards/panels): overwritten 8 → 20 canonical on both
 * platforms 2026-12-14 (ADR-0095), closing the ADR-0094 mobile
 * `card` divergence — there is no separate card token anymore.
 */
object EssenciaRadius {
    val none: Dp = 0.dp
    val small: Dp = 6.dp
    val medium: Dp = 20.dp
    val pill: Dp = 9999.dp
}

/** Type sizes from TOKENS.toml [typography.desktop] (sp on mobile). */
object EssenciaTypeSizes {
    val display: TextUnit = 36.sp
    val xl: TextUnit = 28.sp
    val lg: TextUnit = 22.sp
    val md: TextUnit = 18.sp
    val body: TextUnit = 14.sp
    val small: TextUnit = 13.sp
    val caption: TextUnit = 11.sp
}
