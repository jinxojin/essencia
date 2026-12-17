package dev.essencia.mobile.models

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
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
import dev.essencia.mobile.R
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.EssenciaProgressBar
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes

/**
 * Lite + Standard pack box (ADR-0082, replacing the per-pack cards of
 * ADR-0031): one header with a single chevron, the two pack actions
 * side by side, and — expanded — both packs' ingredient models in
 * two columns (Lite | Standard). Tighter pack box (ADR-0036): md
 * padding, not the lg detail-card air — collapsed packs stay small.
 */
@Composable
internal fun ModelPacksCard(
    controller: ModelsController,
    state: ModelsUiState,
) {
    val colors = EssenciaTheme.colors
    EssenciaCard(padding = EssenciaSpacing.md) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "Model packs",
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                modifier = Modifier.weight(1f),
            )
            // The single expand/collapse toggle (ADR-0031/0082):
            // packs start collapsed so the card stays small.
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .semantics {
                        role = Role.Button
                        contentDescription = if (state.packsExpanded) {
                            "Hide models in Lite and Standard packs"
                        } else {
                            "Show models in Lite and Standard packs"
                        }
                    }
                    .clickable { controller.togglePacksExpanded() },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(
                        R.drawable.ic_chevron_down,
                    ),
                    contentDescription = null,
                    tint = colors.textMuted,
                    modifier = Modifier
                        .size(24.dp)
                        .graphicsLayer {
                            rotationZ = if (state.packsExpanded) 180f else 0f
                        },
                )
            }
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
        // Two pack actions side by side (ADR-0082): the pack name
        // rides in the label because each button only owns half
        // the row. Selecting auto-downloads missing ingredients
        // (ADR-0032); the selected pack shows greyed-out and
        // unclickable in its slot (ADR-0031).
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
        ) {
            ModelCatalog.PACKS.forEach { pack ->
                if (controller.isPackActive(pack.id)) {
                    EssenciaButton(
                        label = "${pack.displayName} selected",
                        modifier = Modifier.weight(1f),
                        variant = EssenciaButtonVariant.Secondary,
                        enabled = false,
                        onClick = {},
                    )
                } else {
                    EssenciaButton(
                        label = "Use ${pack.displayName}",
                        modifier = Modifier.weight(1f),
                        variant = EssenciaButtonVariant.Primary,
                        enabled = state.downloadingId == null,
                        onClick = { controller.usePack(pack) },
                    )
                }
            }
        }

        if (state.packsExpanded) {
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaDivider()
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            // Ingredient models as aligned grid rows (ADR-0082
            // amendment): both packs share the task order
            // (text, vision, speech), so each model slot renders
            // as ONE row-group with a name row, two meta rows,
            // and a single action row — the Download/Delete
            // buttons therefore line up across the Lite |
            // Standard columns instead of staggering with each
            // column's text height. Installed state comes from
            // the disk-probe snapshot (refreshInstalledModels),
            // re-checked at engine-check completion; a missing
            // file flips its cell back to Download, and an
            // installed one shows Delete alone — no separate
            // "Installed" label.
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
            ) {
                ModelCatalog.PACKS.forEach { pack ->
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            pack.displayName,
                            color = colors.textPrimary,
                            fontSize = EssenciaTypeSizes.body,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                        Text(
                            formatModelSize(pack.totalSizeBytes),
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
            ModelCatalog.PACKS.first().models.indices.forEach { modelIndex ->
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                EssenciaDivider()
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
                ) {
                    ModelCatalog.PACKS.forEach { pack ->
                        val model = pack.models[modelIndex]
                        Text(
                            model.displayName,
                            color = colors.textPrimary,
                            fontSize = EssenciaTypeSizes.body,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
                ) {
                    ModelCatalog.PACKS.forEach { pack ->
                        val model = pack.models[modelIndex]
                        Text(
                            "${model.task.name} · ${formatModelSize(model.sizeBytes)}",
                            color = colors.textSecondary,
                            fontSize = EssenciaTypeSizes.caption,
                            fontFamily = FontFamily.Monospace,
                            style = TextStyle(fontFeatureSettings = "tnum"),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
                ) {
                    ModelCatalog.PACKS.forEach { pack ->
                        val model = pack.models[modelIndex]
                        Text(
                            model.licenseLabel,
                            color = colors.textSecondary,
                            fontSize = EssenciaTypeSizes.caption,
                            fontFamily = FontFamily.Monospace,
                            style = TextStyle(fontFeatureSettings = "tnum"),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
                ) {
                    ModelCatalog.PACKS.forEach { pack ->
                        val model = pack.models[modelIndex]
                        val installed = model.id in state.installedIds
                        val isDownloading = state.downloadingId == model.id
                        when {
                            isDownloading -> {
                                // One downloading signal only
                                // (2026-12-15): progress hairline +
                                // percentage + Cancel — no yellow
                                // DOWNLOADING pill on top.
                                Column(modifier = Modifier.weight(1f)) {
                                    EssenciaProgressBar(progress = state.downloadProgress)
                                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                                    Text(
                                        "Downloading… ${(state.downloadProgress * 100).toInt()}%",
                                        color = colors.textSecondary,
                                        fontSize = EssenciaTypeSizes.small,
                                        fontFamily = FontFamily.Monospace,
                                        style = TextStyle(fontFeatureSettings = "tnum"),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                                    EssenciaButton(
                                        label = "Cancel",
                                        modifier = Modifier.fillMaxWidth(),
                                        variant = EssenciaButtonVariant.Ghost,
                                        onClick = { controller.cancelDownloads() },
                                    )
                                }
                            }
                            installed -> {
                                EssenciaButton(
                                    label = "Delete",
                                    modifier = Modifier.weight(1f),
                                    variant = EssenciaButtonVariant.Destructive,
                                    onClick = { controller.requestDeletePackModel(model) },
                                )
                            }
                            else -> {
                                EssenciaButton(
                                    label = "Download",
                                    modifier = Modifier.weight(1f),
                                    variant = EssenciaButtonVariant.Secondary,
                                    enabled = state.downloadingId == null,
                                    onClick = { controller.startDownload(model) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
