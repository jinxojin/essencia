package dev.essencia.mobile.models

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.essencia.mobile.R
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaModalSheet
import dev.essencia.mobile.components.EssenciaTextField
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes

/** All modal sheets owned by the Models screen. */
@Composable
internal fun ModelSheets(
    controller: ModelsController,
    state: ModelsUiState,
    onRequestDeleteFromPhone: (CustomModel) -> Unit,
) {
    val colors = EssenciaTheme.colors

    // Preset name sheet (ADR-0081): create (empty slots) or rename.
    if (state.showPresetNameSheet) {
        EssenciaModalSheet(onDismiss = { controller.dismissPresetNameSheet() }) {
            Text(
                if (state.renamingPresetId == null) "New preset" else "Rename preset",
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Text(
                if (state.renamingPresetId == null) {
                    "Next you'll choose a model for each job."
                } else {
                    "The preset's model picks stay the same."
                },
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            EssenciaTextField(
                value = state.presetNameDraft,
                onValueChange = { controller.updatePresetNameDraft(it) },
                placeholder = "Preset name",
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            state.presetNameError?.let { error ->
                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                Text(
                    error,
                    color = colors.error,
                    fontSize = EssenciaTypeSizes.small,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            EssenciaButton(
                label = if (state.renamingPresetId == null) {
                    "Create preset"
                } else {
                    "Save name"
                },
                variant = EssenciaButtonVariant.Primary,
                enabled = state.presetNameDraft.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
                onClick = { controller.savePresetName() },
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        }
    }

    // Preset configure sheet (2026-12-14): inspector-like follow-up
    // to creating a preset, and where incomplete presets route
    // their Configure button — one model per task via the picker.
    val configuringPreset = state.configuringPresetId
        ?.let { id -> state.presets.firstOrNull { it.id == id } }
    if (configuringPreset != null) {
        EssenciaModalSheet(onDismiss = { controller.dismissConfiguringPreset() }) {
            Text(
                configuringPreset.name,
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Text(
                "Choose a model for each job. A preset can be " +
                    "activated once every part is installed.",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            ModelPresetSlotRows(
                rows = controller.slotRows(configuringPreset),
                onChange = { task ->
                    controller.openPicker(configuringPreset.id, task)
                },
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            EssenciaButton(
                label = "Done",
                variant = EssenciaButtonVariant.Primary,
                modifier = Modifier.fillMaxWidth(),
                onClick = { controller.dismissConfiguringPreset() },
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        }
    }

    // Slot picker sheet (ADR-0081): installed candidates + Not set.
    val pickerPreset = state.pickerPresetId
        ?.let { id -> state.presets.firstOrNull { it.id == id } }
    val pickerTask = state.pickerTask
    if (pickerPreset != null && pickerTask != null) {
        val task = pickerTask
        val candidates = controller.pickerCandidates(pickerPreset, task)
        EssenciaModalSheet(onDismiss = { controller.dismissPicker() }) {
            Text(
                when (task) {
                    ModelTask.TEXT -> "Text model"
                    ModelTask.SPEECH -> "Speech model"
                    ModelTask.VISION -> "Vision projector"
                },
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            val pairingHint = when (task) {
                ModelTask.VISION -> "Must match the preset's text model."
                ModelTask.TEXT ->
                    if (ModelRegistry.catalogPackIdForRef(pickerPreset.visionRef) != null) {
                        "Must match the preset's vision projector."
                    } else {
                        null
                    }
                ModelTask.SPEECH -> null
            }
            if (pairingHint != null) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                Text(
                    pairingHint,
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.small,
                )
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            candidates.forEach { candidate ->
                val selected = candidate.ref == pickerPreset.refFor(task)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .clickable(enabled = candidate.enabled) {
                            controller.chooseSlot(pickerPreset.id, task, candidate.ref)
                        }
                        .semantics {
                            contentDescription = if (candidate.enabled) {
                                candidate.label
                            } else {
                                "${candidate.label}, doesn't match"
                            }
                        },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        candidate.label,
                        color = if (candidate.enabled) {
                            colors.textPrimary
                        } else {
                            colors.textMuted
                        },
                        fontSize = EssenciaTypeSizes.body,
                        fontWeight = if (selected) {
                            FontWeight.SemiBold
                        } else {
                            FontWeight.Normal
                        },
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (!candidate.enabled && !selected) {
                        Text(
                            "Doesn't match",
                            color = colors.textMuted,
                            fontSize = EssenciaTypeSizes.caption,
                            maxLines = 1,
                        )
                    }
                    if (selected) {
                        Icon(
                            painter = painterResource(
                                R.drawable.ic_check,
                            ),
                            contentDescription = null,
                            tint = colors.textPrimary,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        }
    }

    // Delete preset confirm (ADR-0081): models stay imported.
    state.pendingDeletePreset?.let { preset ->
        EssenciaModalSheet(onDismiss = { controller.requestDeletePreset(null) }) {
            Text(
                "Delete preset?",
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Text(
                "\"${preset.name}\" will be deleted. Its models stay " +
                    "imported on this phone.",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
            ) {
                EssenciaButton(
                    modifier = Modifier.weight(1f),
                    label = "Cancel",
                    variant = EssenciaButtonVariant.Secondary,
                    onClick = { controller.requestDeletePreset(null) },
                )
                EssenciaButton(
                    modifier = Modifier.weight(1f),
                    label = "Delete preset",
                    variant = EssenciaButtonVariant.Destructive,
                    onClick = { controller.confirmDeletePreset(preset) },
                )
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        }
    }

    // Remove/delete custom model (2026-12-15 two-tier).
    state.pendingDeleteCustom?.let { custom ->
        val ref = ModelRegistry.customRef(custom.fileName)
        val usedBy = state.presets.flatMap { preset ->
            ModelTask.entries.mapNotNull { task ->
                if (preset.refFor(task) == ref) {
                    "${preset.name} (${task.name.lowercase()})"
                } else {
                    null
                }
            }
        }
        EssenciaModalSheet(onDismiss = { controller.requestDeleteCustom(null) }) {
            Text(
                "Remove model?",
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Text(
                "\"${custom.displayName}\"." +
                    if (usedBy.isEmpty()) {
                        ""
                    } else {
                        " It is used in ${usedBy.joinToString(", ")} — " +
                            "those slots will be cleared."
                    } +
                    " Remove from app keeps your downloaded file. " +
                    "Delete from phone also deletes that download.",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            EssenciaButton(
                label = "Remove from app",
                modifier = Modifier.fillMaxWidth(),
                variant = EssenciaButtonVariant.Secondary,
                onClick = {
                    controller.removeCustomFromApp(
                        custom,
                        "Removed ${custom.displayName} from Essencia.",
                    )
                },
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
            EssenciaButton(
                label = "Delete from phone",
                modifier = Modifier.fillMaxWidth(),
                variant = EssenciaButtonVariant.Destructive,
                onClick = { onRequestDeleteFromPhone(custom) },
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
            EssenciaButton(
                label = "Cancel",
                modifier = Modifier.fillMaxWidth(),
                variant = EssenciaButtonVariant.Ghost,
                onClick = { controller.requestDeleteCustom(null) },
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        }
    }

    // Delete pack model file confirm (2026-12-15): same sheet shape
    // as the preset/custom deletes above.
    state.pendingDeletePackModel?.let { model ->
        EssenciaModalSheet(onDismiss = { controller.requestDeletePackModel(null) }) {
            Text(
                "Delete model?",
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Text(
                "\"${model.displayName}\" will be deleted from this " +
                    "phone. You can download it again any time.",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
            ) {
                EssenciaButton(
                    modifier = Modifier.weight(1f),
                    label = "Cancel",
                    variant = EssenciaButtonVariant.Secondary,
                    onClick = { controller.requestDeletePackModel(null) },
                )
                EssenciaButton(
                    modifier = Modifier.weight(1f),
                    label = "Delete model",
                    variant = EssenciaButtonVariant.Destructive,
                    onClick = { controller.confirmDeletePackModel(model) },
                )
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        }
    }
}
