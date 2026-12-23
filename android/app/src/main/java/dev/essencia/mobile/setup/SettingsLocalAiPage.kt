package dev.essencia.mobile.setup

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import dev.essencia.mobile.components.EssenciaModalSheet
import dev.essencia.mobile.home.LiteRtProbeResult
import dev.essencia.mobile.home.formatLiteRtEngineCheck
import dev.essencia.mobile.models.EngineConfigStore
import dev.essencia.mobile.models.LiteRtPreset
import dev.essencia.mobile.models.ModelCatalog
import dev.essencia.mobile.models.ModelImport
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
 * unchanged): exactly five top-level cards — Active model (selector
 * box + modal picker sheet, 2026-12-23 overhaul), Speech recognition
 * (Whisper, same selector + sheet pattern), Semantic search (opt-in
 * embedding model, ADR-0109 phase 3, inline single option),
 * Engine check & diagnostics (Run check + expandable Details holding
 * the processing switches and the advanced engine configuration), and
 * Custom import & storage (unified .gguf/.litertlm/.bin import and
 * disk usage). The manual engine switcher is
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
    // Built-in/import model delete confirmation (2026-12-23 Bucket 2):
    // one sheet for the whole page; picker sheets dismiss before
    // setting it so two dialogs never stack.
    var pendingModelDelete by remember { mutableStateOf<PendingModelDelete?>(null) }

    Column {
        ActiveModelCard(
            controller = controller,
            state = state,
            onRequestDelete = { pendingModelDelete = it },
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        SpeechRecognitionCard(controller = controller, state = state)
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        SemanticSearchCard(
            controller = controller,
            state = state,
            onRequestDelete = { pendingModelDelete = it },
        )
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
        CustomImportCard(
            controller = controller,
            state = state,
            onRequestDelete = { pendingModelDelete = it },
        )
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

    // Built-in/import model delete confirmation (2026-12-23 Bucket 2):
    // the page's one destructive-confirm sheet for Lite, Gemma 4 E2B,
    // Multilingual E5 Small, and imported .litertlm files.
    pendingModelDelete?.let { target ->
        EssenciaModalSheet(onDismiss = { pendingModelDelete = null }) {
            Text(
                target.title,
                color = EssenciaTheme.colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Text(
                target.detail,
                color = EssenciaTheme.colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
            ) {
                EssenciaButton(
                    modifier = Modifier.weight(1f),
                    label = "Cancel",
                    variant = EssenciaButtonVariant.Ghost,
                    onClick = { pendingModelDelete = null },
                )
                EssenciaButton(
                    modifier = Modifier.weight(1f),
                    label = target.confirmLabel,
                    variant = EssenciaButtonVariant.Destructive,
                    onClick = {
                        pendingModelDelete = null
                        target.onConfirm()
                    },
                )
            }
        }
    }
}

// ---------------------------------------------------------------------
// Card 1 — Active model (selector box + picker sheet)
// ---------------------------------------------------------------------

@Composable
private fun ActiveModelCard(
    controller: ModelsController,
    state: ModelsUiState,
    onRequestDelete: (PendingModelDelete) -> Unit,
) {
    // Hoisted out of the picker sheet (2026-12-23 sweep): the sheet
    // unmounts the moment Import dismisses it, and a launcher living
    // inside the sheet would drop the SAF result with it.
    val importModel = rememberModelImportLauncher(controller)
    val litePack = ModelCatalog.PACKS.first { it.id == "lite" }
    val liteName = "Qwen3.5 0.8B Q6_K"
    val liteMeta = "LITE · ${formatModelSize(litePack.totalSizeBytes)} · llama.cpp"
    val standardName = "Gemma 4 E2B"
    val standardMeta =
        "STANDARD · ${formatModelSize(LiteRtPreset.SIZE_BYTES)} · LiteRT-LM"
    // State-derived tier keys (ArchitectureRulesTest: no direct pack
    // checks at call sites — same values as the controller helper).
    val liteActive = state.activeTextModelKey == "pack:lite"
    val standardActive = state.activeTextModelKey == "litert:${LiteRtPreset.ID}"
    val liteTextModels = litePack.models.filter { it.task != ModelTask.SPEECH }
    val liteNotInstalled = liteTextModels.any { it.id !in state.installedIds }
    // Text-pack download detection excludes Whisper: a speech download
    // belongs to Card 2's chrome, never hijacks this card.
    val textPackDownloading = state.downloadingId != null &&
        liteTextModels.any { it.id == state.downloadingId }
    var showModelPicker by remember { mutableStateOf(false) }
    val entries = customTextEntries(state)

    EssenciaCard(padding = EssenciaSpacing.md) {
        SettingsCardTitle("Active model")
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        SettingsCardDescription(
            "Run inference on this device. Select a model before " +
                "you start local queries.",
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))

        if (textPackDownloading || state.litertDownloading) {
            // Honest in-flight chrome replaces the selector while a
            // text download runs (real progress + Cancel).
            DownloadProgressRow(
                label = state.activeDownloadLabel.orEmpty(),
                progress = if (state.litertDownloading) state.litertProgress
                else state.downloadProgress,
                onCancel = controller::cancelDownloads,
            )
        } else {
            val (activeName, activeMeta) = activeTextSummary(
                state,
                liteName,
                liteMeta,
                standardName,
                standardMeta,
            )
            // Selected built-in tier whose files are not on disk yet:
            // the collapsed box carries the honest "not installed"
            // hint (the picker sheet shows Download instead).
            val needsDownload = (liteActive && liteNotInstalled) ||
                (standardActive && !state.litertBuiltinInstalled)
            ModelSelectorBox(
                name = activeName,
                meta = if (needsDownload) "$activeMeta · not installed" else activeMeta,
                contentDescription = "Select active model",
                onClick = { showModelPicker = true },
            )
        }
        if (showModelPicker) {
            TextModelPickerSheet(
                controller = controller,
                state = state,
                entries = entries,
                onRequestDelete = onRequestDelete,
                onImportModel = importModel,
                onDismiss = { showModelPicker = false },
            )
        }

        // Live experimental-engine fallback (scaffold state) renders
        // scaffold-wide where the failure surfaced — single source,
        // never duplicated in the model cards. The auto-routing note
        // was removed 2026-12-22 (maintainer request).
    }
}

/** Identity of the active text model for the collapsed selector box:
 *  the name + mono meta of whatever [ModelsUiState.activeTextModelKey]
 *  resolves to (`pack:`, `preset:`, `litert:`), or the neutral
 *  placeholder when nothing resolves yet. Pure snapshot derivation —
 *  never disk IO. */
private fun activeTextSummary(
    state: ModelsUiState,
    liteName: String,
    liteMeta: String,
    standardName: String,
    standardMeta: String,
): Pair<String, String> {
    val key = state.activeTextModelKey
    return when {
        key == "pack:lite" -> liteName to liteMeta
        key == "litert:${LiteRtPreset.ID}" -> standardName to standardMeta
        key.startsWith("litert:") -> {
            val fileName = key.removePrefix("litert:")
            state.litertImports.firstOrNull { it.fileName == fileName }
                ?.let { entry ->
                    entry.displayName to
                        "CUSTOM · ${formatModelSize(entry.sizeBytes)} · LiteRT-LM"
                }
                ?: ("No model selected" to "Tap to select or download")
        }
        key.startsWith("preset:") -> state.activeTextFileName
            ?.let { fileName ->
                state.customs.firstOrNull { it.fileName == fileName }
            }
            ?.let { custom ->
                custom.displayName to
                    "CUSTOM · ${formatModelSize(custom.sizeBytes)} · llama.cpp"
            }
            ?: ("No model selected" to "Tap to select or download")
        else -> "No model selected" to "Tap to select or download"
    }
}

// ---------------------------------------------------------------------
// Card 2 — Speech recognition (Whisper, selector box + picker sheet)
// ---------------------------------------------------------------------

@Composable
private fun SpeechRecognitionCard(
    controller: ModelsController,
    state: ModelsUiState,
) {
    val options = speechOptions(state)
    // Speech download detection: only a SPEECH-task download shows in
    // this card's chrome (Card 1 owns text/LiteRT downloads).
    val speechDownloading =
        ModelCatalog.modelById(state.downloadingId.orEmpty())?.task ==
            ModelTask.SPEECH
    var showSpeechPicker by remember { mutableStateOf(false) }
    val active = options.firstOrNull { it.ref == state.activeSpeechRef }

    EssenciaCard(padding = EssenciaSpacing.md) {
        SettingsCardTitle("Speech recognition")
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        SettingsCardDescription(
            "Whisper transcribes voice captures on this phone.",
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))

        if (speechDownloading) {
            DownloadProgressRow(
                label = state.activeDownloadLabel.orEmpty(),
                progress = state.downloadProgress,
                onCancel = controller::cancelDownloads,
            )
        } else {
            ModelSelectorBox(
                name = active?.name ?: "No speech model selected",
                meta = active?.meta ?: "Tap to select or download",
                contentDescription = "Select speech model",
                onClick = { showSpeechPicker = true },
            )
        }
        if (showSpeechPicker) {
            SpeechModelPickerSheet(
                controller = controller,
                state = state,
                options = options,
                onDismiss = { showSpeechPicker = false },
            )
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
    onRequestDelete: (PendingModelDelete) -> Unit,
) {
    val embedding = ModelCatalog.EMBEDDING_MODEL
    val indexed = state.embeddingIndexedCount
    val total = state.embeddingTotalCount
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
                label = "Multilingual E5 Small",
                progress = state.embeddingProgress,
                onCancel = controller::cancelDownloads,
            )
        } else {
            // Single inline option (no sheet needed): the whole row
            // selects when installed, one Secondary Download when not,
            // quiet delete icon replaces the old Ghost button.
            ModelOptionRow(
                name = "Multilingual E5 Small",
                meta = "Q8_0 · ${formatModelSize(embedding.sizeBytes)} · " +
                    embedding.licenseLabel,
                // Live index freshness (ADR-0109 phase 3): honest
                // core counts, mono/tnum; hidden until stats resolve.
                subline = if (state.embeddingInstalled &&
                    indexed != null && total != null
                ) {
                    "Indexed $indexed / $total captures"
                } else {
                    null
                },
                installed = state.embeddingInstalled,
                selected = state.embeddingInstalled,
                actionEnabled = state.downloadingId == null &&
                    !state.litertDownloading,
                onDownload = controller::downloadEmbedding,
                // Multi-GB delete confirms (2026-12-23 Bucket 2).
                onDelete = {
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
                deleteDescription = "Delete Multilingual E5 Small",
            )
        }
    }
}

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
    onRequestDelete: (PendingModelDelete) -> Unit,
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
        // The unused-file cleanup button was removed 2026-12-23
        // (maintainer request); its controller code went with it.
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaDivider()
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        // Expandable per-file list (mono count gating the toggle).
        // The whole row toggles (2026-12-23 polish handout): the
        // label tap used to do nothing outside the chevron.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { controller.toggleShowImportedFiles() },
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
                    // Imported .litertlm: confirm before removing
                    // (2026-12-23 Bucket 2); GGUF/.bin keep the
                    // two-tier ModelSheets path above.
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