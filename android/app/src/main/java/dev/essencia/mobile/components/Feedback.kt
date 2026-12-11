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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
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
 */
@Composable
fun EssenciaBanner(
    message: String,
    modifier: Modifier = Modifier,
    tone: EssenciaBannerTone = EssenciaBannerTone.Neutral,
    copyText: String? = null,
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
        )
    }
}
