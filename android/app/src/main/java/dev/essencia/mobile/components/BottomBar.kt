package dev.essencia.mobile.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.essencia.mobile.theme.EssenciaRadius
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes

/** Top-level destinations in the bottom bar (desktop IA: For you /
 *  Library / Search / Setup). */
enum class EssenciaDestination(val label: String, val iconRes: Int) {
    ForYou("For You", dev.essencia.mobile.R.drawable.ic_foryou),
    Library("Library", dev.essencia.mobile.R.drawable.ic_library),
    Search("Search", dev.essencia.mobile.R.drawable.ic_search),
    Setup("Setup", dev.essencia.mobile.R.drawable.ic_settings),
}

/** Flat bottom navigation: hairline top edge, token surfaces only. */
@Composable
fun EssenciaBottomBar(
    destination: EssenciaDestination,
    onSelect: (EssenciaDestination) -> Unit,
) {
    val colors = EssenciaTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surfaceRaised),
    ) {
        EssenciaDivider()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                // No top padding: the selected pill sits flush under the
                // divider instead of showing a dark strip above it.
                .padding(
                    start = EssenciaSpacing.sm,
                    end = EssenciaSpacing.sm,
                    bottom = EssenciaSpacing.xs,
                ),
        ) {
            for (tab in EssenciaDestination.entries) {
                val selected = tab == destination
                Column(
                    modifier = Modifier
                        // Equal quarters: the four tabs together cover the
                        // full bar width instead of clustering in the middle.
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .clip(androidx.compose.foundation.shape.RoundedCornerShape(EssenciaRadius.medium))
                        .background(
                            // Monochrome inversion marks the active tab
                            // (tokens: active controls invert, never accent).
                            if (selected) colors.textPrimary else Color.Transparent,
                            androidx.compose.foundation.shape.RoundedCornerShape(EssenciaRadius.medium),
                        )
                        .clickable { onSelect(tab) }
                        .semantics {
                            role = Role.Tab
                            this.selected = selected
                        }
                        .padding(horizontal = EssenciaSpacing.md, vertical = EssenciaSpacing.xs),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        painter = painterResource(tab.iconRes),
                        contentDescription = tab.label,
                        tint = if (selected) colors.background else colors.textMuted,
                        modifier = Modifier.size(24.dp),
                    )
                    Text(
                        text = tab.label,
                        color = if (selected) colors.background else colors.textMuted,
                        fontSize = EssenciaTypeSizes.caption,
                    )
                }
            }
        }
    }
}

