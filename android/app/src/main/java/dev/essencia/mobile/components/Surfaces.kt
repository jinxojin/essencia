package dev.essencia.mobile.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.essencia.mobile.theme.EssenciaIcons
import dev.essencia.mobile.theme.EssenciaRadius
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import dev.essencia.mobile.theme.UiIcon

/**
 * Flat card surface (docs/COMPONENTS.md §2): `surface` fill, 1.dp
 * `dividerSubtle` hairline, card radius (`medium` = 20.dp
 * canonical, ADR-0095), zero shadow/elevation.
 * [borderColor] overrides the hairline (null = `dividerSubtle`) —
 * the processing card tints it yellow under its orbiting comet
 * border (ADR-0066).
 */
@Composable
fun EssenciaCard(
    modifier: Modifier = Modifier,
    padding: Dp = EssenciaSpacing.md,
    borderColor: androidx.compose.ui.graphics.Color? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = EssenciaTheme.colors
    val shape = RoundedCornerShape(EssenciaRadius.medium)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surface, shape)
            .border(1.dp, borderColor ?: colors.dividerSubtle, shape)
            .padding(padding),
        content = content,
    )
}

/**
 * Uppercase mono section label ("CAPTURE", "NOTES", "PACKS") —
 * 1–3 plain words, never internal jargon. Callers pass already
 * uppercase text; it is rendered verbatim.
 */
@Composable
fun EssenciaSectionLabel(
    text: String,
    modifier: Modifier = Modifier,
) {
    val colors = EssenciaTheme.colors
    Text(
        text = text,
        modifier = modifier,
        color = colors.textSecondary,
        fontSize = EssenciaTypeSizes.caption,
        fontFamily = FontFamily.Monospace,
        style = TextStyle(letterSpacing = EssenciaTypeSizes.caption * 0.1f),
    )
}

/**
 * Flat bottom sheet (docs/COMPONENTS.md §2): `surfaceRaised` fill,
 * top 8.dp corners, token drag handle, zero shadow/blur. Content
 * owns its buttons; max one Execute action inside, per design rules.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EssenciaModalSheet(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    secure: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = EssenciaTheme.colors
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        modifier = modifier,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        properties = ModalBottomSheetProperties(
            securePolicy = if (secure) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit,
        ),
        containerColor = colors.surfaceRaised,
        contentColor = colors.textPrimary,
        shape = RoundedCornerShape(
            topStart = EssenciaRadius.medium,
            topEnd = EssenciaRadius.medium,
        ),
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(vertical = EssenciaSpacing.sm)
                    .size(width = EssenciaSpacing.xxl, height = EssenciaSpacing.xs)
                    .clip(RoundedCornerShape(EssenciaRadius.pill))
                    .background(colors.dividerStrong),
            )
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = EssenciaSpacing.lg, vertical = EssenciaSpacing.md),
            content = content,
        )
    }
}

/**
 * Drill-down back header (Settings detail anatomy, ADR-0028/0034):
 * back arrow in a raised tile + title (body SemiBold) with the mono
 * uppercase group label stacked under it. The whole row is the tap
 * target (min 56.dp); system Back is handled by the caller's
 * `BackHandler`, this is the visual affordance.
 */
@Composable
fun EssenciaBackHeader(
    groupLabel: String,
    onBack: () -> Unit,
    title: String = "Settings",
    modifier: Modifier = Modifier,
) {
    val colors = EssenciaTheme.colors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = EssenciaSpacing.xxxl + EssenciaSpacing.sm)
            .clickable { onBack() }
            .semantics { contentDescription = "Back to $title" },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(EssenciaSpacing.xxl)
                .clip(RoundedCornerShape(EssenciaRadius.medium))
                .background(colors.surfaceRaised)
                .border(
                    1.dp,
                    colors.dividerSubtle,
                    RoundedCornerShape(EssenciaRadius.medium),
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = EssenciaIcons.painter(UiIcon.ArrowBack),
                contentDescription = null,
                tint = colors.textPrimary,
                modifier = Modifier.size(EssenciaSpacing.xl),
            )
        }
        Spacer(modifier = Modifier.width(EssenciaSpacing.md))
        Column {
            Text(
                title,
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
            EssenciaSectionLabel(groupLabel.uppercase())
        }
    }
}

/** 1.dp hairline divider in `dividerSubtle`. */
@Composable
fun EssenciaDivider(modifier: Modifier = Modifier) {
    HorizontalDivider(
        modifier = modifier,
        thickness = 1.dp,
        color = EssenciaTheme.colors.dividerSubtle,
    )
}

/**
 * Centered empty state for list screens (docs/COMPONENTS.md §2):
 * title + explanatory body, vertically stacked. Optional action is
 * the caller's responsibility (rendered inside by the screen).
 */
@Composable
fun EssenciaEmptyState(
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    mascot: PicaMascotPose? = null,
) {
    val colors = EssenciaTheme.colors
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = EssenciaSpacing.lg, vertical = EssenciaSpacing.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (mascot != null) {
            PicaMascot(pose = mascot)
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        }
        Text(
            text = title,
            color = colors.textPrimary,
            fontSize = EssenciaTypeSizes.body,
            textAlign = TextAlign.Center,
        )
        Text(
            text = body,
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.small,
            textAlign = TextAlign.Center,
        )
    }
}
