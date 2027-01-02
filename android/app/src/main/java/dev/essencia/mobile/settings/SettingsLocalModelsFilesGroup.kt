package dev.essencia.mobile.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import dev.essencia.mobile.components.AdwActionRow
import dev.essencia.mobile.components.AdwButton
import dev.essencia.mobile.components.AdwExpanderRow
import dev.essencia.mobile.components.AdwPreferencesGroup
import dev.essencia.mobile.components.AdwRowContainer
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.models.LiteRtPreset
import dev.essencia.mobile.models.ModelCatalog
import dev.essencia.mobile.models.ModelImport
import dev.essencia.mobile.models.ModelTask
import dev.essencia.mobile.models.ModelsController
import dev.essencia.mobile.models.ModelsUiState
import dev.essencia.mobile.models.SpeakerModelSlot
import dev.essencia.mobile.models.formatModelSize
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes

/** Manage model files (2026-12-23 reorg, renamed from Custom import
 *  & storage): no import button — pickers own imports. The card shows
 *  total disk usage and every installed model file (built-in tiers,
 *  Whisper, semantic E5, customs, LiteRT imports) with
 *  confirmation-gated deletion. */
@Composable
internal fun ManageModelFilesGroup(
    controller: ModelsController,
    state: ModelsUiState,
    onRequestDelete: (PendingModelDelete) -> Unit,
) {
    val colors = EssenciaTheme.colors
    val litePack = ModelCatalog.PACKS.first { it.id == "lite" }
    val liteTextModels = litePack.models.filter { it.task != ModelTask.SPEECH }
    // Text+projector bytes only (2026-12-23 audit): Whisper stays in
    // the Speech card's accounting. "Installed" means the whole Lite
    // pack (2026-12-24 audit): one model installed must not read as
    // the pack being installed — [LocalModelsPickerSheets] TextModelPickerSheet
    // already uses `all` for the same pack.
    val liteInstalledModels = liteTextModels.filter { it.id in state.installedIds }
    val liteSize = liteTextModels.sumOf { it.sizeBytes }
    val liteInstalled = liteTextModels.isNotEmpty() &&
        liteInstalledModels.size == liteTextModels.size
    val litePartial = liteInstalledModels.isNotEmpty() && !liteInstalled
    val liteInstalledSize = liteInstalledModels.sumOf { it.sizeBytes }
    val installedSpeech = speechOptions(state)
        .filter { it.installed && it.catalogModel != null }
    val installedCount = (if (liteInstalled || litePartial) 1 else 0) +
        (if (state.litertBuiltinInstalled) 1 else 0) +
        installedSpeech.size +
        (if (state.embeddingBuiltinInstalled) 1 else 0) +
        (if (state.builtinSpeakerModelsInstalled) 1 else 0) +
        // Counted whenever the slot metadata exists (2026-12-31
        // cleanup): a missing file still renders an honest row.
        (if (state.customSpeakerSegmentation != null) 1 else 0) +
        (if (state.customSpeakerEmbedding != null) 1 else 0) +
        state.customs.size +
        state.litertImports.size

    AdwPreferencesGroup(title = "Model files") {
        AdwExpanderRow(
            title = "Manage model files",
            trailingValue = state.modelDirUsageLabel,
            expanded = state.showImportedFiles,
            onToggle = controller::toggleShowImportedFiles,
        ) {
            var anyRendered = false
            @Composable
            fun fileDivider() {
                if (anyRendered) EssenciaDivider()
                anyRendered = true
            }
            if (installedCount == 0) {
                AdwRowContainer {
                    Text(
                        "No model files installed yet.",
                        color = colors.textSecondary,
                        fontSize = EssenciaTypeSizes.small,
                    )
                }
            }
            if (liteInstalled || litePartial) {
                val displayedSize = if (liteInstalled) liteSize else liteInstalledSize
                fileDivider()
                AdwRowContainer {
                    ManagedModelFileRow(
                        name = if (liteInstalled) {
                            "Qwen3.5 0.8B Q6_K"
                        } else {
                            "Lite (incomplete)"
                        },
                        meta = "LITE · ${formatModelSize(displayedSize)} · llama.cpp",
                        deleteDescription = if (liteInstalled) {
                            "Delete Lite"
                        } else {
                            "Delete partial Lite files"
                        },
                        onRemove = {
                            onRequestDelete(
                                PendingModelDelete(
                                    title = if (liteInstalled) {
                                        "Delete Lite?"
                                    } else {
                                        "Delete partial Lite files?"
                                    },
                                    detail = if (liteInstalled) {
                                        "Delete Lite " +
                                            "(${formatModelSize(displayedSize)}) " +
                                            "from this device? You can download " +
                                            "it again later."
                                    } else {
                                        "Delete the incomplete Lite files " +
                                            "(${formatModelSize(displayedSize)}) " +
                                            "from this device? You can download " +
                                            "Lite again later."
                                    },
                                    confirmLabel = "Delete",
                                    onConfirm = {
                                        controller.deletePackTierFiles("lite")
                                    },
                                ),
                            )
                        },
                    )
                }
            }
            if (state.litertBuiltinInstalled) {
                fileDivider()
                AdwRowContainer {
                    ManagedModelFileRow(
                        name = "Gemma 4 E2B",
                        meta = "STANDARD · " +
                            "${formatModelSize(LiteRtPreset.SIZE_BYTES)} · LiteRT-LM",
                        deleteDescription = "Delete Gemma 4 E2B",
                        onRemove = {
                            onRequestDelete(
                                PendingModelDelete(
                                    title = "Delete Gemma 4 E2B?",
                                    detail = "Delete Gemma 4 E2B " +
                                        "(${formatModelSize(LiteRtPreset.SIZE_BYTES)}) " +
                                        "from this device? You can download " +
                                        "it again later.",
                                    confirmLabel = "Delete",
                                    onConfirm = {
                                        controller.deleteLitertBuiltin()
                                    },
                                ),
                            )
                        },
                    )
                }
            }
            installedSpeech.forEach { option ->
                val model = option.catalogModel ?: return@forEach
                fileDivider()
                AdwRowContainer {
                    ManagedModelFileRow(
                        name = option.name,
                        meta = option.meta,
                        deleteDescription = "Delete ${option.name}",
                        onRemove = {
                            onRequestDelete(
                                PendingModelDelete(
                                    title = "Delete ${option.name}?",
                                    detail = "Delete ${option.name} " +
                                        "(${formatModelSize(model.sizeBytes)}) " +
                                        "from this device? You can download " +
                                        "it again later.",
                                    confirmLabel = "Delete",
                                    onConfirm = {
                                        controller.deleteCatalogSpeechModel(model)
                                    },
                                ),
                            )
                        },
                    )
                }
            }
            if (state.embeddingBuiltinInstalled) {
                val embedding = ModelCatalog.EMBEDDING_MODEL
                fileDivider()
                AdwRowContainer {
                    ManagedModelFileRow(
                        name = "Multilingual E5 Small",
                        meta = "Q8_0 · ${formatModelSize(embedding.sizeBytes)} · " +
                            embedding.licenseLabel,
                        deleteDescription = "Delete Multilingual E5 Small",
                        onRemove = {
                            onRequestDelete(
                                PendingModelDelete(
                                    title = "Delete Multilingual E5 Small?",
                                    detail = "Delete Multilingual E5 Small " +
                                        "(${formatModelSize(embedding.sizeBytes)}) " +
                                        "from this device? Semantic search stops " +
                                        "until you download it again.",
                                    confirmLabel = "Delete",
                                    onConfirm = { controller.deleteEmbedding() },
                                ),
                            )
                        },
                    )
                }
            }
            if (state.builtinSpeakerModelsInstalled) {
                fileDivider()
                AdwRowContainer {
                    ManagedModelFileRow(
                        name = "Pyannote 3.0 + WeSpeaker",
                        meta = "SPEAKER · " +
                            "${formatModelSize(ModelCatalog.DIARIZATION_TOTAL_BYTES)} · " +
                            "ONNX · MIT / Apache-2.0",
                        deleteDescription = "Delete Pyannote 3.0 + WeSpeaker",
                        onRemove = {
                            onRequestDelete(
                                PendingModelDelete(
                                    title = "Delete Pyannote 3.0 + WeSpeaker?",
                                    detail = "Delete built-in speaker models " +
                                        "(${formatModelSize(ModelCatalog.DIARIZATION_TOTAL_BYTES)}) " +
                                        "from this device? Identify speakers turns off " +
                                        "unless custom speaker models are ready.",
                                    confirmLabel = "Delete",
                                    onConfirm = { controller.deleteDiarizationModels() },
                                ),
                            )
                        },
                    )
                }
            }
            // Missing files render too (2026-12-31 cleanup): the row
            // shows the honest "· missing" meta instead of hiding the
            // stale slot, and Remove stays confirmation-gated.
            state.customSpeakerSegmentation?.let { custom ->
                fileDivider()
                AdwRowContainer {
                    ManagedModelFileRow(
                        name = custom.originalFileName,
                        meta = "SPEAKER SEG · ONNX · " +
                            if (state.customSpeakerSegmentationPresent) {
                                formatModelSize(custom.sizeBytes)
                            } else {
                                "missing"
                            },
                        deleteDescription = "Remove ${custom.originalFileName}",
                        onRemove = {
                            onRequestDelete(
                                PendingModelDelete(
                                    title = "Remove ${custom.originalFileName}?",
                                    detail = "Remove ${custom.originalFileName} " +
                                        "(${formatModelSize(custom.sizeBytes)}) " +
                                        "from Essencia? Your original file stays " +
                                        "on this device.",
                                    confirmLabel = "Remove",
                                    onConfirm = {
                                        controller.removeSpeakerModel(
                                            SpeakerModelSlot.Segmentation,
                                        )
                                    },
                                ),
                            )
                        },
                    )
                }
            }
            state.customSpeakerEmbedding?.let { custom ->
                fileDivider()
                AdwRowContainer {
                    ManagedModelFileRow(
                        name = custom.originalFileName,
                        meta = "SPEAKER EMB · ONNX · " +
                            if (state.customSpeakerEmbeddingPresent) {
                                formatModelSize(custom.sizeBytes)
                            } else {
                                "missing"
                            },
                        deleteDescription = "Remove ${custom.originalFileName}",
                        onRemove = {
                            onRequestDelete(
                                PendingModelDelete(
                                    title = "Remove ${custom.originalFileName}?",
                                    detail = "Remove ${custom.originalFileName} " +
                                        "(${formatModelSize(custom.sizeBytes)}) " +
                                        "from Essencia? Your original file stays " +
                                        "on this device.",
                                    confirmLabel = "Remove",
                                    onConfirm = {
                                        controller.removeSpeakerModel(
                                            SpeakerModelSlot.Embedding,
                                        )
                                    },
                                ),
                            )
                        },
                    )
                }
            }
            state.customs.forEach { custom ->
                fileDivider()
                AdwRowContainer {
                    ManagedModelFileRow(
                        name = custom.displayName,
                        meta = "${ModelImport.kindLabel(custom.kind)} · " +
                            formatModelSize(custom.sizeBytes) + " · " +
                            controller.usedByLine(custom),
                        deleteDescription = "Delete ${custom.displayName}",
                        onRemove = { controller.requestDeleteCustom(custom) },
                    )
                }
            }
            state.litertImports.forEach { entry ->
                fileDivider()
                AdwRowContainer {
                    ManagedModelFileRow(
                        name = entry.displayName,
                        meta = formatModelSize(entry.sizeBytes) + " · LiteRT-LM",
                        deleteDescription = "Remove ${entry.displayName}",
                        onRemove = {
                            onRequestDelete(
                                PendingModelDelete(
                                    title = "Remove ${entry.displayName}?",
                                    detail = "Remove ${entry.displayName} " +
                                        "(${formatModelSize(entry.sizeBytes)}) " +
                                        "from Essencia? Your original file stays " +
                                        "on this device.",
                                    confirmLabel = "Remove",
                                    onConfirm = {
                                        controller.removeLitertImport(entry.fileName)
                                    },
                                ),
                            )
                        },
                    )
                }
            }
        }
    }
}