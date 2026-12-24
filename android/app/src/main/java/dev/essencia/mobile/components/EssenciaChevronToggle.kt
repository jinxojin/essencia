package dev.essencia.mobile.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import dev.essencia.mobile.theme.EssenciaIcons
import dev.essencia.mobile.theme.EssenciaRadius
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.UiIcon

/**
 * Shared expand/collapse chevron (post-v0.6.2 dedup): 48.dp touch
 * target, 24.dp `ic_chevron_down` tinted `textMuted`, rotating 180°
 * when expanded. [raised] paints the rounded raised-square backdrop
 * used inside selectable onboarding tier cards; Settings rows keep it
 * flat. Consumes its own taps so an enclosing card's selection tap
 * never fires from it.
 */
@Composable
internal fun EssenciaChevronToggle(
    expanded: Boolean,
    contentDescription: String,
    onToggle: () -> Unit,
    raised: Boolean = false,
) {
    val colors = EssenciaTheme.colors
    Box(
        modifier = Modifier
            .size(EssenciaSpacing.xxl)
            .semantics {
                role = Role.Button
                this.contentDescription = contentDescription
            }
            .then(
                if (raised) {
                    Modifier
                        .clip(RoundedCornerShape(EssenciaRadius.medium))
                        .background(colors.surfaceRaised)
                } else {
                    Modifier
                },
            )
            .clickable(onClick = onToggle),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = EssenciaIcons.painter(UiIcon.ChevronDown),
            contentDescription = null,
            tint = colors.textMuted,
            modifier = Modifier
                .size(EssenciaSpacing.lg)
                .graphicsLayer { rotationZ = if (expanded) 180f else 0f },
        )
    }
}