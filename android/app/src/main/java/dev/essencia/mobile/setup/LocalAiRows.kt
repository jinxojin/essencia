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
 *  name + mono meta (+ optional subline) behind one full-width tap
 *  target that opens the picker sheet. Raised surface + 1.dp hairline,
 *  trailing chevron matching the Settings menu rows. The clip runs
 *  before the background so the raised fill and ripple stay inside
 *  the rounded border (square-corner artifact fix). */
@Composable
internal fun ModelSelectorBox(
    name: String,
    meta: String,
    contentDescription: String,
    onClick: () -> Unit,
    subline: String? = null,
) {
    val colors = EssenciaTheme.colors
    val shape = RoundedCornerShape(EssenciaRadius.medium)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(shape)
            .background(colors.surfaceRaised, shape)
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
        Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
        Icon(
            painter = painterResource(dev.essencia.mobile.R.drawable.ic_chevron_right),
            contentDescription = null,
            tint = colors.textMuted,
            modifier = Modifier.size(EssenciaSpacing.lg),
        )
    }
}

/** Pure-selection option row for the picker sheets (2026-12-23): name
 *  + mono meta left, the whole row taps to select. Zero trailing
 *  icons and zero buttons — the active choice reads through the
 *  raised surface + primary border; deletions live in Manage model
 *  files, downloads are tap-to-select-and-download. */
@Composable
internal fun ModelOptionRow(
    name: String,
    meta: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    val shape = RoundedCornerShape(EssenciaRadius.medium)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(shape)
            .background(if (selected) colors.surfaceRaised else colors.surface, shape)
            .border(
                width = 1.dp,
                color = if (selected) colors.textPrimary else colors.dividerSubtle,
                shape = shape,
            )
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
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

/** Managed model file row for the Manage model files list
 *  (2026-12-23): name + mono meta left, quiet 48dp delete icon right
 *  (two-tier sheet for GGUF/.bin, direct confirm for built-ins and
 *  LiteRT imports). */
@Composable
internal fun ManagedModelFileRow(
    name: String,
    meta: String,
    onRemove: () -> Unit,
    deleteDescription: String = "Delete $name",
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
}