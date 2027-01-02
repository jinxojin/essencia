package dev.essencia.mobile.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import dev.essencia.mobile.components.AdwSwitchRow
import dev.essencia.mobile.components.AppToasts
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.sanitizeTransportError
import dev.essencia.mobile.home.LiteRtProbeResult
import dev.essencia.mobile.home.formatLiteRtEngineCheck
import dev.essencia.mobile.models.EngineConfigStore
import dev.essencia.mobile.models.ModelRegistry
import dev.essencia.mobile.models.ModelsController
import dev.essencia.mobile.models.ModelsUiState
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes

// Card 4 — Engine check & diagnostics
// ---------------------------------------------------------------------

@Composable
internal fun EngineCheckGroup(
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
    onProbeCustomEndpoint: ((LiteRtProbeResult) -> Unit) -> Unit = {},
    onLiteRtFallbackToStable: () -> Unit,
    onReleaseLiteRtDriver: () -> Unit = {},
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current.applicationContext
    val liteRtActive = state.activeTextModelKey.startsWith("litert:")
    val endpointActive = state.activeTextModelKey == "endpoint"
    val liteRtReady = state.litertBuiltinInstalled ||
        state.litertImports.any {
            "litert:${it.fileName}" == state.activeTextModelKey
        }
    val canRunCheck = !state.benchRunning && when {
        endpointActive -> state.customEndpoint.isConfigured
        liteRtActive -> transport != null && liteRtReady
        else -> transport != null && state.activeTextModelReady
    }
    var probeRunning by remember { mutableStateOf(false) }
    var probeResult by remember { mutableStateOf<LiteRtProbeResult?>(null) }
    // Advanced-feature dropdown (ADR-0085): collapsed by default so the
    // page leads with the model cards; the processing switches and the
    // engine tuning stay one tap away.
    var detailsExpanded by remember { mutableStateOf(false) }
    var autoDiscardScreenshots by remember {
        mutableStateOf(EngineConfigStore.load(context).autoDiscardScreenshots)
    }
    var liteRtCaptureUseGpu by remember {
        mutableStateOf(EngineConfigStore.load(context).liteRtCaptureUseGpu)
    }

    AdwPreferencesGroup(title = "Engine & diagnostics") {
        val benchSummary = state.benchSummary
        AdwActionRow(
            title = "Engine check",
            subtitle = if (benchSummary == null) "Not run yet." else null,
            trailing = {
                AdwButton(
                    label = "Run check",
                    variant = EssenciaButtonVariant.Secondary,
                    enabled = canRunCheck && !probeRunning,
                    onClick = {
                        if (probeRunning) return@AdwButton
                        if (endpointActive) {
                            probeRunning = true
                            probeResult = null
                            AppToasts.show("Running engine check…")
                            onProbeCustomEndpoint { result ->
                                probeRunning = false
                                probeResult = result
                                when (result) {
                                    is LiteRtProbeResult.Success -> AppToasts.notify(
                                        context,
                                        "${result.backendLabel} · Connected (${result.elapsedMs} ms)",
                                    )
                                    is LiteRtProbeResult.Failure -> {
                                        val clean = sanitizeTransportError(result.message)
                                            .ifBlank { result.message }
                                        AppToasts.show("Engine check failed: $clean")
                                    }
                                }
                            }
                        } else if (liteRtActive) {
                            probeRunning = true
                            probeResult = null
                            AppToasts.show("Running engine check…")
                            onProbeLiteRtEngine { result ->
                                probeRunning = false
                                probeResult = result
                                when (result) {
                                    is LiteRtProbeResult.Success -> AppToasts.notify(
                                        context,
                                        formatLiteRtEngineCheck(result),
                                    )
                                    is LiteRtProbeResult.Failure -> {
                                        val clean = sanitizeTransportError(result.message)
                                            .ifBlank { result.message }
                                        AppToasts.show("Engine check failed: $clean")
                                    }
                                }
                            }
                        } else {
                            controller.runEngineCheck()
                        }
                    },
                )
            },
        )
        if (benchSummary != null) {
            AdwRowContainer {
                SettingsMonoPanel(benchSummary)
            }
        }
        when (val result = probeResult) {
            is LiteRtProbeResult.Success -> {
                AdwRowContainer {
                    SettingsMonoPanel(
                        if (endpointActive) {
                            "${result.backendLabel} · Connected (${result.elapsedMs} ms)"
                        } else {
                            formatLiteRtEngineCheck(result)
                        },
                    )
                }
            }
            is LiteRtProbeResult.Failure -> {
                if (liteRtActive) {
                    AdwRowContainer {
                        AdwButton(
                            label = "Use llama.cpp (Stable)",
                            modifier = Modifier.fillMaxWidth(),
                            variant = EssenciaButtonVariant.Secondary,
                            onClick = onLiteRtFallbackToStable,
                        )
                    }
                }
            }
            null -> Unit
        }
        EssenciaDivider()
        AdwExpanderRow(
            title = "Details",
            trailingValue = state.detailsStatusLabel,
            expanded = detailsExpanded,
            onToggle = { detailsExpanded = !detailsExpanded },
        ) {
            AdwSwitchRow(
                title = "Process captures automatically",
                checked = autoProcess,
                onCheckedChange = { enabled ->
                    onAutoProcessChange(enabled)
                    dev.essencia.mobile.capture.AutoProcessQueue
                        .setEnabled(context, enabled)
                },
            )
            EssenciaDivider()
            AdwSwitchRow(
                title = "Warm engine on capture",
                subtitle = "Load models when capture starts.",
                checked = gesturePrewarm,
                onCheckedChange = { enabled ->
                    onGesturePrewarmChange(enabled)
                    dev.essencia.mobile.capture.GesturePrewarm
                        .setEnabled(context, enabled)
                },
            )
            EssenciaDivider()
            AdwSwitchRow(
                title = "Keep engine always on",
                subtitle = "Off unloads after 120s idle.",
                checked = engineAlwaysOn,
                onCheckedChange = { enabled ->
                    onEngineAlwaysOnChange(enabled)
                    dev.essencia.mobile.capture.EngineAlwaysOn
                        .setEnabled(context, enabled)
                    if (enabled) onWarmEngine()
                },
            )
            EssenciaDivider()
            AdwSwitchRow(
                title = "Auto-discard irrelevant screenshots",
                subtitle = "Hide only. Restore in the inspector.",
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
            if (liteRtActive) {
                EssenciaDivider()
                AdwSwitchRow(
                    title = "Use GPU for captures",
                    subtitle = "Faster background processing, but may briefly freeze the screen.",
                    checked = liteRtCaptureUseGpu,
                    onCheckedChange = { enabled ->
                        liteRtCaptureUseGpu = enabled
                        EngineConfigStore.save(
                            context,
                            EngineConfigStore.load(context)
                                .copy(liteRtCaptureUseGpu = enabled),
                        )
                        onReleaseLiteRtDriver()
                    },
                )
            }
            EssenciaDivider()
            EngineConfigurationSection(
                activeConfigKey = state.activeConfigKey,
                update = { next ->
                    val live = EngineConfigStore.load(context)
                    EngineConfigStore.save(
                        context,
                        live.copy(
                            extraInstructions = next.extraInstructions,
                            contextTokens = next.contextTokens,
                            maxTokens = next.maxTokens,
                            enableReasoning = next.enableReasoning,
                            temperature = next.temperature,
                        ),
                    )
                },
            )
        }
    }
}
