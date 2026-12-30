package dev.essencia.mobile.components

import androidx.compose.foundation.ScrollState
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
import androidx.compose.foundation.layout.statusBarsPadding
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
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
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
 * Full-bleed horizontal rail helper (2026-12-30 Pass 1.4): widens the
 * measured content by `2 * bleed` and places it shifted `bleed` left, so
 * a horizontally scrolling rail inside an inset container renders pills
 * flush with the container's text edge while overflowing pills sweep
 * smoothly to the container edges — no mid-word clip wall. Reported
 * width stays the un-bled width so the parent layout never shifts.
 */
@Composable
internal fun Modifier.horizontalBleed(bleed: Dp): Modifier {
    val density = LocalDensity.current
    val bleedPx = with(density) { bleed.roundToPx() }
    val extraPx = bleedPx * 2
    return this.layout { measurable, constraints ->
        val bounded = constraints.hasBoundedWidth
        val widened = constraints.copy(
            maxWidth = if (bounded) constraints.maxWidth + extraPx else constraints.maxWidth,
            minWidth = (constraints.minWidth + extraPx).coerceAtMost(
                if (bounded) constraints.maxWidth + extraPx else constraints.minWidth + extraPx,
            ),
        )
        val placeable = measurable.measure(widened)
        layout(placeable.width - extraPx, placeable.height) {
            placeable.place(-bleedPx, 0)
        }
    }
}

/**
 * Scroll-aware draw-phase edge fade for horizontally scrolling rails
 * (2026-12-30 Pass 1.5): an alpha mask (`DstIn`) fades the first/last
 * `edgeWidth` of the viewport only while content actually overflows on
 * that side (`canScrollBackward` / `canScrollForward`). Scroll state is
 * read strictly in the draw phase, so scrolling invalidates the draw
 * only — never composition. Theme-agnostic (transparent -> opaque mask
 * over the already-colored content).
 *
 * Modifier order invariant: apply AFTER [horizontalBleed] and BEFORE
 * `horizontalScroll(state)` so the mask covers the viewport, not the
 * scrolled content's virtual width.
 */
@Composable
internal fun Modifier.horizontalScrollEdgeFade(
    scrollState: ScrollState,
    edgeWidth: Dp = 28.dp,
): Modifier {
    val edgePx = with(LocalDensity.current) { edgeWidth.toPx() }
    return this
        .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
        .drawWithContent {
            drawContent()
            if (size.width <= 0f || edgePx <= 0f) return@drawWithContent
            val fadePx = edgePx.coerceAtMost(size.width / 3f)
            if (scrollState.canScrollBackward) {
                drawRect(
                    brush = Brush.horizontalGradient(
                        colors = listOf(Color.Transparent, Color.Black),
                        startX = 0f,
                        endX = fadePx,
                    ),
                    size = Size(fadePx, size.height),
                    blendMode = BlendMode.DstIn,
                )
            }
            if (scrollState.canScrollForward) {
                val startX = size.width - fadePx
                drawRect(
                    brush = Brush.horizontalGradient(
                        colors = listOf(Color.Black, Color.Transparent),
                        startX = startX,
                        endX = size.width,
                    ),
                    topLeft = Offset(startX, 0f),
                    size = Size(fadePx, size.height),
                    blendMode = BlendMode.DstIn,
                )
            }
        }
}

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
 * top 16.dp corners, token drag handle, zero shadow/blur. Content
 * owns its buttons; max one Execute action inside, per design rules.
 * Flush against the status bar (2026-12-30 handout): statusBarsPadding
 * only, no extra top gap, and a darker 0.72-alpha black scrim so the
 * sheet reads as a distinct layer over dimmed content.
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
        modifier = modifier.statusBarsPadding(),
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        properties = ModalBottomSheetProperties(
            securePolicy = if (secure) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit,
        ),
        scrimColor = Color.Black.copy(alpha = 0.72f),
        containerColor = colors.surfaceRaised,
        contentColor = colors.textPrimary,
        shape = RoundedCornerShape(
            topStart = 16.dp,
            topEnd = 16.dp,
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
