package dev.essencia.mobile.setup

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaChevronToggle
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.EssenciaPill
import dev.essencia.mobile.components.EssenciaPillRow
import dev.essencia.mobile.components.EssenciaTextField
import dev.essencia.mobile.models.EngineConfig
import dev.essencia.mobile.models.EngineConfigStore
import dev.essencia.mobile.models.ModelRegistry
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes

/** Collapsed-by-default chevron toggle (48dp target) with a mono
 *  status readout — the pack-box/imported-files pattern. */
@Composable
internal fun DetailsToggleRow(
    expanded: Boolean,
    status: String,
    onToggle: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "Details",
            color = colors.textPrimary,
            fontSize = EssenciaTypeSizes.body,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            status,
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.caption,
            fontFamily = FontFamily.Monospace,
            style = TextStyle(fontFeatureSettings = "tnum"),
            maxLines = 1,
        )
        EssenciaChevronToggle(
            expanded = expanded,
            contentDescription = if (expanded) {
                "Hide details"
            } else {
                "Show details"
            },
            onToggle = onToggle,
        )
    }
}

/**
 * Basic engine tuning (ADR-0084/0085) inside the Details section:
 * extra prompt instructions, context size, reply length, reasoning,
 * and temperature. All default to the values the engine already used
 * ("Automatic"). Performance (threads/backend) stays with the Run
 * check action above.
 */
@Composable
internal fun EngineConfigurationSection(
    activeConfigKey: String,
    update: (EngineConfig) -> Unit,
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current.applicationContext
    var config by remember { mutableStateOf(EngineConfigStore.load(context)) }

    fun apply(next: EngineConfig) {
        config = next
        update(next)
    }

    Text(
        "Configure on-device model parameters. Automatic defaults " +
            "work for most tasks.",
        color = colors.textSecondary,
        fontSize = EssenciaTypeSizes.small,
    )
    Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
    SettingsCardTitle("Extra instructions")
    Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
    Text(
        "Append custom rules to the built-in prompt without " +
            "changing the output format. Example: prefer short " +
            "titles.",
        color = colors.textSecondary,
        fontSize = EssenciaTypeSizes.small,
    )
    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
    EssenciaTextField(
        value = config.extraInstructions,
        onValueChange = { raw ->
            // Draft sanitizing while typing (no trim): trimming the
            // keystroke ate trailing spaces/newlines (field-reported
            // 2026-12-15); the persisted save still trims.
            apply(
                config.copy(
                    extraInstructions = EngineConfig
                        .sanitizeExtraInstructionsDraft(raw),
                ),
            )
        },
        placeholder = "Optional. Example: Prefer short titles",
        modifier = Modifier.fillMaxWidth(),
    )
    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
    EssenciaDivider()
    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
    EngineChoiceRow(
        title = "Context size",
        description = "Set the maximum input tokens per run. Auto " +
            "(4,096) fits standard captures; larger values use more " +
            "memory and time.",
        options = EngineConfig.CONTEXT_OPTIONS,
        labels = listOf("Auto", "8,192", "16,384"),
        selected = config.contextTokens,
        onSelect = { apply(config.copy(contextTokens = it)) },
    )
    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
    EssenciaDivider()
    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
    EngineChoiceRow(
        title = "Reply length",
        description = "Set the maximum output tokens per reply. " +
            "Auto (1,024) fits summaries and tasks; larger values " +
            "allow longer replies.",
        options = EngineConfig.MAX_TOKEN_OPTIONS,
        labels = listOf("512", "Auto", "2,048"),
        selected = config.maxTokens,
        onSelect = { apply(config.copy(maxTokens = it)) },
    )
    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
    EssenciaDivider()
    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
    // Re-read whenever the active model config changed: switching
    // tiers must flip this row in the same frame (the scaffold-hoisted
    // controller moves this key on every config switch).
    val reasoningAllowed = remember(activeConfigKey) {
        ModelRegistry(context).isReasoningAllowed()
    }
    if (!reasoningAllowed) {
        SettingsCardTitle("Reasoning")
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        Text(
            "Disabled for the Lite (0.8B) pack.",
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.small,
        )
    } else {
        SettingsSwitchSection(
            title = "Reasoning",
            description = "Run brief reasoning before JSON output. " +
                "Off by default to reduce battery use and latency.",
            checked = config.enableReasoning,
            onCheckedChange = { enabled ->
                apply(config.copy(enableReasoning = enabled))
            },
        )
    }
    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
    EssenciaDivider()
    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
    EngineChoiceRow(
        title = "Temperature",
        description = "Control output randomness. Use 0.1 for " +
            "consistent titles and tasks, 0.3 for balanced output, " +
            "or 0.6 for varied wording.",
        options = EngineConfig.TEMPERATURE_OPTIONS,
        labels = listOf("0.1", "0.3", "0.6"),
        selected = config.temperature,
        onSelect = { apply(config.copy(temperature = it)) },
    )
    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
    Text(
        "Run check selects the thread count and backend for this " +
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

@Composable
private fun <T> EngineChoiceRow(
    title: String,
    description: String,
    options: List<T>,
    labels: List<String>,
    selected: T,
    onSelect: (T) -> Unit,
) {
    val colors = EssenciaTheme.colors
    SettingsCardTitle(title)
    Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
    Text(
        description,
        color = colors.textSecondary,
        fontSize = EssenciaTypeSizes.small,
    )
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
