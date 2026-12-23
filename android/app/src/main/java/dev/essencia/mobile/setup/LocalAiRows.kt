package dev.essencia.mobile.setup

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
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
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaProgressBar
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes

/** One selectable tier/file row: name + mono meta + description left.
 *  Inactive + installed rows carry a Use action plus a quiet trailing
 *  muted delete icon; the active installed row keeps only its calm
 *  checkmark + delete icon (never a loud destructive pill); a row
 *  that is not downloaded shows Download instead. While its download
 *  runs, the action becomes an honest progress readout + Cancel. */
@Composable
internal fun TierRow(
    name: String,
    meta: String,
    description: String,
    selected: Boolean,
    actionLabel: String,
    actionVariant: EssenciaButtonVariant,
    actionEnabled: Boolean,
    onAction: () -> Unit,
    onDelete: (() -> Unit)? = null,
    deleteDescription: String = "Delete",
    showAction: Boolean = true,
) {
    val colors = EssenciaTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    name,
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.body,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    softWrap = true,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (selected) {
                    Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                    Icon(
                        painter = painterResource(dev.essencia.mobile.R.drawable.ic_check),
                        contentDescription = "Active",
                        tint = colors.textPrimary,
                        modifier = Modifier.size(EssenciaSpacing.lg),
                    )
                }
            }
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
            if (description.isNotEmpty()) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                Text(
                    description,
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.small,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (onDelete != null) {
            // Quiet trailing delete (48dp target, muted tint) — the
            // active row keeps its calm checkmark, never a red pill.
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
        if (showAction || onDelete == null) {
            Spacer(
                modifier = Modifier.width(
                    if (onDelete != null) EssenciaSpacing.sm else EssenciaSpacing.md,
                ),
            )
            EssenciaButton(
                label = actionLabel,
                variant = actionVariant,
                enabled = actionEnabled,
                onClick = onAction,
            )
        }
    }
}

/** Honest in-flight download chrome: real percentage + progress
 *  hairline + Cancel (the retired pack-row pattern). */
@Composable
internal fun DownloadProgressRow(
    progress: Float,
    onCancel: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            "Downloading… ${(progress * 100).toInt()}%",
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
 *  Remove/Remove-file trailing (two-tier sheet for GGUF/.bin). */
@Composable
internal fun ImportedFileRow(
    name: String,
    meta: String,
    removeLabel: String,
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
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
        EssenciaButton(
            label = removeLabel,
            variant = EssenciaButtonVariant.Destructive,
            onClick = onRemove,
        )
    }
}
