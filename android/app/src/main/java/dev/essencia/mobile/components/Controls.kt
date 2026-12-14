package dev.essencia.mobile.components

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.material3.LocalTextStyle
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextOverflow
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
                // Highlight fill (ADR-0071): grey in Light, light fill
                // in Dark/ExtraDark — never a black block in Light.
                EssenciaButtonVariant.Primary -> colors.highlightFill
                else -> colors.surfaceRaised
            }
            val content = when (variant) {
                EssenciaButtonVariant.Execute -> colors.essentialYellowInk
                EssenciaButtonVariant.Primary -> colors.highlightInk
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

/** One segment of an [EssenciaButtonGroup]: label + tap action. */
data class EssenciaButtonGroupAction(
    val label: String,
    val enabled: Boolean = true,
    val onClick: () -> Unit,
)

/**
 * Enclosed segmented button group (2026-12-14, inspector actions):
 * a single pill-shaped element — `surface` fill + `1.dp`
 * `dividerStrong` hairline, `CircleShape` — holding its actions
 * side-by-side as equal-weight segments separated by hairline
 * dividers. Each segment keeps a 48.dp touch target and announces
 * its label as a button to TalkBack; pressed segments fill with
 * `dividerStrong` (immediate, no ripple bleed). Segments carry no
 * per-button horizontal padding beyond `sm`, so three short labels
 * fit a phone-width sheet where three padded [EssenciaButton]s
 * (lg padding each) would overflow.
 */
@Composable
fun EssenciaButtonGroup(
    actions: List<EssenciaButtonGroupAction>,
    modifier: Modifier = Modifier,
) {
    val colors = EssenciaTheme.colors
    Row(
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(CircleShape)
            .background(colors.surface)
            .border(1.dp, colors.dividerStrong, CircleShape),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        actions.forEachIndexed { index, action ->
            if (index > 0) {
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .heightIn(min = 24.dp)
                        .background(colors.dividerStrong),
                )
            }
            key(action.label) {
                val interaction = remember { MutableInteractionSource() }
                val pressed by interaction.collectIsPressedAsState()
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .semantics {
                            role = Role.Button
                            contentDescription = action.label
                        }
                        .clickable(
                            enabled = action.enabled,
                            interactionSource = interaction,
                            indication = null,
                            onClick = action.onClick,
                        )
                        .background(
                            if (pressed && action.enabled) {
                                colors.dividerStrong
                            } else {
                                Color.Transparent
                            },
                        )
                        .padding(horizontal = EssenciaSpacing.sm),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = action.label,
                        color = if (action.enabled) {
                            colors.textPrimary
                        } else {
                            colors.textMuted
                        },
                        fontSize = EssenciaTypeSizes.body,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** Selectable pill chip (pack picker, filters). Min 48.dp tall by
 *  default. [compact] renders the slimmer filter-pill form (32.dp visual
 *  height, tighter padding, small text) used by the Library / For You
 *  filter rows (ADR-0018): the visual pill centers inside a transparent
 *  44.dp hit area (maintainer-directed shorter filter bar, 2026-12-14 —
 *  a recorded exception to the 48.dp floor for these dense rows, whose
 *  sm horizontal separation keeps adjacent targets distinct). */
@Composable
fun EssenciaPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    compact: Boolean = false,
    // Optional count rendered raised after the label, exponent-
    // style (official Nothing filter pills, 2026-12-14): smaller
    // and superscript, no parentheses.
    count: Int? = null,
) {
    val colors = EssenciaTheme.colors
    // Press feedback (essencia-design-eng): subtle scale on the
    // custom pressable, same frame as the finger, 120ms strong
    // ease-out; released springs back. Rest state is unchanged.
    // (Dock tabs and capture surfaces are deliberately excluded —
    // finished designs, maintainer call 2026-12-14.)
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed && enabled) 0.97f else 1f,
        animationSpec = tween(120, easing = CubicBezierEasing(0.23f, 1f, 0.32f, 1f)),
        label = "pillPressScale",
    )
    val pressModifier = Modifier.graphicsLayer {
        scaleX = pressScale
        scaleY = pressScale
    }
    val content: @Composable () -> Unit = {
        Box(
            modifier = Modifier.padding(
                horizontal = if (compact) EssenciaSpacing.md else EssenciaSpacing.lg,
                vertical = if (compact) EssenciaSpacing.xs else EssenciaSpacing.md,
            ),
            contentAlignment = Alignment.Center,
        ) {
            val pillFontSize =
                if (compact) EssenciaTypeSizes.small else EssenciaTypeSizes.body
            Text(
                text = buildAnnotatedString {
                    append(label)
                    if (count != null) {
                        append(" ")
                        withStyle(
                            SpanStyle(
                                fontSize = pillFontSize * 0.7f,
                                baselineShift = BaselineShift.Superscript,
                            ),
                        ) {
                            append(count.toString())
                        }
                    }
                },
                color = if (selected) colors.highlightInk else colors.textPrimary,
                fontSize = pillFontSize,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
    if (compact) {
        Box(
            modifier = modifier
                .heightIn(min = 44.dp)
                .clip(CircleShape)
                .semantics {
                    role = Role.Button
                    // Announce the selected state to TalkBack
                    // (ADR-0080 accessibility pass).
                    this.selected = selected
                }
                .then(pressModifier)
                .clickable(
                    enabled = enabled,
                    interactionSource = interaction,
                    onClick = onClick,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                shape = CircleShape,
                color = if (selected) colors.highlightFill else colors.surfaceRaised,
                modifier = Modifier.heightIn(min = 32.dp),
                content = content,
            )
        }
    } else {
        Surface(
            shape = CircleShape,
            color = if (selected) colors.highlightFill else colors.surfaceRaised,
            modifier = modifier
                .clip(CircleShape)
                .heightIn(min = 48.dp)
                .semantics {
                    role = Role.Button
                    // Announce the selected state to TalkBack
                    // (ADR-0080 accessibility pass).
                    this.selected = selected
                }
                .then(pressModifier)
                .clickable(
                    enabled = enabled,
                    interactionSource = interaction,
                    onClick = onClick,
                ),
            content = content,
        )
    }
}

/** Token-styled text field: 6.dp radius, surface fill, hairline border.
 *  The optional color overrides exist for fields that live inside a
 *  container providing its own chrome (e.g. the search dock input,
 *  ADR-0016): pass the container's fill for [containerColor] and the
 *  same fill for both border colors to blend borderless into it. Null
 *  keeps the standard token colors above. */
@Composable
fun EssenciaTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    label: String? = null,
    enabled: Boolean = true,
    singleLine: Boolean = false,
    containerColor: Color? = null,
    focusedBorderColor: Color? = null,
    unfocusedBorderColor: Color? = null,
    // Selection overrides (ADR-0054): null keeps the token defaults
    // (textPrimary handle / essentialYellowSurface background) —
    // the Material purple/blue defaults are never used.
    selectionHandleColor: Color? = null,
    selectionBackgroundColor: Color? = null,
    // Ink overrides for fields inside a filled container whose
    // chrome is not a theme surface (composer yellow bar,
    // ADR-0094): typed text, cursor, selection handle, and
    // placeholder. Null keeps the token defaults.
    textColor: Color? = null,
    placeholderColor: Color? = null,
) {
    val colors = EssenciaTheme.colors
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier.heightIn(min = 48.dp),
        enabled = enabled,
        singleLine = singleLine,
        shape = RoundedCornerShape(EssenciaRadius.small),
        // Single-line fields ellipsize the placeholder instead of wrapping
        // it: wrapping would grow the field (and any dock/bar hosting it)
        // by a line when the input is empty vs. typed into.
        placeholder = {
            // Same baseline as typed text (ADR-0063): the field's
            // inner text trims line-height/font padding, but a bare
            // Text keeps them, dropping the placeholder ~2dp below
            // where typed glyphs sit. Mirror the inner trim here.
            Text(
                placeholder,
                color = placeholderColor ?: colors.textSecondary,
                style = LocalTextStyle.current.copy(
                    platformStyle = PlatformTextStyle(
                        includeFontPadding = false,
                    ),
                    lineHeightStyle = LineHeightStyle(
                        LineHeightStyle.Alignment.Proportional,
                        LineHeightStyle.Trim.Both,
                    ),
                ),
                maxLines = if (singleLine) 1 else Int.MAX_VALUE,
                overflow = TextOverflow.Ellipsis,
            )
        },
        label = label?.let { { Text(it) } },
        colors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = containerColor ?: colors.surface,
            unfocusedContainerColor = containerColor ?: colors.surface,
            disabledContainerColor = containerColor ?: colors.surfaceRaised,
            // Root rule (2026-12-14): no blue focus anywhere — the
            // default focused border is the neutral strong hairline,
            // never the parity-only `focusRing` token. Fields inside
            // filled containers pass that fill for every state.
            focusedBorderColor = focusedBorderColor ?: colors.dividerStrong,
            unfocusedBorderColor = unfocusedBorderColor ?: colors.dividerSubtle,
            disabledBorderColor = unfocusedBorderColor ?: colors.dividerSubtle,
            cursorColor = textColor ?: colors.textPrimary,
            focusedTextColor = textColor ?: colors.textPrimary,
            unfocusedTextColor = textColor ?: colors.textPrimary,
            focusedLabelColor = colors.textSecondary,
            unfocusedLabelColor = colors.textSecondary,
            selectionColors = TextSelectionColors(
                handleColor = selectionHandleColor ?: textColor ?: colors.textPrimary,
                backgroundColor = selectionBackgroundColor
                    ?: colors.essentialYellowSurface,
            ),
        ),
    )
}

/**
 * Flat monochrome switch (docs/COMPONENTS.md §3): inversion track when on,
 * raised track + hairline when off, 48.dp touch target, no ripple bleed.
 */
@Composable
fun EssenciaSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentDescription: String? = null,
) {
    val colors = EssenciaTheme.colors
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .size(width = 48.dp, height = 48.dp)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                indication = null,
                interactionSource = interaction,
            ) { onCheckedChange(!checked) }
            .semantics {
                if (contentDescription != null) {
                    this.contentDescription = contentDescription
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(width = 44.dp, height = 24.dp)
                .clip(CircleShape)
                .background(if (checked) colors.highlightFill else colors.surfaceRaised)
                .border(1.dp, colors.dividerStrong, CircleShape),
            contentAlignment = if (checked) Alignment.CenterEnd else Alignment.CenterStart,
        ) {
            Box(
                modifier = Modifier
                    .padding(horizontal = EssenciaSpacing.xs)
                    .size(18.dp)
                    .clip(CircleShape)
                    .background(if (checked) colors.background else colors.textMuted),
            )
        }
    }
}

/** Row of pill chips; keeps 4.dp-grid breathing room between items.
 *  Content runs in [RowScope] so callers can weight pills to equal
 *  widths (Settings theme modes, ADR-0029). */
@Composable
fun EssenciaPillRow(
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        content = { content() },
    )
}
