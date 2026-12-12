package dev.essencia.mobile.setup


import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes

@Composable
internal fun SettingsAboutPage() {
    val colors = EssenciaTheme.colors

    EssenciaCard(padding = EssenciaSpacing.lg) {
        Text(
            "Essencia",
            color = colors.textPrimary,
            fontSize = EssenciaTypeSizes.md,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        Text(
            "0.1.0",
            color = colors.textMuted,
            fontSize = EssenciaTypeSizes.small,
            fontFamily = FontFamily.Monospace,
            style = TextStyle(fontFeatureSettings = "tnum"),
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        SettingsCardDescription(
            "Development build. Local-first capture and sync — " +
                "your notes stay on your devices; sync traffic " +
                "is end-to-end encrypted.",
        )
    }
}
