package dev.essencia.mobile.models

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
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
import dev.essencia.mobile.components.AppToasts
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.EssenciaSectionLabel
import dev.essencia.mobile.home.LiteRtProbeResult
import dev.essencia.mobile.theme.EssenciaRadius
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import uniffi.essencia_mobile.TransportHandle

/**
 * Model packs + custom imports (ADR-0008 slices 2–3), embedded in
 * Settings > Local AI (ADR-0029; extracted from the former standalone
 * Models screen): Lite mirrors the desktop Lite preset; Standard
 * upgrades the text/vision models. Downloads are checksum-verified
 * before use. When the native engine is compiled in and a text model
 * is installed, the engine check benchmarks this device and persists
 * the winning configuration (ADR-0008 §6).
 *
 * Hosts own scrolling/padding — this content is a plain column of
 * section cards so it can live inside the Settings detail scroll.
 * [onActiveConfigChange] fires whenever the active model config
 * (builtin pack or preset) switches, so hosts above can refresh
 * config-dependent UI (e.g. the Engine configuration card's
 * pack-dependent Reasoning row) immediately.
 */
@Composable
fun ModelsContent(
    transport: TransportHandle? = null,
    engine: InferenceEngine = InferenceEngine.LLAMA_STABLE,
    onActiveConfigChange: () -> Unit = {},
    // Experimental engine (2026-12-19): scaffold-owned LiteRT-LM probe
    // + one-tap switch back to Stable + the live capture fallback
    // notice, so the Gemma 4 E2B row can Test engine and never fail
    // silently. Unused under llama.cpp (Stable).
    onProbeLiteRtEngine: ((LiteRtProbeResult) -> Unit) -> Unit = {},
    onLiteRtFallbackToStable: () -> Unit = {},
    liteRtFallbackNotice: String? = null,
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val currentOnActiveConfigChange = rememberUpdatedState(onActiveConfigChange)
    val controller = remember(context, transport) {
        ModelsController(
            context = context,
            scope = scope,
            transport = transport,
            onActiveConfigChange = { currentOnActiveConfigChange.value() },
        )
    }
    val state by controller.state.collectAsState()
    val deleteConsentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
        controller.onDeleteConsentResult(result.resultCode == Activity.RESULT_OK)
    }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) controller.importCustom(uri)
    }

    LaunchedEffect(controller) {
        controller.refreshInstalledModels()
    }

    // Experimental engine (2026-12-19): the LiteRT-LM path shows the
    // experimental model card — built-in Gemma 4 E2B plus imported /
    // adb-sideloaded `.litertlm` presets (custom import, 2026-12-20) —
    // with GGUF packs, presets, and the llama.cpp Engine check
    // untouched under Stable (zero-regression rule).
    if (engine == InferenceEngine.LITERT_EXPERIMENTAL) {
        Column(modifier = Modifier.fillMaxWidth()) {
            LiteRtPresetCard(
                onProbeEngine = onProbeLiteRtEngine,
                onSwitchToStable = onLiteRtFallbackToStable,
                fallbackNotice = liteRtFallbackNotice,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            Text(
                "Downloaded only when you ask. Text, transcription, and vision " +
                    "run locally — nothing is uploaded.",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
        }
        return
    }

    // Local AI density rhythm (ADR-0083): page cards pad at md,
    // inter-card gaps are md, divider-separated groups use
    // sm + hairline + sm, header->action and meta->control gaps
    // are smd, title->description stays xs. No lg/xl vertical
    // spacing on this page; global EssenciaSpacing unchanged.
    Column(modifier = Modifier.fillMaxWidth()) {
        // Engine check (ADR-0008 §6): benchmarks the installed text
        // model on this device and persists the winner.
        EssenciaCard(padding = EssenciaSpacing.md) {
            ModelsCardTitle("Engine check")
            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
            Text(
                "Benchmarks the installed text model on this phone and " +
                    "keeps the fastest correct settings.",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            val benchSummary = state.benchSummary
            if (benchSummary != null) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(EssenciaRadius.small))
                        .background(colors.surfaceRaised)
                        .padding(EssenciaSpacing.smd),
                ) {
                    Text(
                        benchSummary,
                        color = colors.textSecondary,
                        fontSize = EssenciaTypeSizes.small,
                        fontFamily = FontFamily.Monospace,
                        style = TextStyle(fontFeatureSettings = "tnum"),
                    )
                }
            } else {
                Text(
                    "Not run yet for this configuration. It runs " +
                        "automatically when you switch configurations, " +
                        "or run it now.",
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.small,
                )
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            EssenciaButton(
                // Constant label (essencia-design-eng): busy = disabled
                // + the bench panel state below, never a text swap.
                label = "Run engine check",
                modifier = Modifier.fillMaxWidth(),
                variant = EssenciaButtonVariant.Secondary,
                enabled = transport != null && !state.benchRunning &&
                    state.activeTextModelReady,
                onClick = { controller.runEngineCheck() },
            )
        }

        // Floating global toast (2026-12-15): every Models message
        // (import results, errors) reports above the dock, pinned
        // until dismissed; dismissing clears the message state.
        LaunchedEffect(state.message) {
            val msg = state.message
            if (msg != null) {
                AppToasts.show(msg) { controller.clearMessage() }
            } else {
                AppToasts.hide("Running engine check…")
            }
        }

        Spacer(modifier = Modifier.height(EssenciaSpacing.md))

        // Active model per task (ADR-0031): stacked rows — mono task
        // label over the resolved model's human display name, full
        // width. (Side-by-side label/value squeezed long ids into
        // uneven, truncated columns.)
        EssenciaCard(padding = EssenciaSpacing.md) {
            ModelsCardTitle("Active models")
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            ModelTask.entries.forEachIndexed { index, task ->
                if (index > 0) {
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    EssenciaDivider()
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                }
                val missing = task in state.missingActiveTasks
                val resolvedName = controller.activeModelName(task) ?: "None"
                EssenciaSectionLabel(task.name)
                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                Text(
                    if (missing) "$resolvedName (missing)" else resolvedName,
                    color = if (missing) colors.textMuted else colors.textPrimary,
                    fontSize = EssenciaTypeSizes.body,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // Named presets (ADR-0081): a preset is one chosen model per
        // task. Slots start empty; the picker lists installed files.
        // Section separation (2026-12-14): generous lg above the
        // label (away from Active models), tight sm below it to
        // the first card; md only between preset cards.
        Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
        ModelPresetsSection(controller = controller, state = state)

        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        Text(
            "Downloaded only when you ask. Text, transcription, and vision " +
                "run locally — nothing is uploaded.",
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.small,
        )

        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        ModelPacksCard(controller = controller, state = state)

        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        EssenciaCard(padding = EssenciaSpacing.md) {
            ModelsCardTitle("Custom models")
            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
            Text(
                "Import your own GGUF (text/vision) or whisper.cpp .bin (speech) files.",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            EssenciaButton(
                label = "Import model file",
                modifier = Modifier.fillMaxWidth(),
                variant = EssenciaButtonVariant.Secondary,
                onClick = { importLauncher.launch(arrayOf("*/*")) },
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            EssenciaButton(
                label = "New preset",
                variant = EssenciaButtonVariant.Secondary,
                modifier = Modifier.fillMaxWidth(),
                onClick = { controller.openNewPresetSheet() },
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaDivider()
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            // "Manage imported files" (ADR-0082): the imported-models
            // list (used-by line + Delete per file) collapses behind
            // this toggle so the Custom models card stays a compact
            // import/new-preset box until the user manages files.
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Manage imported files",
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.body,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    "${state.customs.size}",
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
                            contentDescription = if (state.showImportedFiles) {
                                "Hide imported files"
                            } else {
                                "Show imported files"
                            }
                        }
                        .clickable { controller.toggleShowImportedFiles() },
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
                                rotationZ = if (state.showImportedFiles) 180f else 0f
                            },
                    )
                }
            }
            if (state.showImportedFiles) {
                if (state.customs.isEmpty()) {
                    Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
                    Text(
                        "No custom models imported yet.",
                        color = colors.textSecondary,
                        fontSize = EssenciaTypeSizes.small,
                    )
                }
                state.customs.forEachIndexed { index, custom ->
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    EssenciaDivider()
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    // Clean list row (2026-12-15): name + one meta
                    // line left, Delete trailing — replaces the
                    // stacked name/kind/used-by + block-button pile.
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                custom.displayName,
                                color = colors.textPrimary,
                                fontSize = EssenciaTypeSizes.body,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                            Text(
                                "${ModelImport.kindLabel(custom.kind)} · " +
                                    "${formatModelSize(custom.sizeBytes)} · " +
                                    controller.usedByLine(custom),
                                color = colors.textSecondary,
                                fontSize = EssenciaTypeSizes.caption,
                                fontFamily = FontFamily.Monospace,
                                style = TextStyle(fontFeatureSettings = "tnum"),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                        EssenciaButton(
                            label = "Remove",
                            variant = EssenciaButtonVariant.Destructive,
                            onClick = { controller.requestDeleteCustom(custom) },
                        )
                    }
                }
            }
        }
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

/** Section title inside a models card, matching Settings detail cards
 *  (body SemiBold tier, ADR-0030). */
@Composable
internal fun ModelsCardTitle(text: String) {
    Text(
        text = text,
        color = EssenciaTheme.colors.textPrimary,
        fontSize = EssenciaTypeSizes.body,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}
