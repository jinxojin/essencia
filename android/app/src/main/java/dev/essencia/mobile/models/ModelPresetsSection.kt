package dev.essencia.mobile.models

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.essencia.mobile.R
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.EssenciaSectionLabel
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes

/**
 * Named presets (ADR-0081): a preset is one chosen model per task.
 * Slots start empty; the picker lists installed files.
 */
@Composable
internal fun ModelPresetsSection(
    controller: ModelsController,
    state: ModelsUiState,
) {
    val colors = EssenciaTheme.colors
    EssenciaSectionLabel("MODEL PRESETS")
    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
    state.presets.forEachIndexed { presetIndex, preset ->
        if (presetIndex > 0) {
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        }
        EssenciaCard(padding = EssenciaSpacing.md) {
            val presetExpanded = preset.id in state.expandedPresets
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    preset.name,
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.body,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    formatModelSize(controller.presetSizeBytes(preset)),
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.caption,
                    fontFamily = FontFamily.Monospace,
                    style = TextStyle(fontFeatureSettings = "tnum"),
                    maxLines = 1,
                )
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .semantics {
                            role = Role.Button
                            contentDescription = if (presetExpanded) {
                                "Hide models in ${preset.name} preset"
                            } else {
                                "Show models in ${preset.name} preset"
                            }
                        }
                        .clickable { controller.toggleExpandedPreset(preset.id) },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(
                            R.drawable.ic_chevron_down,
                        ),
                        contentDescription = null,
                        tint = colors.textMuted,
                        modifier = Modifier
                            .size(24.dp)
                            .graphicsLayer {
                                rotationZ = if (presetExpanded) 180f else 0f
                            },
                    )
                }
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            if (controller.isPresetActive(preset.id)) {
                EssenciaButton(
                    label = "Active preset",
                    modifier = Modifier.fillMaxWidth(),
                    variant = EssenciaButtonVariant.Secondary,
                    enabled = false,
                    onClick = {},
                )
            } else if (controller.isPresetIncomplete(preset)) {
                // Incomplete presets cannot activate (2026-12-14):
                // unset or missing parts route to configuration.
                EssenciaButton(
                    label = "Configure this preset",
                    modifier = Modifier.fillMaxWidth(),
                    variant = EssenciaButtonVariant.Secondary,
                    onClick = { controller.openConfiguringPreset(preset.id) },
                )
            } else {
                EssenciaButton(
                    label = "Use this preset",
                    modifier = Modifier.fillMaxWidth(),
                    variant = EssenciaButtonVariant.Primary,
                    onClick = { controller.activatePreset(preset.id) },
                )
            }
            if (presetExpanded) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                EssenciaDivider()
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                ModelPresetSlotRows(
                    rows = controller.slotRows(preset),
                    onChange = { task -> controller.openPicker(preset.id, task) },
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                EssenciaDivider()
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
                ) {
                    EssenciaButton(
                        modifier = Modifier.weight(1f),
                        label = "Rename",
                        variant = EssenciaButtonVariant.Ghost,
                        onClick = { controller.openRenamePresetSheet(preset) },
                    )
                    EssenciaButton(
                        modifier = Modifier.weight(1f),
                        label = "Delete",
                        variant = EssenciaButtonVariant.Destructive,
                        onClick = { controller.requestDeletePreset(preset) },
                    )
                }
            }
        }
    }
}

/**
 * Shared task-slot list for the expanded preset card and the
 * configuring-preset modal sheet — one rendering of the task order.
 */
@Composable
internal fun ModelPresetSlotRows(
    rows: List<ModelSlotRow>,
    onChange: (ModelTask) -> Unit,
) {
    val colors = EssenciaTheme.colors
    rows.forEachIndexed { index, row ->
        if (index > 0) {
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
        }
        EssenciaSectionLabel(row.task.name)
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    row.label,
                    color = if (row.missing) {
                        colors.textMuted
                    } else {
                        colors.textPrimary
                    },
                    fontSize = EssenciaTypeSizes.body,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (row.hint != null) {
                    Text(
                        row.hint,
                        color = colors.textSecondary,
                        fontSize = EssenciaTypeSizes.caption,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            EssenciaButton(
                label = "Change",
                variant = EssenciaButtonVariant.Ghost,
                onClick = { onChange(row.task) },
            )
        }
    }
}
