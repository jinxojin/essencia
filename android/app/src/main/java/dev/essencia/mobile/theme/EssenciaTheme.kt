package dev.essencia.mobile.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf

/** The three TOKENS.toml palettes. Extra Dark is the OLED pure-black tier. */
enum class EssenciaPalette {
    Light,
    Dark,
    ExtraDark,
}

fun EssenciaPalette.toColorPalette(): EssenciaColorPalette = when (this) {
    EssenciaPalette.Light -> EssenciaTokens.Light
    EssenciaPalette.Dark -> EssenciaTokens.Dark
    EssenciaPalette.ExtraDark -> EssenciaTokens.ExtraDark
}

val LocalEssenciaColors = staticCompositionLocalOf<EssenciaColorPalette> {
    EssenciaTokens.Dark
}

/**
 * Token access point for screens. Read colors via `EssenciaTheme.colors`,
 * spacing/radii/type via the `EssenciaSpacing`/`EssenciaRadius`/
 * `EssenciaTypeSizes` objects in Tokens.kt. Never invent local values.
 */
object EssenciaTheme {
    val colors: EssenciaColorPalette
        @Composable get() = LocalEssenciaColors.current

    val spacing: EssenciaSpacing = EssenciaSpacing
    val radius: EssenciaRadius = EssenciaRadius
    val typeSizes: EssenciaTypeSizes = EssenciaTypeSizes
}

@Composable
fun EssenciaTheme(
    palette: EssenciaPalette = EssenciaPalette.Dark,
    iconPack: EssenciaIconPack = EssenciaIconPack.Classic,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(
        LocalEssenciaColors provides palette.toColorPalette(),
        LocalEssenciaIconPack provides iconPack,
        content = content,
    )
}
