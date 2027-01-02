package dev.essencia.mobile.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import dev.essencia.mobile.components.AdwButton
import dev.essencia.mobile.components.EssenciaBanner
import dev.essencia.mobile.components.EssenciaBannerTone
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.EssenciaModalSheet
import dev.essencia.mobile.models.CatalogModel
import dev.essencia.mobile.models.CustomModelKind
import dev.essencia.mobile.models.LiteRtPreset
import dev.essencia.mobile.models.ModelCatalog
import dev.essencia.mobile.models.ModelImport
import dev.essencia.mobile.models.ModelRegistry
import dev.essencia.mobile.models.ModelTask
import dev.essencia.mobile.models.ModelsController
import dev.essencia.mobile.models.ModelsUiState
import dev.essencia.mobile.models.SpeakerModelMode
import dev.essencia.mobile.models.SpeakerModelSlot
import dev.essencia.mobile.models.formatModelSize
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes

/** One pending model-delete confirmation (2026-12-23 Bucket 2): the
 *  picker sheet dismisses first, then this renders as the single
 *  `EssenciaModalSheet` in the page — two sheets never stack. Owned
 *  by Manage model files (2026-12-23 reorg): pickers never delete. */
internal data class PendingModelDelete(
    val title: String,
    val detail: String,
    val confirmLabel: String,
    val onConfirm: () -> Unit,
)

/** One selectable custom text model in the picker sheet: file name,
 *  display name, mono meta ("CUSTOM · size · engine · Text + Vision"
 *  when a vision projector is paired, "Text only" otherwise), and
 *  whether the file is a LiteRT-LM import. */
internal data class CustomTextEntry(
    val fileName: String,
    val displayName: String,
    val meta: String,
    val isLitert: Boolean,
    val sizeBytes: Long,
)

/** Custom text models (GGUF/.bin + LiteRT imports) in picker order.
 *  A GGUF whose preset carries a vision ref reads "Text + Vision"
 *  with the combined file size (2026-12-23 pairing handout). */
internal fun customTextEntries(state: ModelsUiState): List<CustomTextEntry> =
    buildList {
        state.customs
            .filter { ModelImport.kindSupportsTask(it.kind, ModelTask.TEXT) }
            .forEach { custom ->
                val ref = ModelRegistry.customRef(custom.fileName)
                val visionRef = state.presets.firstOrNull { it.textRef == ref }?.visionRef
                val paired = visionRef != null
                val totalBytes = if (paired) {
                    custom.sizeBytes + optionSizeBytes(visionRef, state)
                } else {
                    custom.sizeBytes
                }
                val pairing = if (paired) "Text + Vision" else "Text only"
                add(
                    CustomTextEntry(
                        fileName = custom.fileName,
                        displayName = custom.displayName,
                        meta = "CUSTOM · ${formatModelSize(totalBytes)} · " +
                            "llama.cpp · $pairing",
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

/** Size of a vision ref for the paired meta line: a custom file
 *  carries its registered size, a catalog id its pinned size. Shared
 *  with the collapsed selector box so both sizes agree. */
internal fun optionSizeBytes(ref: String?, state: ModelsUiState): Long {
    if (ref == null) return 0L
    if (ref.startsWith("custom:")) {
        val fileName = ref.removePrefix("custom:")
        return state.customs.firstOrNull { it.fileName == fileName }?.sizeBytes ?: 0L
    }
    return ModelCatalog.modelById(ref)?.sizeBytes ?: 0L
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

/** One selectable semantic (embedding) option: catalog id or custom
 *  ref, name, mono meta, installed flag, catalog model (null for
 *  custom imports). */
internal data class SemanticOptionRow(
    val ref: String,
    val name: String,
    val meta: String,
    val installed: Boolean,
    val catalogModel: CatalogModel?,
)

/** All semantic options: the built-in E5 model plus every imported
 *  semantic GGUF (2026-12-23 semantic picker handout). */
internal fun semanticOptions(state: ModelsUiState): List<SemanticOptionRow> =
    buildList {
        val embedding = ModelCatalog.EMBEDDING_MODEL
        add(
            SemanticOptionRow(
                ref = embedding.id,
                name = "Multilingual E5 Small",
                meta = "Q8_0 · ${formatModelSize(embedding.sizeBytes)} · " +
                    embedding.licenseLabel,
                installed = state.embeddingBuiltinInstalled,
                catalogModel = embedding,
            ),
        )
        state.customs
            .filter { it.kind == CustomModelKind.GGUF_EMBEDDING }
            .forEach { custom ->
                add(
                    SemanticOptionRow(
                        ref = ModelRegistry.customRef(custom.fileName),
                        name = custom.displayName,
                        meta = "CUSTOM · ${formatModelSize(custom.sizeBytes)} · llama.cpp",
                        installed = true,
                        catalogModel = null,
                    ),
                )
            }
    }

/** Shared picker footer: divider + full-width Ghost "Import model
 *  file" (dismiss first, then the hoisted SAF launcher runs). */
@Composable
private fun PickerImportFooter(
    enabled: Boolean,
    onImportModel: () -> Unit,
    onDismiss: () -> Unit,
) {
    Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
    EssenciaDivider()
    Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
    AdwButton(
        label = "Import model file",
        modifier = Modifier.fillMaxWidth(),
        variant = EssenciaButtonVariant.Ghost,
        enabled = enabled,
        onClick = {
            onDismiss()
            onImportModel()
        },
    )
}

/** Text/vision model picker sheet (2026-12-23 reorg): pure selection
 *  rows — zero delete icons, zero Download buttons, zero checkmarks.
 *  A missing built-in tier selects and downloads on one tap. The
 *  footer imports a model file through the card-hoisted launcher. */
@Composable
internal fun TextModelPickerSheet(
    controller: ModelsController,
    state: ModelsUiState,
    entries: List<CustomTextEntry>,
    onImportModel: () -> Unit,
    onConfigureEndpoint: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    val litePack = ModelCatalog.PACKS.first { it.id == "lite" }
    val liteTextModels = litePack.models.filter { it.task != ModelTask.SPEECH }
    // Text+projector bytes only (2026-12-23 audit): the pack total
    // double-counts Whisper's 60 MB.
    val liteSize = liteTextModels.sumOf { it.sizeBytes }
    val liteMissing = liteTextModels.filter { it.id !in state.installedIds }
    val liteInstalled = liteTextModels.all { it.id in state.installedIds }
    val busy = state.downloadingId != null ||
        state.litertDownloading ||
        state.embeddingDownloading ||
        state.diarizationDownloading
    // Lite reads as active through the pack key OR any preset whose
    // text ref belongs to the Lite pack (2026-12-23 audit: the Speech
    // preset copies the Lite text slot).
    val liteActive = state.activeTextModelKey == "pack:lite" ||
        state.presets.firstOrNull { "preset:${it.id}" == state.activeTextModelKey }
            ?.textRef?.let { ModelCatalog.packIdForModel(it) == "lite" } == true

    EssenciaModalSheet(onDismiss = onDismiss) {
        Text(
            "Select text/vision model",
            color = colors.textPrimary,
            fontSize = EssenciaTypeSizes.body,
            fontWeight = FontWeight.SemiBold,
        )
        val hasInstalled = liteInstalled || state.litertBuiltinInstalled ||
            entries.isNotEmpty()
        val hasAvailable = liteMissing.isNotEmpty() || !state.litertBuiltinInstalled
        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
            if (hasInstalled) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
                Text(
                    text = "Installed",
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.small,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = EssenciaSpacing.xs),
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                if (liteInstalled) {
                    ModelOptionRow(
                        name = "Qwen3.5 0.8B Q6_K",
                        meta = "LITE · ${formatModelSize(liteSize)} · llama.cpp",
                        selected = liteActive,
                        enabled = !busy,
                        onClick = {
                            controller.usePack(litePack)
                            onDismiss()
                        },
                    )
                }
                if (state.litertBuiltinInstalled) {
                    if (liteInstalled) {
                        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    }
                    ModelOptionRow(
                        name = "Gemma 4 E2B",
                        meta = "STANDARD · ${formatModelSize(LiteRtPreset.SIZE_BYTES)} · LiteRT-LM",
                        selected = state.activeTextModelKey == "litert:${LiteRtPreset.ID}",
                        enabled = !busy,
                        onClick = {
                            controller.useRecommendedTier()
                            onDismiss()
                        },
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
                        selected = active,
                        enabled = !busy,
                        onClick = {
                            controller.useCustomTextFile(entry.fileName)
                            onDismiss()
                        },
                    )
                }
            }
            if (hasAvailable) {
                if (hasInstalled) {
                    Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
                }
                Text(
                    text = "Available to download",
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.small,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = EssenciaSpacing.xs),
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                if (liteMissing.isNotEmpty()) {
                    ModelOptionRow(
                        name = "Qwen3.5 0.8B Q6_K",
                        meta = "LITE · ${formatModelSize(liteSize)} · llama.cpp",
                        selected = false,
                        enabled = !busy,
                        onClick = {
                            controller.selectAndDownloadLiteText()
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
                        selected = false,
                        enabled = !busy,
                        onClick = {
                            controller.useRecommendedTier()
                            controller.downloadLitertBuiltin()
                            onDismiss()
                        },
                    )
                }
            }
            if (state.customEndpoint.isConfigured) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
                Text(
                    text = "Custom endpoint",
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.small,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = EssenciaSpacing.xs),
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                val mode = if (state.customEndpoint.supportsVision) "Text + Vision" else "Text only"
                ModelOptionRow(
                    name = state.customEndpoint.modelId,
                    meta = "ENDPOINT · ${state.customEndpoint.hostLabel()} · $mode",
                    selected = state.activeTextModelKey == "endpoint",
                    enabled = !busy,
                    onClick = {
                        controller.useCustomEndpoint(state.customEndpoint)
                        onDismiss()
                    },
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                AdwButton(
                    label = "Edit custom endpoint",
                    modifier = Modifier.fillMaxWidth(),
                    variant = EssenciaButtonVariant.Ghost,
                    enabled = !busy,
                    onClick = {
                        onDismiss()
                        onConfigureEndpoint()
                    },
                )
            }
            PickerImportFooter(
                enabled = !busy,
                onImportModel = onImportModel,
                onDismiss = onDismiss,
            )
            if (!state.customEndpoint.isConfigured) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                AdwButton(
                    label = "Configure custom endpoint",
                    modifier = Modifier.fillMaxWidth(),
                    variant = EssenciaButtonVariant.Ghost,
                    enabled = !busy,
                    onClick = {
                        onDismiss()
                        onConfigureEndpoint()
                    },
                )
            }
        }
    }
}

/** Speech model picker sheet (2026-12-23 reorg): pure selection —
 *  installed rows select on tap, missing catalog models select and
 *  download on one tap, the footer imports a .bin file. Downloads
 *  respect the ADR-0032 one-at-a-time rule (busy disables rows). */
@Composable
internal fun SpeechModelPickerSheet(
    controller: ModelsController,
    state: ModelsUiState,
    options: List<SpeechOptionRow>,
    onImportModel: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    val busy = state.downloadingId != null ||
        state.litertDownloading ||
        state.embeddingDownloading ||
        state.diarizationDownloading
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
                Text(
                    text = "Installed",
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.small,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = EssenciaSpacing.xs),
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                installed.forEachIndexed { index, option ->
                    if (index > 0) {
                        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    }
                    ModelOptionRow(
                        name = option.name,
                        meta = option.meta,
                        selected = state.activeSpeechRef == option.ref,
                        enabled = !busy,
                        onClick = {
                            controller.useSpeechModel(option.ref)
                            onDismiss()
                        },
                    )
                }
            }
            if (downloadable.isNotEmpty()) {
                if (installed.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
                }
                Text(
                    text = "Available to download",
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.small,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = EssenciaSpacing.xs),
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                downloadable.forEachIndexed { index, option ->
                    if (index > 0) {
                        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    }
                    val model = option.catalogModel ?: return@forEachIndexed
                    ModelOptionRow(
                        name = option.name,
                        meta = option.meta,
                        selected = false,
                        enabled = !busy,
                        onClick = {
                            controller.useSpeechModel(option.ref)
                            controller.startDownload(model)
                            onDismiss()
                        },
                    )
                }
            }
            PickerImportFooter(
                enabled = !busy,
                onImportModel = onImportModel,
                onDismiss = onDismiss,
            )
        }
    }
}

/** Semantic (embedding) model picker sheet (2026-12-23, new): pure
 *  selection — installed rows select on tap, the missing built-in
 *  E5 selects and downloads on one tap, the footer imports a
 *  semantic GGUF. */
@Composable
internal fun SemanticModelPickerSheet(
    controller: ModelsController,
    state: ModelsUiState,
    options: List<SemanticOptionRow>,
    onImportModel: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    val busy = state.downloadingId != null ||
        state.litertDownloading ||
        state.embeddingDownloading ||
        state.diarizationDownloading
    val installed = options.filter { it.installed }
    val downloadable = options.filter { !it.installed && it.catalogModel != null }

    EssenciaModalSheet(onDismiss = onDismiss) {
        Text(
            "Select semantic model",
            color = colors.textPrimary,
            fontSize = EssenciaTypeSizes.body,
            fontWeight = FontWeight.SemiBold,
        )
        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
            if (installed.isNotEmpty()) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
                Text(
                    text = "Installed",
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.small,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = EssenciaSpacing.xs),
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                installed.forEachIndexed { index, option ->
                    if (index > 0) {
                        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    }
                    ModelOptionRow(
                        name = option.name,
                        meta = option.meta,
                        selected = state.activeEmbeddingRef == option.ref,
                        enabled = !busy,
                        onClick = {
                            controller.useEmbeddingModel(option.ref)
                            onDismiss()
                        },
                    )
                }
            }
            if (downloadable.isNotEmpty()) {
                if (installed.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
                }
                Text(
                    text = "Available to download",
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.small,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = EssenciaSpacing.xs),
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                downloadable.forEachIndexed { index, option ->
                    if (index > 0) {
                        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    }
                    ModelOptionRow(
                        name = option.name,
                        meta = option.meta,
                        selected = false,
                        enabled = !busy,
                        onClick = {
                            controller.selectAndDownloadEmbeddingBuiltin()
                            onDismiss()
                        },
                    )
                }
            }
            PickerImportFooter(
                enabled = !busy,
                onImportModel = onImportModel,
                onDismiss = onDismiss,
            )
        }
    }
}

/** One resolved custom speaker setup shared by the collapsed selector
 *  box and the picker sheet (Handout 1 Part 1): [title] names the
 *  pairing ("Custom ONNX", "Custom embedding", …), [meta] is the mono
 *  line, [ready] says whether both slots resolve today. */
internal data class SpeakerCustomSummary(
    val title: String,
    val meta: String,
    val ready: Boolean,
)

/** Resolve the custom speaker slots into one honest summary line:
 *  null when no slot metadata exists at all, otherwise the built-in
 *  fallback pairing, the missing file, or the slot still to import.
 *  Pure snapshot derivation — never disk IO. */
internal fun speakerCustomSummary(state: ModelsUiState): SpeakerCustomSummary? {
    val seg = state.customSpeakerSegmentation
    val emb = state.customSpeakerEmbedding
    if (seg == null && emb == null) return null
    val segOk = seg != null && state.customSpeakerSegmentationPresent
    val embOk = emb != null && state.customSpeakerEmbeddingPresent
    val builtin = state.builtinSpeakerModelsInstalled
    return when {
        segOk && embOk -> SpeakerCustomSummary(
            "Custom ONNX",
            "CUSTOM · ${formatModelSize(seg!!.sizeBytes + emb!!.sizeBytes)} · seg + emb",
            true,
        )
        embOk && seg == null && builtin -> SpeakerCustomSummary(
            "Custom embedding",
            "${emb!!.originalFileName} · built-in segmentation",
            true,
        )
        segOk && emb == null && builtin -> SpeakerCustomSummary(
            "Custom segmentation",
            "${seg!!.originalFileName} · built-in embedding",
            true,
        )
        seg != null && !segOk -> SpeakerCustomSummary(
            "Custom ONNX (incomplete)",
            "${seg.originalFileName} · file missing",
            false,
        )
        emb != null && !embOk -> SpeakerCustomSummary(
            "Custom ONNX (incomplete)",
            "${emb.originalFileName} · file missing",
            false,
        )
        seg == null -> SpeakerCustomSummary(
            "Custom ONNX (incomplete)",
            "Import segmentation .onnx or install built-in",
            false,
        )
        else -> SpeakerCustomSummary(
            "Custom ONNX (incomplete)",
            "Import embedding .onnx or install built-in",
            false,
        )
    }
}

/** Speaker model picker sheet (Pass 1.7; 2026-12-31 cleanup; Handout 1
 *  Part 1): pure selection rows — Installed (built-in pair + any custom
 *  summary), Available to download, then the Ghost import footer with
 *  the 256-dim embedding caption. Deletion lives in Manage model files
 *  (pickers never delete). Surfaces [ModelsUiState.diarizationError]
 *  honestly inside the sheet. */
@Composable
internal fun SpeakerModelPickerSheet(
    controller: ModelsController,
    state: ModelsUiState,
    onImportSpeaker: (SpeakerModelSlot) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    val busy = state.downloadingId != null ||
        state.litertDownloading ||
        state.embeddingDownloading ||
        state.diarizationDownloading
    val customSummary = speakerCustomSummary(state)
    val builtinMeta = "BUILT-IN · " +
        "${formatModelSize(ModelCatalog.DIARIZATION_TOTAL_BYTES)} · ONNX"

    EssenciaModalSheet(onDismiss = onDismiss) {
        Text(
            "Select speaker model",
            color = colors.textPrimary,
            fontSize = EssenciaTypeSizes.body,
            fontWeight = FontWeight.SemiBold,
        )
        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
            if (state.builtinSpeakerModelsInstalled || customSummary != null) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
                Text(
                    text = "Installed",
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.small,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = EssenciaSpacing.xs),
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                if (state.builtinSpeakerModelsInstalled) {
                    ModelOptionRow(
                        name = "Pyannote 3.0 + WeSpeaker",
                        meta = builtinMeta,
                        selected = state.speakerModelMode == SpeakerModelMode.BuiltIn,
                        enabled = !busy,
                        onClick = {
                            controller.useSpeakerModelMode(SpeakerModelMode.BuiltIn)
                            onDismiss()
                        },
                    )
                }
                if (customSummary != null) {
                    if (state.builtinSpeakerModelsInstalled) {
                        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    }
                    ModelOptionRow(
                        name = customSummary.title,
                        meta = customSummary.meta,
                        selected = state.speakerModelMode == SpeakerModelMode.Custom,
                        enabled = !busy,
                        onClick = {
                            controller.useSpeakerModelMode(SpeakerModelMode.Custom)
                            onDismiss()
                        },
                    )
                }
            }
            if (!state.builtinSpeakerModelsInstalled) {
                if (customSummary != null) {
                    Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
                }
                Text(
                    text = "Available to download",
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.small,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = EssenciaSpacing.xs),
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                ModelOptionRow(
                    name = "Pyannote 3.0 + WeSpeaker",
                    meta = builtinMeta,
                    selected = false,
                    enabled = !busy,
                    onClick = {
                        controller.useSpeakerModelMode(SpeakerModelMode.BuiltIn)
                        controller.downloadDiarizationModels()
                        onDismiss()
                    },
                )
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            EssenciaDivider()
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            AdwButton(
                label = "Import segmentation model (.onnx)",
                modifier = Modifier.fillMaxWidth(),
                variant = EssenciaButtonVariant.Ghost,
                enabled = !busy,
                onClick = {
                    onDismiss()
                    onImportSpeaker(SpeakerModelSlot.Segmentation)
                },
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            AdwButton(
                label = "Import embedding model (.onnx)",
                modifier = Modifier.fillMaxWidth(),
                variant = EssenciaButtonVariant.Ghost,
                enabled = !busy,
                onClick = {
                    onDismiss()
                    onImportSpeaker(SpeakerModelSlot.Embedding)
                },
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Text(
                text = "Embedding models must be 256-dim float32 ONNX (WeSpeaker / ERes2Net).",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.caption,
            )
            state.diarizationError?.let { error ->
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                EssenciaBanner(
                    message = error,
                    tone = EssenciaBannerTone.Error,
                    copyText = error,
                    onDismiss = controller::clearDiarizationError,
                )
            }
        }
    }
}
