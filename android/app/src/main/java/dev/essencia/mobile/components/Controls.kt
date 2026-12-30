package dev.essencia.mobile.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.material3.LocalTextStyle
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.VisualTransformation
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
    // Tiered haptics + shared press scale (2026-12-24 interactions handout):
    // one interaction source drives the 0.97 compression and the haptic tier
    // fires right before the action. Execute confirms, Destructive rejects,
    // everything else taps.
    val haptics = rememberEssenciaHaptics()
    val interaction = remember { MutableInteractionSource() }
    val hapticTier = when (variant) {
        EssenciaButtonVariant.Execute -> EssenciaHaptic.Confirm
        EssenciaButtonVariant.Destructive -> EssenciaHaptic.Reject
        EssenciaButtonVariant.Primary,
        EssenciaButtonVariant.Secondary,
        EssenciaButtonVariant.Ghost,
        -> EssenciaHaptic.Tap
    }
    val handleClick = {
        haptics.perform(hapticTier)
        onClick()
    }
    val buttonModifier = modifier
        .heightIn(min = 48.dp)
        .essenciaPressScale(interaction, enabled = enabled)
    when (variant) {
        EssenciaButtonVariant.Ghost -> TextButton(
            onClick = handleClick,
            modifier = buttonModifier,
            enabled = enabled,
            interactionSource = interaction,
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
            // Labels never wrap (2026-12-15 device verdict: "Use
            // Standard" / "Standard selected" grew a second line in
            // the half-width pack row). One line, ellipsis if the
            // surface is too narrow for the copy.
            Text(
                label,
                fontSize = EssenciaTypeSizes.body,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        EssenciaButtonVariant.Destructive -> Button(
            onClick = handleClick,
            modifier = buttonModifier,
            enabled = enabled,
            interactionSource = interaction,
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
            // Labels never wrap (2026-12-15 device verdict: "Use
            // Standard" / "Standard selected" grew a second line in
            // the half-width pack row). One line, ellipsis if the
            // surface is too narrow for the copy.
            Text(
                label,
                fontSize = EssenciaTypeSizes.body,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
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
                onClick = handleClick,
                modifier = buttonModifier,
                enabled = enabled,
                interactionSource = interaction,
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
                // Labels never wrap (2026-12-15 device verdict: "Use
            // Standard" / "Standard selected" grew a second line in
            // the half-width pack row). One line, ellipsis if the
            // surface is too narrow for the copy.
            Text(
                label,
                fontSize = EssenciaTypeSizes.body,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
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
 *  sm horizontal separation keeps adjacent targets distinct).
 *  [tightHeight] (compact only) omits the outer 44.dp envelope so the
 *  pill's outer height equals its visual 32.dp height — for dense
 *  wrapping FlowRow grids where sm x sm spacing must read 1:1; default
 *  callers keep the 44.dp touch envelope (ADR-0018). */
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
    // Set true inside modal sheets (surfaceRaised container) so
    // unselected pills stay distinct with a hairline border.
    onSheet: Boolean = false,
    // Compact-only: drop the outer 44.dp hit envelope so wrapped
    // grid pills are exactly their visual 32.dp height (1:1 with
    // sm spacing). Default false preserves the 44.dp envelope.
    tightHeight: Boolean = false,
    // Optional hold action (2026-12-30 marker-labeling handout): a
    // non-null value upgrades the touch handling to combinedClickable
    // and confirms with the Confirm detent when the hold fires; null
    // keeps the exact previous click-only behavior for every caller.
    onLongClick: (() -> Unit)? = null,
) {
    val colors = EssenciaTheme.colors
    // Press feedback (essencia-design-eng): subtle scale on the
    // custom pressable, same frame as the finger, 120ms strong
    // ease-out; released springs back. Rest state is unchanged.
    // (Dock tabs and capture surfaces are deliberately excluded —
    // finished designs, maintainer call 2026-12-14.) The shared
    // [essenciaPressScale] + a light Tick detent (2026-12-24
    // interactions handout) replace the inline scale block.
    val haptics = rememberEssenciaHaptics()
    val interaction = remember { MutableInteractionSource() }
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
                .then(if (tightHeight) Modifier else Modifier.heightIn(min = 44.dp))
                .clip(CircleShape)
                .semantics {
                    role = Role.Button
                    // Announce the selected state to TalkBack
                    // (ADR-0080 accessibility pass).
                    this.selected = selected
                }
                .essenciaPressScale(interaction, enabled = enabled)
                .essenciaPillClickable(
                    enabled = enabled,
                    interaction = interaction,
                    performTap = { haptics.perform(EssenciaHaptic.Tick) },
                    performHold = { haptics.perform(EssenciaHaptic.Confirm) },
                    onClick = onClick,
                    onLongClick = onLongClick,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                shape = CircleShape,
                color = if (selected) {
                    colors.highlightFill
                } else if (onSheet) {
                    colors.surface
                } else {
                    colors.surfaceRaised
                },
                border = if (!selected && onSheet) {
                    BorderStroke(1.dp, colors.dividerStrong)
                } else {
                    null
                },
                modifier = Modifier.heightIn(min = 32.dp),
                content = content,
            )
        }
    } else {
        Surface(
            shape = CircleShape,
            color = if (selected) {
                colors.highlightFill
            } else if (onSheet) {
                colors.surface
            } else {
                colors.surfaceRaised
            },
            border = if (!selected && onSheet) {
                BorderStroke(1.dp, colors.dividerStrong)
            } else {
                null
            },
            modifier = modifier
                .clip(CircleShape)
                .heightIn(min = 48.dp)
                .semantics {
                    role = Role.Button
                    // Announce the selected state to TalkBack
                    // (ADR-0080 accessibility pass).
                    this.selected = selected
                }
                .essenciaPressScale(interaction, enabled = enabled)
                .essenciaPillClickable(
                    enabled = enabled,
                    interaction = interaction,
                    performTap = { haptics.perform(EssenciaHaptic.Tick) },
                    performHold = { haptics.perform(EssenciaHaptic.Confirm) },
                    onClick = onClick,
                    onLongClick = onLongClick,
                ),
            content = content,
        )
    }
}

/** Click + optional long-press wiring for [EssenciaPill] (2026-12-30
 *  marker-labeling handout): a plain tap keeps the light Tick detent;
 *  a non-null [onLongClick] upgrades the touch handling to
 *  combinedClickable and fires the Confirm detent when the hold
 *  triggers. Callers that pass no [onLongClick] keep the exact
 *  previous click-only behavior. */
private fun Modifier.essenciaPillClickable(
    enabled: Boolean,
    interaction: MutableInteractionSource,
    performTap: () -> Unit,
    performHold: () -> Unit,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?,
): Modifier = this.then(
    if (onLongClick != null) {
        Modifier.combinedClickable(
            enabled = enabled,
            interactionSource = interaction,
            onLongClick = {
                performHold()
                onLongClick()
            },
            onClick = {
                performTap()
                onClick()
            },
        )
    } else {
        Modifier.clickable(
            enabled = enabled,
            interactionSource = interaction,
            onClick = {
                performTap()
                onClick()
            },
        )
    },
)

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
    // IME wiring (ADR-0051 amendment, 2026-12-21): defaulted so
    // every existing caller is untouched; the composer passes the
    // Send action. Auto-focus rides on Modifier.focusRequester at
    // the call site — the M3 field exposes no focusRequester param.
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    visualTransformation: VisualTransformation = VisualTransformation.None,
) {
    val colors = EssenciaTheme.colors
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier.heightIn(min = 48.dp),
        enabled = enabled,
        singleLine = singleLine,
        visualTransformation = visualTransformation,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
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
            // Explicit disabled ink (ADR-0051 amendment, 2026-12-21):
            // the Material default fades to muted grey, which reads as
            // broken on filled containers (composer yellow bar keeps
            // dark ink while busy). Mirror the enabled ink colors.
            disabledTextColor = textColor ?: colors.textPrimary,
            disabledPlaceholderColor = placeholderColor ?: colors.textSecondary,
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
    val haptics = rememberEssenciaHaptics()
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
            ) {
                // Tiered snap (2026-12-24 interactions handout): the
                // direction-specific constant fires before the change.
                val next = !checked
                haptics.perform(
                    if (next) EssenciaHaptic.ToggleOn else EssenciaHaptic.ToggleOff,
                )
                onCheckedChange(next)
            }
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
                // Compression stays on the inner track: the 48.dp outer
                // touch target never moves.
                .essenciaPressScale(interaction, enabled = enabled, pressedScale = 0.95f)
                .clip(CircleShape)
                .background(if (checked) colors.highlightFill else colors.surfaceRaised)
                .then(
                    if (!checked) {
                        Modifier.border(1.dp, colors.dividerStrong, CircleShape)
                    } else {
                        Modifier
                    },
                ),
            contentAlignment = if (checked) Alignment.CenterEnd else Alignment.CenterStart,
        ) {
            Box(
                modifier = Modifier
                    .padding(horizontal = 3.dp)
                    .size(18.dp)
                    .clip(CircleShape)
                    .background(if (checked) colors.background else colors.textMuted),
            )
        }
    }
}
