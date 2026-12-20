package dev.essencia.mobile.setup


import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.EssenciaPill
import dev.essencia.mobile.components.EssenciaPillRow
import dev.essencia.mobile.components.EssenciaTextField
import dev.essencia.mobile.capture.EngineAlwaysOn
import dev.essencia.mobile.home.LiteRtProbeResult
import dev.essencia.mobile.models.EngineConfig
import dev.essencia.mobile.models.EngineConfigStore
import dev.essencia.mobile.models.InferenceEngine
import dev.essencia.mobile.models.InferenceEngineSelectorCard
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes

@Composable
internal fun SettingsLocalAiPage(
    autoProcess: Boolean,
    onAutoProcessChange: (Boolean) -> Unit,
    gesturePrewarm: Boolean,
    onGesturePrewarmChange: (Boolean) -> Unit,
    engineAlwaysOn: Boolean,
    onEngineAlwaysOnChange: (Boolean) -> Unit,
    onWarmEngine: () -> Unit,
    transport: uniffi.essencia_mobile.TransportHandle?,
    // Experimental engine (2026-12-19): scaffold-owned LiteRT-LM
    // probe, one-tap switch back to Stable, and the live capture
    // fallback notice (ModelsContent > LiteRtPresetCard).
    onProbeLiteRtEngine: ((LiteRtProbeResult) -> Unit) -> Unit = {},
    onLiteRtFallbackToStable: () -> Unit = {},
    liteRtFallbackNotice: String? = null,
) {
    val context = LocalContext.current
    // Non-destructive auto-discard toggle (2026-12-18): lives in the
    // shared EngineConfig store, so read-modify-write on every flip
    // keeps the advanced-config card's snapshot from clobbering it.
    var autoDiscardScreenshots by remember {
        mutableStateOf(EngineConfigStore.load(context).autoDiscardScreenshots)
    }
    // Inference engine selector (experimental, 2026-12-19): the
    // persisted choice decides which model entries render below —
    // GGUF packs under llama.cpp (Stable), the Gemma 4 E2B bundle
    // under LiteRT-LM (Experimental).
    var inferenceEngine by remember {
        mutableStateOf(EngineConfigStore.load(context).engine)
    }
    // Bumped by ModelsContent whenever the active model config
    // (builtin pack or preset) changes, so the Engine configuration
    // card's pack-dependent rows (the Lite pack's Reasoning rule)
    // refresh immediately instead of holding a stale snapshot.
    var activeConfigTick by remember { mutableStateOf(0) }

    EssenciaCard(padding = EssenciaSpacing.md) {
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
            description = "Load the AI models when a capture starts, " +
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
            title = "Keep AI engine always on",
            description = "Never unload the models while Essencia " +
                "is open. Off = unload after 120s idle.",
            checked = engineAlwaysOn,
            onCheckedChange = { enabled ->
                onEngineAlwaysOnChange(enabled)
                EngineAlwaysOn.setEnabled(context, enabled)
                if (enabled) onWarmEngine()
            },
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaDivider()
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        SettingsSwitchSection(
            title = "Auto-discard irrelevant screenshots",
            description = "Hide screenshots the model marks irrelevant " +
                "after processing. Images stay on this phone — restore " +
                "one any time from its inspector.",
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
    }
    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
    EngineConfigurationCard(activeConfigTick = activeConfigTick)
    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
    InferenceEngineSelectorCard(
        engine = inferenceEngine,
        onEngineChange = { engine ->
            inferenceEngine = engine
            EngineConfigStore.save(
                context,
                EngineConfigStore.load(context).copy(engine = engine),
            )
        },
    )
    // Model packs, engine check, and custom imports live
    // inline here (ADR-0029) — the former standalone
    // Models screen's content, cleaned into cards.
    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
    dev.essencia.mobile.models.ModelsContent(
        transport = transport,
        engine = inferenceEngine,
        onActiveConfigChange = { activeConfigTick += 1 },
        onProbeLiteRtEngine = onProbeLiteRtEngine,
        onLiteRtFallbackToStable = {
            // Flip the selector pill in the same frame; the scaffold
            // callback persists Stable + releases the driver.
            inferenceEngine = InferenceEngine.LLAMA_STABLE
            onLiteRtFallbackToStable()
        },
        liteRtFallbackNotice = liteRtFallbackNotice,
    )
}

/**
 * Basic engine tuning (ADR-0084), presented as an advanced-feature
 * dropdown (ADR-0085): extra prompt instructions, context size,
 * reply length, and temperature behind a collapsed-by-default
 * chevron. All default to the values the engine already used
 * ("Automatic"), so this is optional tuning, not required setup.
 * Performance (threads / backend) stays with Engine check below.
 */
@Composable
private fun EngineConfigurationCard(activeConfigTick: Int) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    var config by remember { mutableStateOf(EngineConfigStore.load(context)) }
    // Advanced-feature dropdown (ADR-0085): collapsed by default so
    // the Local AI page leads with processing switches and models;
    // the tuning controls stay one tap away. Same chevron pattern
    // as the pack box / imported-files toggle below.
    var expanded by remember { mutableStateOf(false) }

    fun update(next: EngineConfig) {
        config = next
        EngineConfigStore.save(context, next)
    }

    EssenciaCard(padding = EssenciaSpacing.md) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "Engine configuration",
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                if (config != EngineConfig()) "Customised" else "Advanced",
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
                        contentDescription = if (expanded) {
                            "Hide engine configuration"
                        } else {
                            "Show engine configuration"
                        }
                    }
                    .clickable { expanded = !expanded },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(
                        dev.essencia.mobile.R.drawable.ic_chevron_down,
                    ),
                    contentDescription = null,
                    tint = colors.textMuted,
                    modifier = Modifier
                        .size(24.dp)
                        .graphicsLayer {
                            rotationZ = if (expanded) 180f else 0f
                        },
                )
            }
        }
        if (expanded) {
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaDivider()
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        Text(
            "Basic tuning for the on-device models. Defaults are " +
                "Automatic — most people never need to change these.",
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.small,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
        SettingsCardTitle("Extra instructions")
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        Text(
            "Added to Essencia's built-in prompt, which keeps the " +
                "required output format. For example, prefer short " +
                "titles, or keep place names exactly as spoken.",
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.small,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaTextField(
            value = config.extraInstructions,
            onValueChange = { raw ->
                // Draft sanitizing while typing (no trim): trimming the
                // keystroke ate trailing spaces/newlines, so they could
                // never be entered (field-reported 2026-12-15). The
                // save inside update() still trims via the persisted
                // sanitizer.
                update(
                    config.copy(
                        extraInstructions = EngineConfig
                            .sanitizeExtraInstructionsDraft(raw),
                    ),
                )
            },
            placeholder = "Optional — e.g. Prefer short titles",
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaDivider()
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EngineChoiceRow(
            title = "Context size",
            description = "How much of a capture the model can " +
                "consider at once. Automatic (4,096) fits ordinary " +
                "text, voice, and screenshots. Larger values help " +
                "very long notes but use more memory and time.",
            options = EngineConfig.CONTEXT_OPTIONS,
            labels = listOf("Auto", "8,192", "16,384"),
            selected = config.contextTokens,
            onSelect = { update(config.copy(contextTokens = it)) },
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaDivider()
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EngineChoiceRow(
            title = "Reply length",
            description = "Longest model reply. Automatic (1,024) " +
                "suits summaries and task lists. Longer helps " +
                "detailed or list-heavy captures.",
            options = EngineConfig.MAX_TOKEN_OPTIONS,
            labels = listOf("512", "Auto", "2,048"),
            selected = config.maxTokens,
            onSelect = { update(config.copy(maxTokens = it)) },
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaDivider()
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        // Re-read whenever the active model config changed below
        // (activeConfigTick): switching Lite <-> Standard/Quality
        // must flip this row in the same frame, not next page open.
        val reasoningAllowed = remember(activeConfigTick) {
            dev.essencia.mobile.models.ModelRegistry(context).isReasoningAllowed()
        }
        if (!reasoningAllowed) {
            SettingsCardTitle("Reasoning")
            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
            Text(
                "Off — disabled for the Lite (0.8B) pack.",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
        } else {
            SettingsSwitchSection(
                title = "Reasoning",
                description = "Low-effort thinking before JSON output. " +
                    "Off by default on mobile to save battery and latency.",
                checked = config.enableReasoning,
                onCheckedChange = { enabled ->
                    update(config.copy(enableReasoning = enabled))
                },
            )
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaDivider()
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EngineChoiceRow(
            title = "Temperature",
            description = "Lower is steadier and more predictable. " +
                "0.1 (Stable) is recommended for titles, summaries, " +
                "and extracted tasks; 0.3 is Balanced, 0.6 Creative.",
            options = EngineConfig.TEMPERATURE_OPTIONS,
            labels = listOf("0.1", "0.3", "0.6"),
            selected = config.temperature,
            onSelect = { update(config.copy(temperature = it)) },
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        Text(
            "Performance (threads and backend) is chosen " +
                "automatically by Engine check below, for this " +
                "device and model.",
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.caption,
        )
        if (config != EngineConfig()) {
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaButton(
                modifier = Modifier.fillMaxWidth(),
                label = "Reset to defaults",
                variant = EssenciaButtonVariant.Ghost,
                onClick = {
                    EngineConfigStore.reset(context)
                    config = EngineConfig()
                },
            )
        }
        }
    }
}

@Composable
private fun <T> EngineChoiceRow(
    title: String,
    description: String,
    options: List<T>,
    labels: List<String>,
    selected: T,
    onSelect: (T) -> Unit,
) {
    ColumnContent(title, description)
    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
    EssenciaPillRow(modifier = Modifier.fillMaxWidth()) {
        options.forEachIndexed { index, option ->
            EssenciaPill(
                label = labels.getOrElse(index) { option.toString() },
                selected = selected == option,
                modifier = Modifier.weight(1f),
                onClick = { onSelect(option) },
            )
        }
    }
}

@Composable
private fun ColumnContent(title: String, description: String) {
    val colors = EssenciaTheme.colors
    SettingsCardTitle(title)
    Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
    Text(
        description,
        color = colors.textSecondary,
        fontSize = EssenciaTypeSizes.small,
    )
}
