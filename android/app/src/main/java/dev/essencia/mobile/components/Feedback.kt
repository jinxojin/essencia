package dev.essencia.mobile.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.essencia.mobile.theme.EssenciaRadius
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes

/** Banner tones. Error uses Signal Red as an accent dot only. */
enum class EssenciaBannerTone {
    Neutral,
    Warning,
    Error,
}

/**
 * Honest status/error banner (docs/COMPONENTS.md §4): body is
 * selectable and a one-tap Copy button puts [copyText] (defaulting
 * to [message]) on the clipboard — errors must always be copyable.
 * When [onDismiss] is non-null, a close (X) affordance renders at
 * the message row's right end (48dp target, "Dismiss" label); the
 * caller owns clearing the underlying state. The scaffold banner
 * passes it because its notices are never auto-cleared (ADR-0068);
 * in-screen banners omit it and leave with their screen.
 */
@Composable
fun EssenciaBanner(
    message: String,
    modifier: Modifier = Modifier,
    tone: EssenciaBannerTone = EssenciaBannerTone.Neutral,
    copyText: String? = null,
    onDismiss: (() -> Unit)? = null,
) {
    val colors = EssenciaTheme.colors
    val clipboard = LocalClipboardManager.current
    val dot: Color = when (tone) {
        EssenciaBannerTone.Error -> colors.error
        EssenciaBannerTone.Warning -> colors.warning
        EssenciaBannerTone.Neutral -> colors.textMuted
    }
    val shape = RoundedCornerShape(EssenciaRadius.medium)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surface, shape)
            .border(1.dp, colors.dividerSubtle, shape)
            .padding(EssenciaSpacing.md),
    ) {
        Row(verticalAlignment = Alignment.Top) {
            Box(
                modifier = Modifier
                    .padding(top = EssenciaSpacing.xs)
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(dot),
            )
            Spacer(modifier = Modifier.padding(horizontal = EssenciaSpacing.xs))
            SelectionContainer(modifier = Modifier.weight(1f)) {
                Text(
                    text = message,
                    color = if (tone == EssenciaBannerTone.Error) {
                        colors.error
                    } else {
                        colors.textSecondary
                    },
                    fontSize = EssenciaTypeSizes.small,
                )
            }
            if (onDismiss != null) {
                Box(
                    modifier = Modifier
                        .size(EssenciaSpacing.xxl)
                        .clip(CircleShape)
                        .clickable { onDismiss() }
                        .semantics { contentDescription = "Dismiss" },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(
                            dev.essencia.mobile.R.drawable.ic_close,
                        ),
                        contentDescription = null,
                        tint = colors.textMuted,
                        modifier = Modifier.size(EssenciaSpacing.lg),
                    )
                }
            }
        }
        EssenciaButton(
            label = "Copy",
            onClick = {
                clipboard.setText(AnnotatedString(copyText ?: message))
            },
            variant = EssenciaButtonVariant.Ghost,
        )
    }
}

/**
 * Compact tabular-mono status pill (e.g. "AI FALLBACK", "LOCAL").
 * Keep peer-sync labels visually distinct from local capture state
 * by passing different labels; never fake an active state.
 */
@Composable
fun EssenciaStatusChip(
    label: String,
    modifier: Modifier = Modifier,
    active: Boolean = false,
) {
    val colors = EssenciaTheme.colors
    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(colors.surfaceRaised, CircleShape)
            .border(1.dp, colors.dividerSubtle, CircleShape)
            .padding(horizontal = EssenciaSpacing.md, vertical = EssenciaSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (active) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(colors.error),
            )
            Spacer(modifier = Modifier.padding(horizontal = EssenciaSpacing.xs))
        }
        Text(
            text = label,
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.caption,
            fontFamily = FontFamily.Monospace,
            style = TextStyle(fontFeatureSettings = "tnum"),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Essential Yellow AI-activity badge (desktop `ai_processing_badge`):
 * tinted `essentialYellowSurface` fill, `essentialYellowText` hairline and
 * label, solid `essentialYellow` dot. For transient AI/busy states only
 * ("DOWNLOADING", "EXPORTING") — never a standing status chip. Capture
 * processing no longer uses it: the card's orbiting yellow border
 * (ADR-0066) replaced the "AI PROCESSING" label.
 */
@Composable
fun EssenciaAiBadge(
    label: String,
    modifier: Modifier = Modifier,
) {
    val colors = EssenciaTheme.colors
    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(colors.essentialYellowSurface, CircleShape)
            .border(1.dp, colors.essentialYellowText, CircleShape)
            .padding(horizontal = EssenciaSpacing.smd, vertical = EssenciaSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(colors.essentialYellow),
        )
        Spacer(modifier = Modifier.padding(horizontal = EssenciaSpacing.xs))
        Text(
            text = label,
            color = colors.essentialYellowText,
            fontSize = EssenciaTypeSizes.caption,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Copyable pairing fingerprint badge (docs/COMPONENTS.md §4): tabular-mono
 * code on a subtle pill; tap copies the raw fingerprint for side-by-side
 * desktop↔phone comparison.
 */
@Composable
fun EssenciaFingerprintBadge(
    fingerprint: String,
    modifier: Modifier = Modifier,
) {
    val colors = EssenciaTheme.colors
    val clipboard = LocalClipboardManager.current
    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(colors.surfaceRaised, CircleShape)
            .border(1.dp, colors.dividerStrong, CircleShape)
            .clickable { clipboard.setText(AnnotatedString(fingerprint)) }
            .semantics { contentDescription = "Copy pairing fingerprint" }
            .padding(horizontal = EssenciaSpacing.md, vertical = EssenciaSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = fingerprint,
            color = colors.textPrimary,
            fontSize = EssenciaTypeSizes.caption,
            fontFamily = FontFamily.Monospace,
            style = TextStyle(fontFeatureSettings = "tnum"),
            maxLines = 1,
        )
        Spacer(modifier = Modifier.padding(horizontal = EssenciaSpacing.xs))
        Text(
            text = "COPY",
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.caption,
            fontFamily = FontFamily.Monospace,
            style = TextStyle(fontFeatureSettings = "tnum"),
        )
    }
}

/**
 * Honest determinate progress (docs/COMPONENTS.md §4; desktop
 * `download_progress_fill_style`): a 2dp hairline track with an
 * Essential Yellow fill sized by the real fraction. Never used
 * with invented numbers — pair it with a literal percentage/byte readout.
 */
@Composable
fun EssenciaProgressBar(
    progress: Float,
    modifier: Modifier = Modifier,
) {
    val colors = EssenciaTheme.colors
    val clamped = progress.coerceIn(0f, 1f)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(2.dp)
            .background(colors.surfaceRaised)
            .semantics {
                progressBarRangeInfo = ProgressBarRangeInfo(clamped, 0f..1f)
            },
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(clamped)
                .fillMaxHeight()
                .background(colors.essentialYellow),
        )
    }
}
