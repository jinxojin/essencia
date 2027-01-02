package dev.essencia.mobile.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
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
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.essencia.mobile.theme.EssenciaIcons
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import dev.essencia.mobile.theme.UiIcon

/** Shared GNOME HIG / Libadwaita geometry constants matching Desktop `adw.rs`. */
val ADW_CARD_RADIUS: Dp = 12.dp
val ADW_CONTROL_RADIUS: Dp = 8.dp
val ADW_INNER_RADIUS: Dp = 6.dp
val ADW_HEADER_HEIGHT: Dp = 52.dp
val ADW_ROW_PAD_H: Dp = EssenciaSpacing.md
val ADW_ROW_PAD_V: Dp = EssenciaSpacing.smd
val ADW_BUTTON_RADIUS: Dp = 10.dp

/**
 * Fixed 52.dp top header bar styled flat against `background` with a
 * full-width 1.dp divider underneath.
 */
@Composable
fun AdwHeaderBar(
    title: String,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    horizontalPadding: Dp = 0.dp,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    val colors = EssenciaTheme.colors
    Column(modifier = modifier.fillMaxWidth().background(colors.background)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(ADW_HEADER_HEIGHT)
                .padding(horizontal = horizontalPadding),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onBack != null) {
                AdwIconButton(
                    icon = UiIcon.ArrowBack,
                    contentDescription = "Back",
                    onClick = onBack,
                )
                Spacer(modifier = Modifier.width(EssenciaSpacing.xs))
            }
            Text(
                text = title,
                color = colors.textDisplay,
                fontSize = EssenciaTypeSizes.md,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (trailing != null) {
                Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                trailing()
            }
        }
        EssenciaDivider()
    }
}

/**
 * Rounded 12.dp boxed list card with zero outer padding so full-bleed
 * row ripples clip cleanly to the card corners.
 */
@Composable
fun AdwBoxedList(
    modifier: Modifier = Modifier,
    borderColor: Color? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = EssenciaTheme.colors
    val shape = RoundedCornerShape(ADW_CARD_RADIUS)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surface, shape)
            .border(1.dp, borderColor ?: colors.dividerSubtle, shape),
        content = content,
    )
}

/**
 * Preferences group: sentence-case heading outside above a boxed list,
 * optional muted description, and optional header suffix (such as a status chip).
 */
@Composable
fun AdwPreferencesGroup(
    title: String,
    modifier: Modifier = Modifier,
    description: String? = null,
    headerTrailing: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = EssenciaTheme.colors
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = EssenciaSpacing.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.small,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (headerTrailing != null) {
                Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                headerTrailing()
            }
        }
        if (!description.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = description,
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.caption,
                modifier = Modifier.padding(horizontal = EssenciaSpacing.xs),
            )
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        AdwBoxedList(content = content)
    }
}

/** Uniformly padded container for custom inline content inside an [AdwBoxedList]. */
@Composable
fun AdwRowContainer(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = ADW_ROW_PAD_H, vertical = ADW_ROW_PAD_V),
        content = content,
    )
}

/** Standard boxed-list row with optional leading/trailing slots and full-bleed tap target. */
@Composable
fun AdwActionRow(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null,
) {
    val colors = EssenciaTheme.colors
    val rowModifier = modifier
        .fillMaxWidth()
        .heightIn(min = 52.dp)
        .let { base ->
            if (onClick != null) {
                base.clickable(enabled = enabled, onClick = onClick)
            } else {
                base
            }
        }
        .padding(horizontal = ADW_ROW_PAD_H, vertical = ADW_ROW_PAD_V)
    Row(
        modifier = rowModifier,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leading != null) {
            leading()
            Spacer(modifier = Modifier.width(EssenciaSpacing.smd))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = if (enabled) colors.textPrimary else colors.textMuted,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.small,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (trailing != null) {
            Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
            trailing()
        }
    }
}

/** Drill-down or picker row with optional leading icon, tabular-mono value, and chevron. */
@Composable
fun AdwNavigationRow(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    icon: UiIcon? = null,
    value: String? = null,
    enabled: Boolean = true,
) {
    val colors = EssenciaTheme.colors
    AdwActionRow(
        title = title,
        subtitle = subtitle,
        enabled = enabled,
        onClick = onClick,
        modifier = modifier.semantics { contentDescription = title },
        leading = if (icon != null) {
            {
                Icon(
                    painter = EssenciaIcons.painter(icon),
                    contentDescription = null,
                    tint = if (enabled) colors.textSecondary else colors.textMuted,
                    modifier = Modifier.size(20.dp),
                )
            }
        } else {
            null
        },
        trailing = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (!value.isNullOrBlank()) {
                    Text(
                        text = value,
                        color = colors.textSecondary,
                        fontSize = EssenciaTypeSizes.small,
                        fontFamily = FontFamily.Monospace,
                        style = TextStyle(fontFeatureSettings = "tnum"),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(modifier = Modifier.width(EssenciaSpacing.xs))
                }
                Icon(
                    painter = EssenciaIcons.painter(UiIcon.ChevronRight),
                    contentDescription = null,
                    tint = colors.textMuted,
                    modifier = Modifier.size(18.dp),
                )
            }
        },
    )
}

/** Boxed-list row hosting the canonical animated [EssenciaSwitch]. */
@Composable
fun AdwSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    enabled: Boolean = true,
) {
    AdwActionRow(
        title = title,
        subtitle = subtitle,
        enabled = enabled,
        modifier = modifier,
        trailing = {
            EssenciaSwitch(
                checked = checked,
                enabled = enabled,
                contentDescription = title,
                onCheckedChange = onCheckedChange,
            )
        },
    )
}

/** Recessed equal-width segmented control matching Desktop's `toggle_group`. */
@Composable
fun AdwToggleGroup(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = EssenciaTheme.colors
    val haptics = rememberEssenciaHaptics()
    val trackShape = RoundedCornerShape(ADW_CONTROL_RADIUS)
    val itemShape = RoundedCornerShape(ADW_INNER_RADIUS)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(trackShape)
            .background(colors.surfaceRaised, trackShape)
            .border(1.dp, colors.dividerSubtle, trackShape)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        options.forEachIndexed { index, label ->
            val isSelected = index == selectedIndex
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 36.dp)
                    .clip(itemShape)
                    .background(
                        if (isSelected) colors.highlightFill else Color.Transparent,
                        itemShape,
                    )
                    .semantics {
                        role = Role.Button
                        selected = isSelected
                    }
                    .clickable(
                        enabled = enabled && !isSelected,
                        onClick = {
                            haptics.perform(EssenciaHaptic.Tick)
                            onSelect(index)
                        },
                    )
                    .padding(horizontal = EssenciaSpacing.sm, vertical = EssenciaSpacing.xs),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    color = when {
                        !enabled -> colors.textMuted
                        isSelected -> colors.highlightInk
                        else -> colors.textSecondary
                    },
                    fontSize = EssenciaTypeSizes.small,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** Label + optional subtitle stacked above a full-width [AdwToggleGroup]. */
@Composable
fun AdwSegmentedRow(
    title: String,
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    enabled: Boolean = true,
) {
    val colors = EssenciaTheme.colors
    AdwRowContainer(modifier = modifier) {
        Text(
            text = title,
            color = if (enabled) colors.textPrimary else colors.textMuted,
            fontSize = EssenciaTypeSizes.body,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (!subtitle.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = subtitle,
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        AdwToggleGroup(
            options = options,
            selectedIndex = selectedIndex,
            onSelect = onSelect,
            enabled = enabled,
        )
    }
}

/** Muted caption label stacked over a selectable body or tabular-mono value. */
@Composable
fun AdwPropertyRow(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    mono: Boolean = false,
    trailing: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null,
) {
    val colors = EssenciaTheme.colors
    val rowModifier = modifier
        .fillMaxWidth()
        .heightIn(min = 52.dp)
        .let { base ->
            if (onClick != null) base.clickable(onClick = onClick) else base
        }
        .padding(horizontal = ADW_ROW_PAD_H, vertical = ADW_ROW_PAD_V)
    Row(
        modifier = rowModifier,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                color = colors.textMuted,
                fontSize = EssenciaTypeSizes.caption,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(2.dp))
            SelectionContainer {
                Text(
                    text = value,
                    color = colors.textPrimary,
                    fontSize = if (mono) EssenciaTypeSizes.small else EssenciaTypeSizes.body,
                    fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
                    style = if (mono) TextStyle(fontFeatureSettings = "tnum") else TextStyle.Default,
                )
            }
        }
        if (trailing != null) {
            Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
            trailing()
        }
    }
}

/** Collapsible row revealing recessed child rows inside the same [AdwBoxedList]. */
@Composable
fun AdwExpanderRow(
    title: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    trailingValue: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = EssenciaTheme.colors
    Column(modifier = modifier.fillMaxWidth()) {
        AdwActionRow(
            title = title,
            subtitle = subtitle,
            onClick = onToggle,
            trailing = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (!trailingValue.isNullOrBlank()) {
                        Text(
                            text = trailingValue,
                            color = colors.textSecondary,
                            fontSize = EssenciaTypeSizes.small,
                            fontFamily = FontFamily.Monospace,
                            style = TextStyle(fontFeatureSettings = "tnum"),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(modifier = Modifier.width(EssenciaSpacing.xs))
                    }
                    Icon(
                        painter = EssenciaIcons.painter(
                            if (expanded) UiIcon.ChevronDown else UiIcon.ChevronRight,
                        ),
                        contentDescription = if (expanded) "Collapse $title" else "Expand $title",
                        tint = colors.textMuted,
                        modifier = Modifier.size(18.dp),
                    )
                }
            },
        )
        AnimatedVisibility(
            visible = expanded,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.surfaceRaised),
            ) {
                EssenciaDivider()
                content()
            }
        }
    }
}

/** Centered empty-state row with animated Pica mascot inside an [AdwBoxedList]. */
@Composable
fun AdwStatusRow(
    pose: PicaMascotPose,
    title: String,
    body: String,
    modifier: Modifier = Modifier,
) {
    val colors = EssenciaTheme.colors
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = ADW_ROW_PAD_H, vertical = EssenciaSpacing.lg),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        PicaMascot(pose = pose)
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        Text(
            text = title,
            color = colors.textPrimary,
            fontSize = EssenciaTypeSizes.body,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        Text(
            text = body,
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.small,
            textAlign = TextAlign.Center,
        )
    }
}

/** Rounded-rectangle 10.dp Libadwaita button using Essencia's button semantics and haptics. */
@Composable
fun AdwButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    variant: EssenciaButtonVariant = EssenciaButtonVariant.Secondary,
    enabled: Boolean = true,
) {
    val colors = EssenciaTheme.colors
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
    val shape = RoundedCornerShape(ADW_BUTTON_RADIUS)
    val buttonModifier = modifier
        .heightIn(min = 44.dp)
        .essenciaPressScale(interaction, enabled = enabled)

    when (variant) {
        EssenciaButtonVariant.Ghost -> TextButton(
            onClick = handleClick,
            modifier = buttonModifier,
            enabled = enabled,
            interactionSource = interaction,
            shape = shape,
            contentPadding = PaddingValues(
                horizontal = EssenciaSpacing.md,
                vertical = EssenciaSpacing.sm,
            ),
            colors = ButtonDefaults.textButtonColors(
                containerColor = Color.Transparent,
                contentColor = colors.textPrimary,
                disabledContainerColor = Color.Transparent,
                disabledContentColor = colors.textMuted,
            ),
        ) {
            Text(
                text = label,
                fontSize = EssenciaTypeSizes.small,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        EssenciaButtonVariant.Destructive -> Button(
            onClick = handleClick,
            modifier = buttonModifier,
            enabled = enabled,
            interactionSource = interaction,
            shape = shape,
            border = BorderStroke(1.dp, colors.error),
            contentPadding = PaddingValues(
                horizontal = EssenciaSpacing.md,
                vertical = EssenciaSpacing.sm,
            ),
            colors = ButtonDefaults.buttonColors(
                containerColor = Color.Transparent,
                contentColor = colors.error,
                disabledContainerColor = Color.Transparent,
                disabledContentColor = colors.textMuted,
            ),
        ) {
            Text(
                text = label,
                fontSize = EssenciaTypeSizes.small,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        EssenciaButtonVariant.Execute,
        EssenciaButtonVariant.Primary,
        EssenciaButtonVariant.Secondary,
        -> {
            val container = when (variant) {
                EssenciaButtonVariant.Execute -> colors.essentialYellow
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
                shape = shape,
                border = if (variant == EssenciaButtonVariant.Secondary) {
                    BorderStroke(1.dp, colors.dividerStrong)
                } else {
                    null
                },
                contentPadding = PaddingValues(
                    horizontal = EssenciaSpacing.md,
                    vertical = EssenciaSpacing.sm,
                ),
                colors = ButtonDefaults.buttonColors(
                    containerColor = container,
                    contentColor = content,
                    disabledContainerColor = colors.surfaceRaised,
                    disabledContentColor = colors.textMuted,
                ),
            ) {
                Text(
                    text = label,
                    fontSize = EssenciaTypeSizes.small,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** Rounded-rectangle 10.dp split action button with main tap segment and chevron options trigger. */
@Composable
fun AdwSplitButton(
    label: String,
    onClick: () -> Unit,
    onOptionsClick: () -> Unit,
    optionsContentDescription: String,
    modifier: Modifier = Modifier,
    variant: EssenciaButtonVariant = EssenciaButtonVariant.Secondary,
    enabled: Boolean = true,
) {
    val colors = EssenciaTheme.colors
    val haptics = rememberEssenciaHaptics()
    val mainHaptic = when (variant) {
        EssenciaButtonVariant.Execute -> EssenciaHaptic.Confirm
        EssenciaButtonVariant.Destructive -> EssenciaHaptic.Reject
        EssenciaButtonVariant.Primary,
        EssenciaButtonVariant.Secondary,
        EssenciaButtonVariant.Ghost,
        -> EssenciaHaptic.Tap
    }
    val containerColor = if (!enabled) {
        if (variant == EssenciaButtonVariant.Ghost || variant == EssenciaButtonVariant.Destructive) {
            Color.Transparent
        } else {
            colors.surfaceRaised
        }
    } else {
        when (variant) {
            EssenciaButtonVariant.Execute -> colors.essentialYellow
            EssenciaButtonVariant.Primary -> colors.highlightFill
            EssenciaButtonVariant.Secondary -> colors.surfaceRaised
            EssenciaButtonVariant.Ghost,
            EssenciaButtonVariant.Destructive,
            -> Color.Transparent
        }
    }
    val contentColor = if (!enabled) {
        colors.textMuted
    } else {
        when (variant) {
            EssenciaButtonVariant.Execute -> colors.essentialYellowInk
            EssenciaButtonVariant.Primary -> colors.highlightInk
            EssenciaButtonVariant.Secondary,
            EssenciaButtonVariant.Ghost,
            -> colors.textPrimary
            EssenciaButtonVariant.Destructive -> colors.error
        }
    }
    val borderColor = when {
        variant == EssenciaButtonVariant.Secondary -> colors.dividerStrong
        variant == EssenciaButtonVariant.Destructive -> colors.error
        else -> null
    }
    val dividerColor = if (!enabled) {
        colors.dividerStrong
    } else {
        when (variant) {
            EssenciaButtonVariant.Execute -> colors.essentialYellowInk.copy(alpha = 0.24f)
            EssenciaButtonVariant.Primary -> colors.highlightInk.copy(alpha = 0.24f)
            EssenciaButtonVariant.Secondary,
            EssenciaButtonVariant.Ghost,
            -> colors.dividerStrong
            EssenciaButtonVariant.Destructive -> colors.error.copy(alpha = 0.32f)
        }
    }
    val shape = RoundedCornerShape(ADW_BUTTON_RADIUS)
    Row(
        modifier = modifier
            .heightIn(min = 48.dp)
            .height(IntrinsicSize.Min)
            .clip(shape)
            .background(containerColor, shape)
            .let { base ->
                if (borderColor != null) base.border(1.dp, borderColor, shape) else base
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .weight(1f, fill = true)
                .fillMaxHeight()
                .clickable(
                    enabled = enabled,
                    role = Role.Button,
                    onClick = {
                        haptics.perform(mainHaptic)
                        onClick()
                    },
                )
                .padding(horizontal = EssenciaSpacing.md),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                color = contentColor,
                fontSize = EssenciaTypeSizes.small,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Box(
            modifier = Modifier
                .width(1.dp)
                .fillMaxHeight()
                .background(dividerColor),
        )
        Box(
            modifier = Modifier
                .widthIn(min = 44.dp)
                .fillMaxHeight()
                .clickable(
                    enabled = enabled,
                    role = Role.Button,
                    onClick = {
                        haptics.perform(EssenciaHaptic.Tap)
                        onOptionsClick()
                    },
                )
                .semantics { contentDescription = optionsContentDescription },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = EssenciaIcons.painter(UiIcon.ChevronDown),
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/** Quiet rounded-8.dp icon button for header bars and inline actions (40.dp default). */
@Composable
fun AdwIconButton(
    icon: UiIcon,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    size: Dp = 40.dp,
) {
    val colors = EssenciaTheme.colors
    val shape = RoundedCornerShape(ADW_CONTROL_RADIUS)
    Box(
        modifier = modifier
            .size(size)
            .clip(shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = EssenciaIcons.painter(icon),
            contentDescription = null,
            tint = if (enabled) colors.textSecondary else colors.textMuted,
            modifier = Modifier.size(18.dp),
        )
    }
}

/** Compact 6.dp-radius status pill for optional group header suffixes. */
@Composable
fun AdwStatusChip(
    label: String,
    modifier: Modifier = Modifier,
    active: Boolean = false,
) {
    val colors = EssenciaTheme.colors
    val shape = RoundedCornerShape(ADW_INNER_RADIUS)
    Box(
        modifier = modifier
            .clip(shape)
            .background(
                if (active) colors.essentialYellowSurface else colors.surfaceRaised,
                shape,
            )
            .border(
                1.dp,
                if (active) colors.essentialYellow else colors.dividerSubtle,
                shape,
            )
            .padding(horizontal = EssenciaSpacing.sm, vertical = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (active) colors.essentialYellowText else colors.textSecondary,
            fontSize = EssenciaTypeSizes.caption,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
    }
}
