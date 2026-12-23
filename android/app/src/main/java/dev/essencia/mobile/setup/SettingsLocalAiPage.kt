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
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.ui.unit.dp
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
import dev.essencia.mobile.models.GgufPart
import dev.essencia.mobile.models.LiteRtPreset
import dev.essencia.mobile.models.ModelCatalog
import dev.essencia.mobile.models.ModelImport
import dev.essencia.mobile.models.ModelImportTarget
import dev.essencia.mobile.models.ModelRegistry
import dev.essencia.mobile.models.ModelSheets
import dev.essencia.mobile.models.ModelTask
import dev.essencia.mobile.models.ModelsController
import dev.essencia.mobile.models.ModelsUiState
import dev.essencia.mobile.models.formatModelSize
import dev.essencia.mobile.models.rememberCompanionGgufImportLauncher
import dev.essencia.mobile.models.rememberModelImportLauncher
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes

/**
 * Settings > Local Models (2026-12-23 reorg): exactly five top-level
 * cards — Text/Vision model, Speech recognition, and Semantic search
 * (uniform ModelSelectorBox cards over pure-selection picker sheets),
 * Engine check & diagnostics (Run check + expandable Details holding
 * the processing switches and the advanced engine configuration), and
 * Manage model files (disk usage + confirmation-gated deletion for
 * every installed built-in and custom model file). The manual engine
 * switcher is gone: the engine is derived deterministically from the
 * selected model file ([dev.essencia.mobile.models.engineForModelFile])
 * and persisted through EngineConfigStore, which the untouched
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
    // Companion GGUF import (2026-12-23): the SAF launcher lives at
    // the page and reads the open prompt at result time — never
    // inside the pairing sheet.
    val launchCompanionImport = rememberCompanionGgufImportLauncher(controller) {
        state.pendingGgufPairPrompt
    }

    Column {
        TextVisionModelCard(
            controller = controller,
            state = state,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        SpeechRecognitionCard(controller = controller, state = state)
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        SemanticSearchCard(
            controller = controller,
            state = state,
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
        ManageModelFilesCard(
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

    // Two-part GGUF companion prompt (2026-12-23): the page's one
    // pairing sheet — the import launchers all live above it, and the
    // picker sheets have already dismissed by the time it opens.
    state.pendingGgufPairPrompt?.let { prompt ->
        val (title, body, primaryLabel, secondaryLabel) = when (prompt.detectedPart) {
            GgufPart.TEXT -> Quad(
                "Text model detected",
                "Imported \"${prompt.imported.displayName}\" as the text " +
                    "model. The vision projector (mmproj) is missing. " +
                    "Import the matching vision GGUF to analyze images, " +
                    "or continue with text only.",
                "Import vision model",
                "Text only",
            )
            GgufPart.VISION -> Quad(
                "Vision projector detected",
                "Imported \"${prompt.imported.displayName}\" as the vision " +
                    "projector. The text model is missing. Import the " +
                    "matching text GGUF to use both parts together.",
                "Import text model",
                "Later",
            )
        }
        EssenciaModalSheet(onDismiss = controller::dismissGgufPairPrompt) {
            Text(
                title,
                color = EssenciaTheme.colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Text(
                body,
                color = EssenciaTheme.colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
            // Visible mismatch error (2026-12-23 audit): the global
            // toast hides behind this sheet's scrim, so the banner
            // carries the failure inside the dialog.
            prompt.errorMessage?.let { error ->
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                EssenciaBanner(
                    message = error,
                    tone = EssenciaBannerTone.Error,
                )
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
            ) {
                EssenciaButton(
                    modifier = Modifier.weight(1f),
                    label = primaryLabel,
                    variant = EssenciaButtonVariant.Primary,
                    onClick = launchCompanionImport,
                )
                EssenciaButton(
                    modifier = Modifier.weight(1f),
                    label = secondaryLabel,
                    variant = EssenciaButtonVariant.Ghost,
                    onClick = controller::dismissGgufPairPrompt,
                )
            }
        }
    }

    // Built-in/import model delete confirmation (2026-12-23 Bucket 2):
    // the page's one destructive-confirm sheet for Lite, Gemma 4 E2B,
    // Whisper models, Multilingual E5 Small, and imported files.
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

/** Small positional quad for the pairing-sheet copy tables. */
private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

// ---------------------------------------------------------------------
// Card 1 — Text/Vision model (selector box + picker sheet)
// ---------------------------------------------------------------------

@Composable
private fun TextVisionModelCard(
    controller: ModelsController,
    state: ModelsUiState,
) {
    // Hoisted out of the picker sheet (2026-12-23 sweep): the sheet
    // unmounts the moment Import dismisses it, and a launcher living
    // inside the sheet would drop the SAF result with it. The target
    // rejects speech/semantic files with a pointing message.
    val importModel = rememberModelImportLauncher(
        controller,
        ModelImportTarget.TEXT_VISION,
    )
    val litePack = ModelCatalog.PACKS.first { it.id == "lite" }
    val liteName = "Qwen3.5 0.8B Q6_K"
    // Text+projector bytes only (2026-12-23 audit): the pack total
    // double-counts Whisper's 60 MB, which the Speech card owns.
    val liteSize = litePack.models
        .filter { it.task != ModelTask.SPEECH }
        .sumOf { it.sizeBytes }
    val liteMeta = "LITE · ${formatModelSize(liteSize)} · llama.cpp"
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
        SettingsCardTitle("Text/Vision model")
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        SettingsCardDescription(
            "Run text and image analysis on this device. Select a model " +
                "before you start local queries.",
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
            // hint (the picker sheet shows it under Download).
            val needsDownload = (liteActive && liteNotInstalled) ||
                (standardActive && !state.litertBuiltinInstalled)
            ModelSelectorBox(
                name = activeName,
                meta = if (needsDownload) "$activeMeta · not installed" else activeMeta,
                contentDescription = "Select text/vision model",
                onClick = { showModelPicker = true },
            )
        }
        if (showModelPicker) {
            TextModelPickerSheet(
                controller = controller,
                state = state,
                entries = entries,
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
 *  resolves to (`pack:`, `preset:`, `litert:`), with the paired
 *  "Text + Vision"/"Text only" tag for custom GGUFs (2026-12-23), or
 *  the neutral placeholder when nothing resolves yet. Pure snapshot
 *  derivation — never disk IO. */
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
        key.startsWith("preset:") -> {
            // A preset whose text ref belongs to the Lite pack (e.g.
            // the "Speech" preset copying the Lite text slot) reads as
            // Lite, not "No model selected" (2026-12-23 audit).
            val textRef = state.presets.firstOrNull {
                "preset:${it.id}" == key
            }?.textRef
            if (textRef != null && ModelCatalog.packIdForModel(textRef) == "lite") {
                liteName to liteMeta
            } else {
                state.activeTextFileName
                    ?.let { fileName ->
                        state.customs.firstOrNull { it.fileName == fileName }
                    }
                    ?.let { custom ->
                        val ref = ModelRegistry.customRef(custom.fileName)
                        val visionRef = state.presets.firstOrNull {
                            it.textRef == ref
                        }?.visionRef
                        val paired = visionRef != null
                        val pairing = if (paired) "Text + Vision" else "Text only"
                        // Paired size matches customTextEntries: text
                        // + projector files together (2026-12-23 audit).
                        val totalBytes = if (paired) {
                            custom.sizeBytes + optionSizeBytes(visionRef, state)
                        } else {
                            custom.sizeBytes
                        }
                        custom.displayName to
                            "CUSTOM · ${formatModelSize(totalBytes)} · " +
                                "llama.cpp · $pairing"
                    }
                    ?: ("No model selected" to "Tap to select or download")
            }
        }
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
    // Hoisted SAF import (2026-12-23): speech picker footer only.
    val importModel = rememberModelImportLauncher(
        controller,
        ModelImportTarget.SPEECH,
    )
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
            // Selected file missing on disk: honest hint (2026-12-23).
            val activeMeta = active?.let { option ->
                if (option.installed) option.meta else "${option.meta} · not installed"
            }
            ModelSelectorBox(
                name = active?.name ?: "No speech model selected",
                meta = activeMeta ?: "Tap to select or download",
                contentDescription = "Select speech model",
                onClick = { showSpeechPicker = true },
            )
        }
        if (showSpeechPicker) {
            SpeechModelPickerSheet(
                controller = controller,
                state = state,
                options = options,
                onImportModel = importModel,
                onDismiss = { showSpeechPicker = false },
            )
        }
        // OCR-seeding note removed 2026-12-22 (maintainer request).
    }
}

// ---------------------------------------------------------------------
// Card 3 — Semantic search (opt-in embeddings, ADR-0109 phase 3)
// ---------------------------------------------------------------------

/** Semantic (embedding) model card (2026-12-23 reorg): uniform
 *  ModelSelectorBox + pure SemanticModelPickerSheet — the built-in
 *  E5 tap-to-download, custom GGUF imports, and the live "Indexed
 *  X / Y captures" counts from the core. Never a pack ingredient —
 *  the user opts in from here. */
@Composable
private fun SemanticSearchCard(
    controller: ModelsController,
    state: ModelsUiState,
) {
    val importModel = rememberModelImportLauncher(
        controller,
        ModelImportTarget.EMBEDDING,
    )
    val options = semanticOptions(state)
    val indexed = state.embeddingIndexedCount
    val total = state.embeddingTotalCount
    // An uninstalled default E5 must not look installed (2026-12-23
    // audit): the collapsed box shows the neutral placeholder.
    val installedActive = options.firstOrNull { it.ref == state.activeEmbeddingRef }
        ?.takeIf { it.installed }
    var showSemanticPicker by remember { mutableStateOf(false) }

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
            // Live index freshness (ADR-0109 phase 3): honest core
            // counts in the subline, mono/tnum; hidden until stats
            // resolve or no model is selected.
            val subline = if (installedActive != null &&
                indexed != null && total != null
            ) {
                "Indexed $indexed / $total captures"
            } else {
                null
            }
            ModelSelectorBox(
                name = installedActive?.name ?: "No semantic model selected",
                meta = installedActive?.meta ?: "Tap to select or download",
                contentDescription = "Select semantic model",
                onClick = { showSemanticPicker = true },
                subline = subline,
            )
        }
        if (showSemanticPicker) {
            SemanticModelPickerSheet(
                controller = controller,
                state = state,
                options = options,
                onImportModel = importModel,
                onDismiss = { showSemanticPicker = false },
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
// Card 5 — Manage model files (disk usage + gated deletion)
// ---------------------------------------------------------------------

/** Manage model files (2026-12-23 reorg, renamed from Custom import
 *  & storage): no import button — pickers own imports. The card shows
 *  total disk usage and every installed model file (built-in tiers,
 *  Whisper, semantic E5, customs, LiteRT imports) with
 *  confirmation-gated deletion. */
@Composable
private fun ManageModelFilesCard(
    controller: ModelsController,
    state: ModelsUiState,
    onRequestDelete: (PendingModelDelete) -> Unit,
) {
    val colors = EssenciaTheme.colors
    val litePack = ModelCatalog.PACKS.first { it.id == "lite" }
    val liteTextModels = litePack.models.filter { it.task != ModelTask.SPEECH }
    // Text+projector bytes only (2026-12-23 audit): Whisper stays in
    // the Speech card's accounting.
    val liteSize = liteTextModels.sumOf { it.sizeBytes }
    val liteInstalled = liteTextModels.any { it.id in state.installedIds }
    val installedSpeech = speechOptions(state)
        .filter { it.installed && it.catalogModel != null }
    val installedCount = (if (liteInstalled) 1 else 0) +
        (if (state.litertBuiltinInstalled) 1 else 0) +
        installedSpeech.size +
        (if (state.embeddingBuiltinInstalled) 1 else 0) +
        state.customs.size +
        state.litertImports.size

    EssenciaCard(padding = EssenciaSpacing.md) {
        SettingsCardTitle("Manage model files")
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        SettingsCardDescription(
            "Review disk usage and delete downloaded or imported " +
                "model files from this phone.",
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))

        // Total local model disk usage (tabular mono) — computed by
        // ModelsController on its IO dispatcher, never here.
        SettingsStorageRow(
            label = "Local model files",
            size = state.modelDirUsageLabel,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaDivider()
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        // Expandable per-file list (mono count gating the toggle).
        // The whole row toggles (2026-12-23 polish handout).
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable { controller.toggleShowImportedFiles() },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "Installed files",
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                modifier = Modifier.weight(1f),
            )
            Text(
                "$installedCount",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.caption,
                fontFamily = FontFamily.Monospace,
                style = TextStyle(fontFeatureSettings = "tnum"),
                maxLines = 1,
            )
            EssenciaChevronToggle(
                expanded = state.showImportedFiles,
                contentDescription = if (state.showImportedFiles) {
                    "Hide installed files"
                } else {
                    "Show installed files"
                },
                onToggle = controller::toggleShowImportedFiles,
            )
        }
        if (state.showImportedFiles) {
            if (installedCount == 0) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
                Text(
                    "No model files installed yet.",
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.small,
                )
            }
            // 1. Lite tier (text + projector files; Whisper stays).
            if (liteInstalled) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                EssenciaDivider()
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                ManagedModelFileRow(
                    name = "Qwen3.5 0.8B Q6_K",
                    meta = "LITE · ${formatModelSize(liteSize)} · llama.cpp",
                    deleteDescription = "Delete Lite",
                    onRemove = {
                        onRequestDelete(
                            PendingModelDelete(
                                title = "Delete Lite?",
                                detail = "Delete Lite " +
                                    "(${formatModelSize(liteSize)}) " +
                                    "from this device? You can download " +
                                    "it again later.",
                                confirmLabel = "Delete",
                                onConfirm = {
                                    controller.deletePackTierFiles("lite")
                                },
                            ),
                        )
                    },
                )
            }
            // 2. Standard tier (built-in Gemma 4 E2B bundle).
            if (state.litertBuiltinInstalled) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                EssenciaDivider()
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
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
            // 3. Built-in Whisper models.
            installedSpeech.forEach { option ->
                val model = option.catalogModel ?: return@forEach
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                EssenciaDivider()
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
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
            // 4. Semantic built-in (Multilingual E5 Small).
            if (state.embeddingBuiltinInstalled) {
                val embedding = ModelCatalog.EMBEDDING_MODEL
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                EssenciaDivider()
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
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
            // 5. Custom GGUF / whisper .bin files (two-tier sheet).
            state.customs.forEach { custom ->
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                EssenciaDivider()
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                ManagedModelFileRow(
                    name = custom.displayName,
                    meta = "${ModelImport.kindLabel(custom.kind)} · " +
                        formatModelSize(custom.sizeBytes) + " · " +
                        controller.usedByLine(custom),
                    deleteDescription = "Delete ${custom.displayName}",
                    onRemove = { controller.requestDeleteCustom(custom) },
                )
            }
            // 6. Custom .litertlm imports.
            state.litertImports.forEach { entry ->
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                EssenciaDivider()
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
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