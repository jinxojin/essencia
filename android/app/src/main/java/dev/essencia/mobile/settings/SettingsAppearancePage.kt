package dev.essencia.mobile.settings

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.essencia.mobile.components.AdwPreferencesGroup
import dev.essencia.mobile.components.AdwRowContainer
import dev.essencia.mobile.components.AdwSegmentedRow
import dev.essencia.mobile.components.AdwSwitchRow
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.EssenciaHaptic
import dev.essencia.mobile.components.essenciaPressScale
import dev.essencia.mobile.components.rememberEssenciaHaptics
import dev.essencia.mobile.theme.EssenciaIconPack
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import dev.essencia.mobile.theme.ThemeMode

@Composable
internal fun SettingsAppearancePage(
    themeMode: ThemeMode,
    onThemeModeChange: (ThemeMode) -> Unit,
    extraDark: Boolean,
    onExtraDarkChange: (Boolean) -> Unit,
    iconPack: EssenciaIconPack,
    onIconPackChange: (EssenciaIconPack) -> Unit,
    appIcon: AppIcon,
    onAppIconChange: (AppIcon) -> Unit,
) {
    val colors = EssenciaTheme.colors
    val haptics = rememberEssenciaHaptics()
    val themeModes = ThemeMode.entries
    val themeLabels = themeModes.map { it.label }
    val selectedThemeIndex = themeModes.indexOf(themeMode).coerceAtLeast(0)
    val iconPacks = EssenciaIconPack.entries
    val selectedPackIndex = iconPacks.indexOf(iconPack).coerceAtLeast(0)
    val tileShape = RoundedCornerShape(10.dp)

    Column {
        AdwPreferencesGroup(title = "Theme") {
            AdwSegmentedRow(
                title = "Style",
                options = themeLabels,
                selectedIndex = selectedThemeIndex,
                onSelect = { onThemeModeChange(themeModes[it]) },
            )
            EssenciaDivider()
            AdwSwitchRow(
                title = "Extra dark",
                subtitle = "Pure black on OLED.",
                checked = extraDark,
                enabled = themeMode == ThemeMode.Dark ||
                    (themeMode == ThemeMode.System && isSystemInDarkTheme()),
                onCheckedChange = onExtraDarkChange,
            )
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.mlg))
        AdwPreferencesGroup(title = "Icons") {
            AdwSegmentedRow(
                title = "Icon style",
                options = iconPacks.map { it.label },
                selectedIndex = selectedPackIndex,
                onSelect = { onIconPackChange(iconPacks[it]) },
            )
            EssenciaDivider()
            AdwRowContainer {
                Text(
                    text = "App icon",
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.body,
                    fontWeight = FontWeight.Medium,
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                ) {
                    AppIcon.entries.forEach { icon ->
                        val selected = icon == appIcon
                        val tileInteraction = remember { MutableInteractionSource() }
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .essenciaPressScale(tileInteraction, pressedScale = 0.96f)
                                .clip(tileShape)
                                .background(
                                    if (selected) colors.surfaceRaised else Color.Transparent,
                                )
                                .border(
                                    width = if (selected) 1.5.dp else 1.dp,
                                    color = if (selected) {
                                        colors.textPrimary
                                    } else {
                                        colors.dividerSubtle
                                    },
                                    shape = tileShape,
                                )
                                .clickable(
                                    interactionSource = tileInteraction,
                                    onClick = {
                                        haptics.perform(EssenciaHaptic.Tick)
                                        onAppIconChange(icon)
                                    },
                                )
                                .semantics {
                                    contentDescription = if (selected) {
                                        "${icon.label}, selected"
                                    } else {
                                        icon.label
                                    }
                                }
                                .padding(
                                    vertical = EssenciaSpacing.md,
                                    horizontal = EssenciaSpacing.xs,
                                ),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(56.dp)
                                    .clip(CircleShape),
                            ) {
                                Image(
                                    painter = painterResource(icon.backgroundRes),
                                    contentDescription = null,
                                    modifier = Modifier.fillMaxSize(),
                                )
                                Image(
                                    painter = painterResource(icon.foregroundRes),
                                    contentDescription = null,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .graphicsLayer {
                                            scaleX = 1.5f
                                            scaleY = 1.5f
                                        },
                                )
                            }
                            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                            Text(
                                text = icon.label,
                                color = if (selected) {
                                    colors.textPrimary
                                } else {
                                    colors.textSecondary
                                },
                                fontSize = EssenciaTypeSizes.small,
                                fontWeight = if (selected) {
                                    FontWeight.Medium
                                } else {
                                    FontWeight.Normal
                                },
                                maxLines = 1,
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                Text(
                    "Launcher icon may take a moment to update.",
                    color = colors.textMuted,
                    fontSize = EssenciaTypeSizes.caption,
                )
            }
        }
    }
}