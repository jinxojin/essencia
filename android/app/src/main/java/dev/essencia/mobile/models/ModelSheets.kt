package dev.essencia.mobile.models

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaModalSheet
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes

/** Modal sheets owned by the Local Models cards: the two-tier custom
 *  model removal (Remove from app / Delete from phone, 2026-12-15).
 *  The preset sheets of the former Models screen are gone — the
 *  5-card Local Models page synthesizes its custom-tier presets
 *  internally and never presents them. */
@Composable
internal fun ModelSheets(
    controller: ModelsController,
    state: ModelsUiState,
    onRequestDeleteFromPhone: (CustomModel) -> Unit,
) {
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
        // Active semantic warning (2026-12-24 audit): the embedding
        // slot is not a preset slot, so usedBy never lists it — say
        // so before the removal.
        val activeSemantic = state.activeEmbeddingRef == ref
        val activeSpeech = state.activeSpeechRef == ref
        EssenciaModalSheet(onDismiss = { controller.requestDeleteCustom(null) }) {
            Text(
                "Remove model?",
                color = EssenciaTheme.colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Text(
                "\"${custom.displayName}\"." +
                    if (usedBy.isEmpty()) {
                        ""
                    } else {
                        " It is used in ${usedBy.joinToString(", ")}. " +
                            "Those slots will be cleared."
                    } +
                    if (activeSemantic) {
                        " This file is the active semantic model. " +
                            "Search falls back to plain text after removal."
                    } else {
                        ""
                    } +
                    if (activeSpeech && usedBy.none { it.contains("(speech)") }) {
                        " This file is the active speech model. " +
                            "Voice transcription turns off until you pick another speech model."
                    } else {
                        ""
                    } +
                    " Remove from app keeps your downloaded file. " +
                    "Delete from phone also deletes that download.",
                color = EssenciaTheme.colors.textSecondary,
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
}