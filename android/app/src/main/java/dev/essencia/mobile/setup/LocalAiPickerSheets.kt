package dev.essencia.mobile.setup

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.EssenciaModalSheet
import dev.essencia.mobile.components.EssenciaSectionLabel
import dev.essencia.mobile.models.CatalogModel
import dev.essencia.mobile.models.CustomModelKind
import dev.essencia.mobile.models.LiteRtPreset
import dev.essencia.mobile.models.ModelCatalog
import dev.essencia.mobile.models.ModelImport
import dev.essencia.mobile.models.ModelRegistry
import dev.essencia.mobile.models.ModelTask
import dev.essencia.mobile.models.ModelsController
import dev.essencia.mobile.models.ModelsUiState
import dev.essencia.mobile.models.formatModelSize
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes

/** One pending model-delete confirmation (2026-12-23 Bucket 2): the
 *  picker sheet dismisses first, then this renders as the single
 *  `EssenciaModalSheet` in the page — two sheets never stack. */
internal data class PendingModelDelete(
    val title: String,
    val detail: String,
    val confirmLabel: String,
    val onConfirm: () -> Unit,
)

/** One selectable custom text model in the picker sheet: file name,
 *  display name, mono meta ("CUSTOM · size · engine"), and which
 *  deletion path the row uses. */
internal data class CustomTextEntry(
    val fileName: String,
    val displayName: String,
    val meta: String,
    val isLitert: Boolean,
    val sizeBytes: Long,
)

/** Custom text models (GGUF/.bin + LiteRT imports) in picker order. */
internal fun customTextEntries(state: ModelsUiState): List<CustomTextEntry> =
    buildList {
        state.customs
            .filter { ModelImport.kindSupportsTask(it.kind, ModelTask.TEXT) }
            .forEach { custom ->
                add(
                    CustomTextEntry(
                        fileName = custom.fileName,
                        displayName = custom.displayName,
                        meta = "CUSTOM · ${formatModelSize(custom.sizeBytes)} · llama.cpp",
                        isLitert = false,
                        sizeBytes = custom.sizeBytes,
                    ),
                )
            }
        state.litertImports.forEach { entry ->
            add(
                CustomTextEntry(
                    fileName = entry.fileName,
                    displayName = entry.displayName,
                    meta = "CUSTOM · ${formatModelSize(entry.sizeBytes)} · LiteRT-LM",
                    isLitert = true,
                    sizeBytes = entry.sizeBytes,
                ),
            )
        }
    }

/** One selectable Whisper option: catalog id or custom ref, name,
 *  mono meta, installed flag, catalog model (null for imports), and
 *  the custom file name when the row is an import. */
internal data class SpeechOptionRow(
    val ref: String,
    val name: String,
    val meta: String,
    val installed: Boolean,
    val catalogModel: CatalogModel?,
    val fileName: String? = null,
)

/** All speech options (catalog Whisper models + imported .bin files). */
internal fun speechOptions(state: ModelsUiState): List<SpeechOptionRow> =
    buildList {
        ModelCatalog.PACKS
            .flatMap { it.models }
            .filter { it.task == ModelTask.SPEECH }
            .distinctBy { it.id }
            .forEach { model ->
                val (name, note) = splitWhisperName(model.displayName)
                add(
                    SpeechOptionRow(
                        ref = model.id,
                        name = name,
                        meta = buildList {
                            add(formatModelSize(model.sizeBytes))
                            note?.let(::add)
                            add(model.licenseLabel)
                        }.joinToString(" · "),
                        installed = model.id in state.installedIds,
                        catalogModel = model,
                    ),
                )
            }
        state.customs
            .filter { it.kind == CustomModelKind.WHISPER_BIN }
            .forEach { custom ->
                add(
                    SpeechOptionRow(
                        ref = ModelRegistry.customRef(custom.fileName),
                        name = custom.displayName,
                        meta = formatModelSize(custom.sizeBytes) + " · imported",
                        installed = true,
                        catalogModel = null,
                        fileName = custom.fileName,
                    ),
                )
            }
    }

/** Splits a catalog Whisper display name into the short title and an
 *  optional note: "Whisper small Q5_1, multilingual (ggml)" →
 *  ("Whisper small Q5_1", "Multilingual"). The "(ggml)" format suffix
 *  is dropped; the note renders in the meta line so neither line
 *  clips on a phone. */
private fun splitWhisperName(raw: String): Pair<String, String?> {
    val core = raw.removeSuffix(" (ggml)")
    val comma = core.indexOf(", ")
    if (comma < 0) return core to null
    val note = core.substring(comma + 2)
        .replaceFirstChar { it.uppercase() }
    return core.substring(0, comma) to note
}

/** Text model picker sheet (2026-12-23 overhaul): installed options
 *  select by tapping the row; not-installed built-ins carry one
 *  Secondary Download; the footer imports a model file. Every action
 *  dismisses first so Card 1 shows the download chrome immediately
 *  and the two-tier delete sheet never stacks on this one. */
@Composable
internal fun TextModelPickerSheet(
    controller: ModelsController,
    state: ModelsUiState,
    entries: List<CustomTextEntry>,
    onRequestDelete: (PendingModelDelete) -> Unit,
    // SAF launcher owned by the card (2026-12-23 sweep): the sheet
    // unmounts on dismiss, so the launcher must outlive it.
    onImportModel: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    val litePack = ModelCatalog.PACKS.first { it.id == "lite" }
    val liteTextModels = litePack.models.filter { it.task != ModelTask.SPEECH }
    val liteMissing = liteTextModels.filter { it.id !in state.installedIds }
    val liteInstalled = liteTextModels.all { it.id in state.installedIds }
    val busy = state.downloadingId != null ||
        state.litertDownloading ||
        state.embeddingDownloading

    EssenciaModalSheet(onDismiss = onDismiss) {
        Text(
            "Select active model",
            color = colors.textPrimary,
            fontSize = EssenciaTypeSizes.body,
            fontWeight = FontWeight.SemiBold,
        )
        val hasInstalled = liteInstalled || state.litertBuiltinInstalled ||
            entries.isNotEmpty()
        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
            if (hasInstalled) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
                EssenciaSectionLabel("INSTALLED")
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                if (liteInstalled) {
                    ModelOptionRow(
                        name = "Qwen3.5 0.8B Q6_K",
                        meta = "LITE · ${formatModelSize(litePack.totalSizeBytes)} · llama.cpp",
                        installed = true,
                        selected = state.activeTextModelKey == "pack:lite",
                        actionEnabled = !busy,
                        onSelect = {
                            controller.usePack(litePack)
                            onDismiss()
                        },
                        // Multi-GB delete confirms (2026-12-23 Bucket
                        // 2): dismiss the picker first so the confirm
                        // sheet is the only dialog on screen.
                        onDelete = {
                            onDismiss()
                            onRequestDelete(
                                PendingModelDelete(
                                    title = "Delete Qwen3.5 0.8B Q6_K?",
                                    detail = "Delete Lite " +
                                        "(${formatModelSize(litePack.totalSizeBytes)}) " +
                                        "from this device? You can download " +
                                        "it again later.",
                                    confirmLabel = "Delete",
                                    onConfirm = {
                                        controller.deletePackTierFiles("lite")
                                    },
                                ),
                            )
                        },
                        deleteDescription = "Delete Lite",
                    )
                }
                if (state.litertBuiltinInstalled) {
                    if (liteInstalled) {
                        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    }
                    ModelOptionRow(
                        name = "Gemma 4 E2B",
                        meta = "STANDARD · ${formatModelSize(LiteRtPreset.SIZE_BYTES)} · LiteRT-LM",
                        installed = true,
                        selected = state.activeTextModelKey == "litert:${LiteRtPreset.ID}",
                        actionEnabled = !busy,
                        onSelect = {
                            controller.useRecommendedTier()
                            onDismiss()
                        },
                        onDelete = {
                            onDismiss()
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
                        deleteDescription = "Delete Gemma 4 E2B",
                    )
                }
                entries.forEachIndexed { index, entry ->
                    if (index > 0 || liteInstalled || state.litertBuiltinInstalled) {
                        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    }
                    val active = if (entry.isLitert) {
                        state.activeTextModelKey == "litert:${entry.fileName}"
                    } else {
                        state.activeTextModelKey.startsWith("preset:") &&
                            state.activeTextFileName == entry.fileName
                    }
                    ModelOptionRow(
                        name = entry.displayName,
                        meta = entry.meta,
                        installed = true,
                        selected = active,
                        actionEnabled = !busy,
                        onSelect = {
                            controller.useCustomTextFile(entry.fileName)
                            onDismiss()
                        },
                        onDelete = {
                            // Close the picker first so the two-tier
                            // removal sheet never stacks on this one.
                            onDismiss()
                            if (entry.isLitert) {
                                // Imported .litertlm: confirm like the
                                // built-ins (2026-12-23 Bucket 2).
                                onRequestDelete(
                                    PendingModelDelete(
                                        title = "Remove ${entry.displayName}?",
                                        detail = "Remove ${entry.displayName} " +
                                            "(${formatModelSize(entry.sizeBytes)}) " +
                                            "from Essencia? Your original file " +
                                            "stays on this device.",
                                        confirmLabel = "Remove",
                                        onConfirm = {
                                            controller.removeLitertImport(entry.fileName)
                                        },
                                    ),
                                )
                            } else {
                                state.customs.firstOrNull { it.fileName == entry.fileName }
                                    ?.let(controller::requestDeleteCustom)
                            }
                        },
                        deleteDescription = "Delete ${entry.displayName}",
                    )
                }
            }
            if (liteMissing.isNotEmpty() || !state.litertBuiltinInstalled) {
                if (hasInstalled) {
                    Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
                }
                EssenciaSectionLabel("AVAILABLE TO DOWNLOAD")
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                if (liteMissing.isNotEmpty()) {
                    ModelOptionRow(
                        name = "Qwen3.5 0.8B Q6_K",
                        meta = "LITE · ${formatModelSize(litePack.totalSizeBytes)} · llama.cpp",
                        installed = false,
                        selected = false,
                        actionEnabled = !busy,
                        onDownload = {
                            controller.startDownloads(liteMissing, "Lite pack is ready.")
                            onDismiss()
                        },
                    )
                }
                if (!state.litertBuiltinInstalled) {
                    if (liteMissing.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    }
                    ModelOptionRow(
                        name = "Gemma 4 E2B",
                        meta = "STANDARD · ${formatModelSize(LiteRtPreset.SIZE_BYTES)} · LiteRT-LM",
                        installed = false,
                        selected = false,
                        actionEnabled = !busy,
                        onDownload = {
                            controller.downloadLitertBuiltin()
                            onDismiss()
                        },
                    )
                }
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            EssenciaDivider()
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            EssenciaButton(
                label = "Import model file",
                modifier = Modifier.fillMaxWidth(),
                variant = EssenciaButtonVariant.Ghost,
                enabled = !busy,
                onClick = {
                    onDismiss()
                    onImportModel()
                },
            )
        }
    }
}

/** Speech model picker sheet: same tap-to-select rows, Secondary
 *  Download for missing catalog models, quiet delete for imported
 *  .bin files. Downloads respect the ADR-0032 one-at-a-time rule
 *  (any other download running disables the buttons). */
@Composable
internal fun SpeechModelPickerSheet(
    controller: ModelsController,
    state: ModelsUiState,
    options: List<SpeechOptionRow>,
    onDismiss: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    val busy = state.downloadingId != null ||
        state.litertDownloading ||
        state.embeddingDownloading
    val installed = options.filter { it.installed }
    val downloadable = options.filter { !it.installed && it.catalogModel != null }

    EssenciaModalSheet(onDismiss = onDismiss) {
        Text(
            "Select speech model",
            color = colors.textPrimary,
            fontSize = EssenciaTypeSizes.body,
            fontWeight = FontWeight.SemiBold,
        )
        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
            if (installed.isNotEmpty()) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
                EssenciaSectionLabel("INSTALLED")
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                installed.forEachIndexed { index, option ->
                    if (index > 0) {
                        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    }
                    ModelOptionRow(
                        name = option.name,
                        meta = option.meta,
                        installed = true,
                        selected = state.activeSpeechRef == option.ref,
                        actionEnabled = !busy,
                        onSelect = {
                            controller.useSpeechModel(option.ref)
                            onDismiss()
                        },
                        onDelete = if (option.catalogModel == null && option.fileName != null) {
                            {
                                onDismiss()
                                state.customs.firstOrNull { it.fileName == option.fileName }
                                    ?.let(controller::requestDeleteCustom)
                            }
                        } else {
                            null
                        },
                        deleteDescription = "Delete ${option.name}",
                    )
                }
            }
            if (downloadable.isNotEmpty()) {
                if (installed.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
                }
                EssenciaSectionLabel("AVAILABLE TO DOWNLOAD")
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                downloadable.forEachIndexed { index, option ->
                    if (index > 0) {
                        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    }
                    val model = option.catalogModel ?: return@forEachIndexed
                    ModelOptionRow(
                        name = option.name,
                        meta = option.meta,
                        installed = false,
                        selected = false,
                        actionEnabled = !busy,
                        onDownload = {
                            controller.startDownload(model)
                            onDismiss()
                        },
                    )
                }
            }
        }
    }
}