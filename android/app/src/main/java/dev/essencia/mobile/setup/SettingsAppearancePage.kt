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
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        SettingsCardDescription(
            "Choose how Essencia looks. System follows your " +
                "phone's appearance; Light and Dark are fixed.",
        )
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
            description = "Pure-black OLED variant of Dark. " +
                "Available with Dark, or System while your phone " +
                "is in Dark mode.",
            checked = extraDark,
            enabled = themeMode == "dark" ||
                (themeMode == "system" && isSystemInDarkTheme()),
            onCheckedChange = onExtraDarkChange,
        )
    }
}
