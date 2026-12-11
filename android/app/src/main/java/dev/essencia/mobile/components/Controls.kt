package dev.essencia.mobile.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.essencia.mobile.theme.EssenciaRadius
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes

/**
 * Button variants (docs/COMPONENTS.md §3, DESIGN_SYSTEM §0.1–0.2):
 * - [Execute] Essential Yellow fill — max 1 per screen/sheet/modal.
 * - [Primary] monochrome high-contrast fill for routine actions.
 * - [Secondary] raised surface + hairline border.
 * - [Ghost] transparent; soft actions incl. "Move to Trash".
 * - [Destructive] Signal Red outline — permanent delete / unpair only.
 */
enum class EssenciaButtonVariant {
    Execute,
    Primary,
    Secondary,
    Ghost,
    Destructive,
}

/** Pill button with a minimum 48.dp touch target. */
@Composable
fun EssenciaButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    variant: EssenciaButtonVariant = EssenciaButtonVariant.Primary,
    enabled: Boolean = true,
) {
    val colors = EssenciaTheme.colors
    val buttonModifier = modifier.heightIn(min = 48.dp)
    when (variant) {
        EssenciaButtonVariant.Ghost -> TextButton(
            onClick = onClick,
            modifier = buttonModifier,
            enabled = enabled,
            shape = CircleShape,
            contentPadding = PaddingValues(
                horizontal = EssenciaSpacing.lg,
                vertical = EssenciaSpacing.sm,
            ),
            // Truly transparent (docs/COMPONENTS.md §3): a solid
            // background-colored fill read as a heavy black pill on
            // cards and competed with Primary actions (ADR-0009 goldens).
            colors = ButtonDefaults.textButtonColors(
                containerColor = Color.Transparent,
                contentColor = colors.textPrimary,
                disabledContainerColor = Color.Transparent,
                disabledContentColor = colors.textMuted,
            ),
        ) {
            Text(label, fontSize = EssenciaTypeSizes.body)
        }

        EssenciaButtonVariant.Destructive -> Button(
            onClick = onClick,
            modifier = buttonModifier,
            enabled = enabled,
            shape = CircleShape,
            border = BorderStroke(1.dp, colors.error),
            contentPadding = PaddingValues(
                horizontal = EssenciaSpacing.lg,
                vertical = EssenciaSpacing.sm,
            ),
            colors = ButtonDefaults.buttonColors(
                containerColor = colors.background,
                contentColor = colors.error,
                disabledContainerColor = colors.background,
                disabledContentColor = colors.textMuted,
            ),
        ) {
            Text(label, fontSize = EssenciaTypeSizes.body)
        }

        EssenciaButtonVariant.Execute,
        EssenciaButtonVariant.Primary,
        EssenciaButtonVariant.Secondary -> {
            val container = when (variant) {
                EssenciaButtonVariant.Execute -> colors.essentialYellow
                EssenciaButtonVariant.Primary -> colors.textDisplay
                else -> colors.surfaceRaised
            }
            val content = when (variant) {
                EssenciaButtonVariant.Execute -> colors.essentialYellowInk
                EssenciaButtonVariant.Primary -> colors.background
                else -> colors.textPrimary
            }
            Button(
                onClick = onClick,
                modifier = buttonModifier,
                enabled = enabled,
                shape = CircleShape,
                border = if (variant == EssenciaButtonVariant.Secondary) {
                    BorderStroke(1.dp, colors.dividerStrong)
                } else {
                    null
                },
                contentPadding = PaddingValues(
                    horizontal = EssenciaSpacing.lg,
                    vertical = EssenciaSpacing.sm,
                ),
                colors = ButtonDefaults.buttonColors(
                    containerColor = container,
                    contentColor = content,
                    disabledContainerColor = colors.surfaceRaised,
                    disabledContentColor = colors.textMuted,
                ),
            ) {
                Text(label, fontSize = EssenciaTypeSizes.body)
            }
        }
    }
}

/** Selectable pill chip (pack picker, filters). Min 48.dp tall. */
@Composable
fun EssenciaPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = EssenciaTheme.colors
    Surface(
        shape = CircleShape,
        color = if (selected) colors.textDisplay else colors.surfaceRaised,
        modifier = modifier
            .clip(CircleShape)
            .heightIn(min = 48.dp)
            .semantics { role = Role.Button }
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        Box(
            modifier = Modifier.padding(
                horizontal = EssenciaSpacing.lg,
                vertical = EssenciaSpacing.md,
            ),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                color = if (selected) colors.background else colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
            )
        }
    }
}

/** Token-styled text field: 6.dp radius, surface fill, hairline border. */
@Composable
fun EssenciaTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    label: String? = null,
    enabled: Boolean = true,
    singleLine: Boolean = false,
) {
    val colors = EssenciaTheme.colors
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier.heightIn(min = 48.dp),
        enabled = enabled,
        singleLine = singleLine,
        shape = RoundedCornerShape(EssenciaRadius.small),
        placeholder = { Text(placeholder, color = colors.textMuted) },
        label = label?.let { { Text(it) } },
        colors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = colors.surface,
            unfocusedContainerColor = colors.surface,
            disabledContainerColor = colors.surfaceRaised,
            focusedBorderColor = colors.focusRing,
            unfocusedBorderColor = colors.dividerSubtle,
            disabledBorderColor = colors.dividerSubtle,
            cursorColor = colors.textPrimary,
            focusedTextColor = colors.textPrimary,
            unfocusedTextColor = colors.textPrimary,
            focusedLabelColor = colors.textSecondary,
            unfocusedLabelColor = colors.textMuted,
        ),
    )
}

/** Row of pill chips; keeps 4.dp-grid breathing room between items. */
@Composable
fun EssenciaPillRow(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        content = { content() },
    )
}
