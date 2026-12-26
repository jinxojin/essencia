package dev.essencia.mobile.setup

import androidx.compose.foundation.layout.Column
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
import dev.essencia.mobile.components.AdwButton
import dev.essencia.mobile.components.AdwRowContainer
import dev.essencia.mobile.components.AdwSegmentedRow
import dev.essencia.mobile.components.AdwSwitchRow
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaChevronToggle
import dev.essencia.mobile.components.EssenciaDivider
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

    Column {
        AdwRowContainer {
            SettingsCardTitle("Extra instructions")
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaTextField(
                value = config.extraInstructions,
                onValueChange = { raw ->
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
        }
        EssenciaDivider()
        EngineChoiceRow(
            title = "Context size",
            description = "Auto = 4,096 tokens",
            options = EngineConfig.CONTEXT_OPTIONS,
            labels = listOf("Auto", "8,192", "16,384"),
            selected = config.contextTokens,
            onSelect = { apply(config.copy(contextTokens = it)) },
        )
        EssenciaDivider()
        EngineChoiceRow(
            title = "Reply length",
            description = "Auto = 1,024 tokens",
            options = EngineConfig.MAX_TOKEN_OPTIONS,
            labels = listOf("512", "Auto", "2,048"),
            selected = config.maxTokens,
            onSelect = { apply(config.copy(maxTokens = it)) },
        )
        EssenciaDivider()
        val reasoningAllowed = remember(activeConfigKey) {
            ModelRegistry(context).isReasoningAllowed()
        }
        if (!reasoningAllowed) {
            AdwRowContainer {
                SettingsCardTitle("Reasoning")
                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                Text(
                    "Disabled for Lite (0.8B).",
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.small,
                )
            }
        } else {
            AdwSwitchRow(
                title = "Reasoning",
                subtitle = "Uses more battery and latency.",
                checked = config.enableReasoning,
                onCheckedChange = { enabled ->
                    apply(config.copy(enableReasoning = enabled))
                },
            )
        }
        EssenciaDivider()
        EngineChoiceRow(
            title = "Temperature",
            options = EngineConfig.TEMPERATURE_OPTIONS,
            labels = listOf("0.1", "0.3", "0.6"),
            selected = config.temperature,
            onSelect = { apply(config.copy(temperature = it)) },
        )
        if (config != EngineConfig()) {
            EssenciaDivider()
            AdwRowContainer {
                AdwButton(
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
    description: String = "",
    options: List<T>,
    labels: List<String>,
    selected: T,
    onSelect: (T) -> Unit,
) {
    val selectedIndex = options.indexOf(selected).coerceAtLeast(0)
    val resolvedLabels = options.mapIndexed { index, option ->
        labels.getOrElse(index) { option.toString() }
    }
    AdwSegmentedRow(
        title = title,
        subtitle = description.takeIf { it.isNotBlank() },
        options = resolvedLabels,
        selectedIndex = selectedIndex,
        onSelect = { index -> onSelect(options[index]) },
    )
}
