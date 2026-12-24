package dev.essencia.mobile.setup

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
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.EssenciaHaptic
import dev.essencia.mobile.components.EssenciaPill
import dev.essencia.mobile.components.EssenciaPillRow
import dev.essencia.mobile.components.essenciaPressScale
import dev.essencia.mobile.components.rememberEssenciaHaptics
import dev.essencia.mobile.theme.EssenciaIconPack
import dev.essencia.mobile.theme.EssenciaRadius
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes

@Composable
internal fun SettingsAppearancePage(
    themeMode: String,
    onThemeModeChange: (String) -> Unit,
    extraDark: Boolean,
    onExtraDarkChange: (Boolean) -> Unit,
    iconPack: EssenciaIconPack,
    onIconPackChange: (EssenciaIconPack) -> Unit,
    appIcon: AppIcon,
    onAppIconChange: (AppIcon) -> Unit,
) {
    val colors = EssenciaTheme.colors
    val haptics = rememberEssenciaHaptics()
    Column {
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
                description = "Pure black on OLED.",
                checked = extraDark,
                enabled = themeMode == "dark" ||
                    (themeMode == "system" && isSystemInDarkTheme()),
                onCheckedChange = onExtraDarkChange,
            )
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        // Icon style picker (2026-12-24 icon handout): Classic vs the
        // generated 11x11 Dot Matrix pack. Same pills as the Theme
        // card — the choice carries itself, no description line.
        EssenciaCard(padding = EssenciaSpacing.md) {
            SettingsCardTitle("Icon style")
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            EssenciaPillRow {
                EssenciaIconPack.entries.forEach { pack ->
                    EssenciaPill(
                        label = pack.label,
                        selected = pack == iconPack,
                        modifier = Modifier.weight(1f),
                        onClick = { onIconPackChange(pack) },
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        // Launcher icon picker (2026-12-24 handout): three adaptive
        // icons behind activity-alias toggles. Live previews layer the
        // background + foreground drawables in a 56dp circle; the
        // foreground scales 1.5x so the 66dp safe zone fills the
        // circle the way a launcher mask does.
        EssenciaCard(padding = EssenciaSpacing.md) {
            SettingsCardTitle("App icon")
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
            ) {
                AppIcon.entries.forEach { icon ->
                    val selected = icon == appIcon
                    // One interaction source per tile drives the shared
                    // press compression (2026-12-24 interactions handout);
                    // the tap fires a light Tick detent.
                    val tileInteraction = remember { MutableInteractionSource() }
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .essenciaPressScale(tileInteraction, pressedScale = 0.96f)
                            .clip(RoundedCornerShape(EssenciaRadius.medium))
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
                                shape = RoundedCornerShape(EssenciaRadius.medium),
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