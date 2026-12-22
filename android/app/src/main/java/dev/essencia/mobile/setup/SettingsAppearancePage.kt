package dev.essencia.mobile.setup


import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.EssenciaPill
import dev.essencia.mobile.components.EssenciaPillRow
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme

@Composable
internal fun SettingsAppearancePage(
    themeMode: String,
    onThemeModeChange: (String) -> Unit,
    extraDark: Boolean,
    onExtraDarkChange: (Boolean) -> Unit,
) {
    val colors = EssenciaTheme.colors

    EssenciaCard(padding = EssenciaSpacing.md) {
        SettingsCardTitle("Theme")
        // Card description removed 2026-12-22 (maintainer request):
        // the pills carry the choice; only Extra dark keeps a
        // (single-sentence) explanation below.
        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
        EssenciaPillRow {
            listOf(
                "system" to "System",
                "light" to "Light",
                "dark" to "Dark",
            ).forEach { (key, label) ->
                EssenciaPill(
                    label = label,
                    selected = themeMode == key,
                    // Equal thirds across the card (ADR-0029).
                    modifier = Modifier.weight(1f),
                    onClick = { onThemeModeChange(key) },
                )
            }
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaDivider()
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        SettingsSwitchSection(
            title = "Extra dark",
            description = "Use pure black for dark mode on OLED screens.",
            checked = extraDark,
            enabled = themeMode == "dark" ||
                (themeMode == "system" && isSystemInDarkTheme()),
            onCheckedChange = onExtraDarkChange,
        )
    }
}
