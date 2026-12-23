package dev.essencia.mobile.setup

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import dev.essencia.mobile.components.EssenciaProgressBar
import dev.essencia.mobile.theme.EssenciaRadius
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes

/** Collapsed selector box (2026-12-23 overhaul): the active model's
 *  name + mono meta behind one full-width tap target that opens the
 *  picker sheet. Raised surface + 1.dp hairline, trailing chevron
 *  matching the Settings menu rows. */
@Composable
internal fun ModelSelectorBox(
    name: String,
    meta: String,
    contentDescription: String,
    onClick: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    val shape = RoundedCornerShape(EssenciaRadius.medium)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .background(colors.surfaceRaised)
            .border(width = 1.dp, color = colors.dividerSubtle, shape = shape)
            .clickable(onClick = onClick)
            .semantics {
                role = Role.Button
                this.contentDescription = contentDescription
            }
            .padding(EssenciaSpacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                name,
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (meta.isNotEmpty()) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                Text(
                    meta,
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.caption,
                    fontFamily = FontFamily.Monospace,
                    style = TextStyle(fontFeatureSettings = "tnum"),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
        Icon(
            painter = painterResource(dev.essencia.mobile.R.drawable.ic_chevron_right),
            contentDescription = null,
            tint = colors.textMuted,
            modifier = Modifier.size(EssenciaSpacing.lg),
        )
    }
}

/** Unified option row for the picker sheets and the semantic-search
 *  card: name + mono meta (+ optional subline) left; installed rows
 *  select by tapping the whole row (no "Use" button) with an optional
 *  quiet delete icon and a flush-right checkmark when active; a row
 *  that is not installed shows one Secondary Download button. */
@Composable
internal fun ModelOptionRow(
    name: String,
    meta: String,
    subline: String? = null,
    installed: Boolean,
    selected: Boolean,
    actionEnabled: Boolean,
    onSelect: (() -> Unit)? = null,
    onDownload: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
    deleteDescription: String = "Delete $name",
) {
    val colors = EssenciaTheme.colors
    val rowModifier = if (installed && onSelect != null) {
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(enabled = actionEnabled, role = Role.Button) { onSelect() }
    } else {
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
    }
    Row(
        modifier = rowModifier,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                name,
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                meta,
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.caption,
                fontFamily = FontFamily.Monospace,
                style = TextStyle(fontFeatureSettings = "tnum"),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subline != null) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                Text(
                    subline,
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.caption,
                    fontFamily = FontFamily.Monospace,
                    style = TextStyle(fontFeatureSettings = "tnum"),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (installed) {
            if (onDelete != null) {
                // Quiet delete (48dp target, muted tint) — never a red
                // pill on a routine removal.
                Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                Box(
                    modifier = Modifier
                        .size(EssenciaSpacing.xxl)
                        .clip(CircleShape)
                        .clickable(enabled = actionEnabled, onClick = onDelete)
                        .semantics {
                            role = Role.Button
                            contentDescription = deleteDescription
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(dev.essencia.mobile.R.drawable.ic_delete),
                        contentDescription = null,
                        tint = colors.textMuted,
                        modifier = Modifier.size(EssenciaSpacing.lg),
                    )
                }
            }
            if (selected) {
                Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                Icon(
                    painter = painterResource(dev.essencia.mobile.R.drawable.ic_check),
                    contentDescription = "Active",
                    tint = colors.textPrimary,
                    modifier = Modifier.size(EssenciaSpacing.lg),
                )
            }
        } else if (onDownload != null) {
            Spacer(modifier = Modifier.width(EssenciaSpacing.md))
            EssenciaButton(
                label = "Download",
                variant = EssenciaButtonVariant.Secondary,
                enabled = actionEnabled,
                onClick = onDownload,
            )
        }
    }
}

/** Honest in-flight download chrome: named label + real percentage +
 *  progress hairline + Cancel. */
@Composable
internal fun DownloadProgressRow(
    label: String,
    progress: Float,
    onCancel: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            if (label.isBlank()) {
                "Downloading… ${(progress * 100).toInt()}%"
            } else {
                "Downloading $label · ${(progress * 100).toInt()}%"
            },
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.small,
            fontFamily = FontFamily.Monospace,
            style = TextStyle(fontFeatureSettings = "tnum"),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaProgressBar(progress = progress)
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaButton(
            label = "Cancel",
            modifier = Modifier.fillMaxWidth(),
            variant = EssenciaButtonVariant.Ghost,
            onClick = onCancel,
        )
    }
}

/** Imported-file row for the expandable list: name + mono meta left,
 *  quiet 48dp delete icon right (two-tier sheet for GGUF/.bin,
 *  direct remove for LiteRT imports). */
@Composable
internal fun ImportedFileRow(
    name: String,
    meta: String,
    onRemove: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                name,
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
            Text(
                meta,
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.caption,
                fontFamily = FontFamily.Monospace,
                style = TextStyle(fontFeatureSettings = "tnum"),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
        Box(
            modifier = Modifier
                .size(EssenciaSpacing.xxl)
                .clip(CircleShape)
                .clickable(onClick = onRemove)
                .semantics {
                    role = Role.Button
                    contentDescription = "Remove $name"
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(dev.essencia.mobile.R.drawable.ic_delete),
                contentDescription = null,
                tint = colors.textMuted,
                modifier = Modifier.size(EssenciaSpacing.lg),
            )
        }
    }
}