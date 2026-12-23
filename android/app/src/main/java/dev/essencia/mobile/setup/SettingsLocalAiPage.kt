package dev.essencia.mobile.setup

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import dev.essencia.mobile.components.AppToasts
import dev.essencia.mobile.components.EssenciaBanner
import dev.essencia.mobile.components.EssenciaBannerTone
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaChevronToggle
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.home.LiteRtProbeResult
import dev.essencia.mobile.home.formatLiteRtEngineCheck
import dev.essencia.mobile.models.CatalogModel
import dev.essencia.mobile.models.CustomModelKind
import dev.essencia.mobile.models.EngineConfigStore
import dev.essencia.mobile.models.LiteRtImport
import dev.essencia.mobile.models.LiteRtPreset
import dev.essencia.mobile.models.ModelCatalog
import dev.essencia.mobile.models.ModelImport
import dev.essencia.mobile.models.ModelRegistry
import dev.essencia.mobile.models.ModelSheets
import dev.essencia.mobile.models.ModelTask
import dev.essencia.mobile.models.ModelsController
import dev.essencia.mobile.models.ModelsUiState
import dev.essencia.mobile.models.formatModelSize
import dev.essencia.mobile.models.rememberModelImportLauncher
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes

/**
 * Settings > Local Models (renamed from "Local AI", internal names
 * unchanged): exactly five top-level cards — Active model (Lite /
 * Recommended / Custom tier picker), Speech recognition (Whisper),
 * Semantic search (opt-in embedding model, ADR-0109 phase 3),
 * Engine check & diagnostics (Run check + expandable Details holding
 * the processing switches and the advanced engine configuration), and
 * Custom import & storage (unified .gguf/.litertlm/.bin import, disk
 * usage, safe unused-file cleanup). The manual engine switcher is
 * gone: the engine is derived deterministically from the selected
 * model file ([dev.essencia.mobile.models.engineForModelFile]) and
 * persisted through EngineConfigStore, which the untouched
 * CaptureProcessor keeps reading.
 */
@Composable
internal fun SettingsLocalAiPage(
    // Scaffold-hoisted Local Models controller (ADR-0108 phase 2):
    // created once at the scaffold so in-flight downloads survive
    // page/tab/onboarding swaps; this page only renders it.
    controller: ModelsController,
    autoProcess: Boolean,
    onAutoProcessChange: (Boolean) -> Unit,
    gesturePrewarm: Boolean,
    onGesturePrewarmChange: (Boolean) -> Unit,
    engineAlwaysOn: Boolean,
    onEngineAlwaysOnChange: (Boolean) -> Unit,
    onWarmEngine: () -> Unit,
    transport: uniffi.essencia_mobile.TransportHandle?,
    // Experimental engine (2026-12-19): scaffold-owned LiteRT-LM
    // probe + one-tap switch back to Stable (the live capture
    // fallback notice renders scaffold-wide, never duplicated here).
    onProbeLiteRtEngine: ((LiteRtProbeResult) -> Unit) -> Unit = {},
    onLiteRtFallbackToStable: () -> Unit = {},
) {
    val state by controller.state.collectAsState()

    LaunchedEffect(controller) {
        controller.refreshInstalledModels()
    }
    // Floating global toast (2026-12-15): every controller message
    // (downloads, imports, cleanup, bench) reports above the dock.
    LaunchedEffect(state.message) {
        val msg = state.message
        if (msg != null) {
            AppToasts.show(msg) { controller.clearMessage() }
        } else {
            AppToasts.hide("Running engine check…")
        }
    }

    // Two-tier custom removal consent (2026-12-15): "Delete from
    // phone" may need the system MediaStore consent dialog.
    val deleteConsentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
        controller.onDeleteConsentResult(result.resultCode == Activity.RESULT_OK)
    }

    Column {
        ActiveModelCard(controller = controller, state = state)
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        SpeechRecognitionCard(controller = controller, state = state)
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        SemanticSearchCard(controller = controller, state = state)
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        EngineCheckCard(
            controller = controller,
            state = state,
            transport = transport,
            autoProcess = autoProcess,
            onAutoProcessChange = onAutoProcessChange,
            gesturePrewarm = gesturePrewarm,
            onGesturePrewarmChange = onGesturePrewarmChange,
            engineAlwaysOn = engineAlwaysOn,
            onEngineAlwaysOnChange = onEngineAlwaysOnChange,
            onWarmEngine = onWarmEngine,
            onProbeLiteRtEngine = onProbeLiteRtEngine,
            onLiteRtFallbackToStable = onLiteRtFallbackToStable,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        CustomImportCard(controller = controller, state = state)
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        Text(
            "Essencia downloads models only when you request them. " +
                "Text, speech, and vision run on this device.",
            color = EssenciaTheme.colors.textSecondary,
            fontSize = EssenciaTypeSizes.small,
        )
    }

    ModelSheets(
        controller = controller,
        state = state,
        onRequestDeleteFromPhone = { custom ->
            controller.requestDeleteFromPhone(custom) { sender ->
                deleteConsentLauncher.launch(
                    IntentSenderRequest.Builder(sender).build(),
                )
            }
        },
    )
}

// ---------------------------------------------------------------------
// Card 1 — Active model (tier picker)
// ---------------------------------------------------------------------

@Composable
private fun ActiveModelCard(
    controller: ModelsController,
    state: ModelsUiState,
) {
    val litePack = ModelCatalog.PACKS.first { it.id == "lite" }
    // State-derived tier key (ArchitectureRulesTest: no direct pack
    // checks at call sites — same value as the controller helper).
    val liteActive = state.activeTextModelKey == "pack:lite"
    val liteMissing = litePack.models.filter { it.id !in state.installedIds }
    val liteDownloading = state.downloadingId != null &&
        litePack.models.any { it.id == state.downloadingId }
    val recommendedActive = state.activeTextModelKey == "litert:${LiteRtPreset.ID}"
    val customTextFiles = buildList {
        state.customs
            .filter { ModelImport.kindSupportsTask(it.kind, ModelTask.TEXT) }
            .forEach { custom ->
                add(
                    Triple(
                        custom.fileName,
                        custom.displayName,
                        formatModelSize(custom.sizeBytes) + " · llama.cpp",
                    ),
                )
            }
        state.litertImports.forEach { entry ->
            add(
                Triple(
                    entry.fileName,
                    entry.displayName,
                    "${formatModelSize(entry.sizeBytes)} · LiteRT-LM",
                ),
            )
        }
    }

    EssenciaCard(padding = EssenciaSpacing.md) {
        SettingsCardTitle("Active model")
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        SettingsCardDescription(
            "Run inference on this device. Select a model before " +
                "you start local queries.",
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))

        if (liteDownloading) {
            DownloadProgressRow(
                progress = state.downloadProgress,
                onCancel = controller::cancelDownloads,
            )
        } else {
            TierRow(
                name = "Lite — Qwen3.5-0.8B Q6_K",
                meta = formatModelSize(litePack.totalSizeBytes) + " · llama.cpp",
                // Description removed 2026-12-22 (maintainer request):
                // the row carries name + meta only.
                description = "",
                selected = liteActive,
                actionLabel = if (liteMissing.isNotEmpty()) "Download" else "Use",
                actionVariant = EssenciaButtonVariant.Primary,
                actionEnabled = state.downloadingId == null &&
                    !state.embeddingDownloading,
                onAction = {
                    if (liteMissing.isNotEmpty()) {
                        controller.startDownloads(liteMissing, "Lite pack is ready.")
                    } else {
                        controller.usePack(litePack)
                    }
                },
                onDelete = if (liteMissing.isEmpty()) {
                    { controller.deletePackTierFiles("lite") }
                } else {
                    null
                },
                deleteDescription = "Delete Lite",
                showAction = !liteActive,
            )
        }

        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaDivider()
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))

        if (state.litertDownloading) {
            DownloadProgressRow(
                progress = state.litertProgress,
                onCancel = controller::cancelDownloads,
            )
        } else {
            TierRow(
                name = "Recommended — Gemma 4 E2B",
                meta = formatModelSize(LiteRtPreset.SIZE_BYTES) +
                    " · LiteRT-LM" +
                    if (!state.litertBuiltinInstalled) " · not downloaded" else "",
                // Description removed 2026-12-22 (maintainer request):
                // the row carries name + meta only.
                description = "",
                selected = recommendedActive,
                actionLabel = if (!state.litertBuiltinInstalled) "Download" else "Use",
                actionVariant = EssenciaButtonVariant.Primary,
                actionEnabled = state.downloadingId == null &&
                    !state.embeddingDownloading,
                onAction = {
                    if (!state.litertBuiltinInstalled) {
                        controller.downloadLitertBuiltin()
                    } else {
                        controller.useRecommendedTier()
                    }
                },
                onDelete = if (state.litertBuiltinInstalled) {
                    { controller.deleteLitertBuiltin() }
                } else {
                    null
                },
                deleteDescription = "Delete Gemma 4 E2B",
                showAction = !recommendedActive,
            )
        }

        if (customTextFiles.isNotEmpty()) {
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaDivider()
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            customTextFiles.forEachIndexed { index, (fileName, displayName, meta) ->
                if (index > 0) {
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    EssenciaDivider()
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                }
                val isLitert = LiteRtImport.isLitertFile(fileName)
                val active = if (isLitert) {
                    state.activeTextModelKey == "litert:$fileName"
                } else {
                    state.activeTextModelKey.startsWith("preset:") &&
                        state.activeTextFileName == fileName
                }
                TierRow(
                    name = displayName,
                    meta = meta,
                    description = if (active) "Active custom model." else "",
                    selected = active,
                    actionLabel = "Use",
                    actionVariant = EssenciaButtonVariant.Primary,
                    actionEnabled = state.downloadingId == null &&
                        !state.litertDownloading,
                    onAction = { controller.useCustomTextFile(fileName) },
                    onDelete = {
                        if (isLitert) {
                            controller.removeLitertImport(fileName)
                        } else {
                            state.customs.firstOrNull { it.fileName == fileName }
                                ?.let(controller::requestDeleteCustom)
                        }
                    },
                    deleteDescription = "Delete $displayName",
                    showAction = !active,
                )
            }
        }

        // Live experimental-engine fallback (scaffold state) renders
        // scaffold-wide where the failure surfaced — single source,
        // never duplicated in the model cards. The auto-routing note
        // was removed 2026-12-22 (maintainer request).
    }
}

// ---------------------------------------------------------------------
// Card 2 — Speech recognition (Whisper)
// ---------------------------------------------------------------------

@Composable
private fun SpeechRecognitionCard(
    controller: ModelsController,
    state: ModelsUiState,
) {
    val colors = EssenciaTheme.colors
    val whisperOptions = buildList {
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
                    ),
                )
            }
    }

    EssenciaCard(padding = EssenciaSpacing.md) {
        SettingsCardTitle("Speech recognition")
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        SettingsCardDescription(
            "Whisper transcribes voice captures on this phone.",
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))

        // No separate "active" header row: each Whisper model appears
        // exactly once below, the checkmark marking the selection.
        whisperOptions.forEachIndexed { index, option ->
            if (index > 0) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                EssenciaDivider()
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            }
            val active = state.activeSpeechRef == option.ref
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        option.name,
                        color = colors.textPrimary,
                        fontSize = EssenciaTypeSizes.body,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                    Text(
                        option.meta,
                        color = colors.textSecondary,
                        fontSize = EssenciaTypeSizes.caption,
                        fontFamily = FontFamily.Monospace,
                        style = TextStyle(fontFeatureSettings = "tnum"),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (active) {
                    Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                    Icon(
                        painter = painterResource(dev.essencia.mobile.R.drawable.ic_check),
                        contentDescription = "Active",
                        tint = colors.textPrimary,
                        modifier = Modifier.size(EssenciaSpacing.lg),
                    )
                } else if (!option.installed && option.catalogModel != null) {
                    Spacer(modifier = Modifier.width(EssenciaSpacing.md))
                    EssenciaButton(
                        label = "Download",
                        variant = EssenciaButtonVariant.Secondary,
                        enabled = state.downloadingId == null,
                        onClick = { controller.startDownload(option.catalogModel) },
                    )
                } else {
                    Spacer(modifier = Modifier.width(EssenciaSpacing.md))
                    EssenciaButton(
                        label = "Use",
                        variant = EssenciaButtonVariant.Primary,
                        enabled = state.downloadingId == null,
                        onClick = { controller.useSpeechModel(option.ref) },
                    )
                }
            }
        }
        // OCR-seeding note removed 2026-12-22 (maintainer request).
    }
}

// ---------------------------------------------------------------------
// Card 3 — Semantic search (opt-in embeddings, ADR-0109 phase 3)
// ---------------------------------------------------------------------

/** Opt-in multilingual embedding model for hybrid search: the verified
 *  standalone GGUF's Download/Cancel/Delete on one honest channel, plus
 *  the core's live "Indexed X / Y captures" counts when installed.
 *  Never a pack ingredient — the user opts in from here. */
@Composable
private fun SemanticSearchCard(
    controller: ModelsController,
    state: ModelsUiState,
) {
    val colors = EssenciaTheme.colors
    val embedding = ModelCatalog.EMBEDDING_MODEL
    EssenciaCard(padding = EssenciaSpacing.md) {
        SettingsCardTitle("Semantic search")
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        SettingsCardDescription(
            "Rank search results by meaning with an on-device " +
                "embedding model. Indexing runs while Essencia is " +
                "open.",
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
        if (state.embeddingDownloading) {
            DownloadProgressRow(
                progress = state.embeddingProgress,
                onCancel = controller::cancelDownloads,
            )
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        // Concise UI title: the catalog's full name
                        // ("multilingual-e5-small Q8_0 (GGUF)") ellipsized
                        // beside the Download button on a phone.
                        text = "Multilingual E5 Small",
                        color = colors.textPrimary,
                        fontSize = EssenciaTypeSizes.body,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        // Quantization of the pinned q8_0 GGUF (catalog id
                        // "multilingual-e5-small-q8") + size + license; the
                        // card title already reads "Semantic search".
                        text = "Q8_0 · " + formatModelSize(embedding.sizeBytes) +
                            " · " + embedding.licenseLabel,
                        color = colors.textSecondary,
                        fontSize = EssenciaTypeSizes.small,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    // Live index freshness (ADR-0109 phase 3): honest
                    // core counts, mono/tnum per the token rules; the
                    // line stays hidden until the stats resolve.
                    val indexed = state.embeddingIndexedCount
                    val total = state.embeddingTotalCount
                    if (state.embeddingInstalled && indexed != null && total != null) {
                        Text(
                            text = "Indexed $indexed / $total captures",
                            color = colors.textSecondary,
                            fontSize = EssenciaTypeSizes.small,
                            fontFamily = FontFamily.Monospace,
                            style = TextStyle(fontFeatureSettings = "tnum"),
                            maxLines = 1,
                        )
                    }
                }
                Spacer(modifier = Modifier.width(EssenciaSpacing.md))
                if (state.embeddingInstalled) {
                    EssenciaButton(
                        label = "Delete",
                        variant = EssenciaButtonVariant.Ghost,
                        onClick = controller::deleteEmbedding,
                    )
                } else {
                    EssenciaButton(
                        label = "Download",
                        variant = EssenciaButtonVariant.Primary,
                        enabled = state.downloadingId == null &&
                            !state.litertDownloading,
                        onClick = controller::downloadEmbedding,
                    )
                }
            }
        }
    }
}

/** Splits a catalog Whisper display name into the short title and an
 *  optional note: "Whisper small Q5_1, multilingual (ggml)" →
 *  ("Whisper small Q5_1", "Multilingual"). The "(ggml)" format suffix
 *  is dropped; the note renders in the meta subline so neither line
 *  clips on a phone. */
private fun splitWhisperName(raw: String): Pair<String, String?> {
    val core = raw.removeSuffix(" (ggml)")
    val comma = core.indexOf(", ")
    if (comma < 0) return core to null
    val note = core.substring(comma + 2)
        .replaceFirstChar { it.uppercase() }
    return core.substring(0, comma) to note
}

private data class SpeechOptionRow(
    val ref: String,
    val name: String,
    val meta: String,
    val installed: Boolean,
    val catalogModel: CatalogModel?,
)

// ---------------------------------------------------------------------
// Card 4 — Engine check & diagnostics
// ---------------------------------------------------------------------

@Composable
private fun EngineCheckCard(
    controller: ModelsController,
    state: ModelsUiState,
    transport: uniffi.essencia_mobile.TransportHandle?,
    autoProcess: Boolean,
    onAutoProcessChange: (Boolean) -> Unit,
    gesturePrewarm: Boolean,
    onGesturePrewarmChange: (Boolean) -> Unit,
    engineAlwaysOn: Boolean,
    onEngineAlwaysOnChange: (Boolean) -> Unit,
    onWarmEngine: () -> Unit,
    onProbeLiteRtEngine: ((LiteRtProbeResult) -> Unit) -> Unit,
    onLiteRtFallbackToStable: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current.applicationContext
    val liteRtActive = state.activeTextModelKey.startsWith("litert:")
    val liteRtReady = state.litertBuiltinInstalled ||
        state.litertImports.any {
            "litert:${it.fileName}" == state.activeTextModelKey
        }
    val canRunCheck = !state.benchRunning && transport != null &&
        if (liteRtActive) liteRtReady else state.activeTextModelReady
    var probeRunning by remember { mutableStateOf(false) }
    var probeResult by remember { mutableStateOf<LiteRtProbeResult?>(null) }
    // Advanced-feature dropdown (ADR-0085): collapsed by default so the
    // page leads with the model cards; the processing switches and the
    // engine tuning stay one tap away.
    var detailsExpanded by remember { mutableStateOf(false) }
    var autoDiscardScreenshots by remember {
        mutableStateOf(EngineConfigStore.load(context).autoDiscardScreenshots)
    }

    EssenciaCard(padding = EssenciaSpacing.md) {
        SettingsCardTitle("Engine check & diagnostics")
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        SettingsCardDescription(
            "Benchmark the active text model on this device and " +
                "save the fastest valid settings.",
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))

        val benchSummary = state.benchSummary
        if (benchSummary != null) {
            SettingsMonoPanel(benchSummary)
        } else {
            Text(
                // Second sentence (auto-run note) removed
                // 2026-12-22 (maintainer request).
                "Not run yet for this configuration.",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        EssenciaButton(
            // Constant label (essencia-design-eng): busy = disabled +
            // the status line below, never a text swap.
            label = "Run check",
            modifier = Modifier.fillMaxWidth(),
            variant = EssenciaButtonVariant.Secondary,
            enabled = canRunCheck && !probeRunning,
            onClick = {
                if (probeRunning) return@EssenciaButton
                if (liteRtActive) {
                    probeRunning = true
                    probeResult = null
                    AppToasts.show("Running engine check…")
                    onProbeLiteRtEngine { result ->
                        probeRunning = false
                        probeResult = result
                        AppToasts.notify(
                            context,
                            when (result) {
                                is LiteRtProbeResult.Success ->
                                    formatLiteRtEngineCheck(result)
                                is LiteRtProbeResult.Failure ->
                                    "Engine check failed: ${result.message}"
                            },
                        )
                    }
                } else {
                    controller.runEngineCheck()
                }
            },
        )

        // Inline probe result (experimental engine): success summary in
        // bench shape, or the failure banner + one-tap Stable switch.
        when (val result = probeResult) {
            is LiteRtProbeResult.Success -> {
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                SettingsMonoPanel(formatLiteRtEngineCheck(result))
            }
            is LiteRtProbeResult.Failure -> {
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                EssenciaBanner(
                    message = result.message,
                    tone = EssenciaBannerTone.Error,
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                EssenciaButton(
                    label = "Use llama.cpp (Stable)",
                    modifier = Modifier.fillMaxWidth(),
                    variant = EssenciaButtonVariant.Secondary,
                    onClick = onLiteRtFallbackToStable,
                )
            }
            null -> Unit
        }

        // Expandable Details (collapsed by default): raw probe details +
        // the processing switches + the advanced engine configuration —
        // no existing control is lost, the page stays five cards.
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        DetailsToggleRow(
            expanded = detailsExpanded,
            status = state.detailsStatusLabel,
            onToggle = { detailsExpanded = !detailsExpanded },
        )
        if (detailsExpanded) {
            Column {
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                EssenciaDivider()
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))

                SettingsSwitchSection(
                    title = "Process captures automatically",
                    description = "Process on-device right after capture. " +
                        "Off = manual only.",
                    checked = autoProcess,
                    onCheckedChange = { enabled ->
                        onAutoProcessChange(enabled)
                        dev.essencia.mobile.capture.AutoProcessQueue
                            .setEnabled(context, enabled)
                    },
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                EssenciaDivider()
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                SettingsSwitchSection(
                    title = "Warm engine on capture",
                    description = "Load the models when a capture starts, " +
                        "so processing is instant. Off = load on app open.",
                    checked = gesturePrewarm,
                    onCheckedChange = { enabled ->
                        onGesturePrewarmChange(enabled)
                        dev.essencia.mobile.capture.GesturePrewarm
                            .setEnabled(context, enabled)
                    },
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                EssenciaDivider()
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                SettingsSwitchSection(
                    title = "Keep engine always on",
                    description = "Never unload the models while Essencia " +
                        "is open. Off = unload after 120s idle.",
                    checked = engineAlwaysOn,
                    onCheckedChange = { enabled ->
                        onEngineAlwaysOnChange(enabled)
                        dev.essencia.mobile.capture.EngineAlwaysOn
                            .setEnabled(context, enabled)
                        if (enabled) onWarmEngine()
                    },
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                EssenciaDivider()
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                SettingsSwitchSection(
                    title = "Auto-discard irrelevant screenshots",
                    description = "Hide screenshots that the model " +
                        "marks irrelevant. Files stay on this " +
                        "device, and you can restore them from the " +
                        "inspector.",
                    checked = autoDiscardScreenshots,
                    onCheckedChange = { enabled ->
                        autoDiscardScreenshots = enabled
                        EngineConfigStore.save(
                            context,
                            EngineConfigStore.load(context)
                                .copy(autoDiscardScreenshots = enabled),
                        )
                    },
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                EssenciaDivider()
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))

                EngineConfigurationSection(
                    activeConfigKey = state.activeConfigKey,
                    update = { next -> EngineConfigStore.save(context, next) },
                )
            }
        }
    }
}

// ---------------------------------------------------------------------
// Card 5 — Custom import & storage
// ---------------------------------------------------------------------

@Composable
private fun CustomImportCard(
    controller: ModelsController,
    state: ModelsUiState,
) {
    val colors = EssenciaTheme.colors
    val importModel = rememberModelImportLauncher(controller)
    val importBusy = state.downloadingId != null || state.litertDownloading

    EssenciaCard(padding = EssenciaSpacing.md) {
        SettingsCardTitle("Custom import & storage")
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        SettingsCardDescription(
            "Import your own models: GGUF (text/vision), whisper.cpp " +
                ".bin (speech), or LiteRT-LM .litertlm bundles.",
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        EssenciaButton(
            label = "Import model file",
            modifier = Modifier.fillMaxWidth(),
            variant = EssenciaButtonVariant.Secondary,
            enabled = !importBusy,
            onClick = importModel,
        )

        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
        // Total local model disk usage (tabular mono) — computed by
        // ModelsController on its IO dispatcher, never here.
        SettingsStorageRow(
            label = "Local model files",
            size = state.modelDirUsageLabel,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        // Safe unused-file cleanup: .part temp files + unreferenced
        // custom files only — never active or built-in models.
        EssenciaButton(
            label = "Clear unused files",
            modifier = Modifier.fillMaxWidth(),
            variant = EssenciaButtonVariant.Ghost,
            onClick = controller::clearUnusedFiles,
        )

        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaDivider()
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        // Expandable per-file list (mono count gating the toggle).
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "Imported files",
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                modifier = Modifier.weight(1f),
            )
            Text(
                "${state.customs.size + state.litertImports.size}",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.caption,
                fontFamily = FontFamily.Monospace,
                style = TextStyle(fontFeatureSettings = "tnum"),
                maxLines = 1,
            )
            EssenciaChevronToggle(
                expanded = state.showImportedFiles,
                contentDescription = if (state.showImportedFiles) {
                    "Hide imported files"
                } else {
                    "Show imported files"
                },
                onToggle = controller::toggleShowImportedFiles,
            )
        }
        if (state.showImportedFiles) {
            if (state.customs.isEmpty() && state.litertImports.isEmpty()) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
                Text(
                    "No custom models imported yet.",
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.small,
                )
            }
            state.customs.forEach { custom ->
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                EssenciaDivider()
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                ImportedFileRow(
                    name = custom.displayName,
                    meta = "${ModelImport.kindLabel(custom.kind)} · " +
                        formatModelSize(custom.sizeBytes) + " · " +
                        controller.usedByLine(custom),
                    removeLabel = "Remove",
                    onRemove = { controller.requestDeleteCustom(custom) },
                )
            }
            state.litertImports.forEach { entry ->
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                EssenciaDivider()
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                ImportedFileRow(
                    name = entry.displayName,
                    meta = formatModelSize(entry.sizeBytes) + " · LiteRT-LM",
                    removeLabel = "Remove",
                    onRemove = { controller.removeLitertImport(entry.fileName) },
                )
            }
        }
    }
}