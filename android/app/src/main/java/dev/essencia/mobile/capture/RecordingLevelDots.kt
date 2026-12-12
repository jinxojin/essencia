package dev.essencia.mobile.capture

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import kotlin.math.ceil

/** Dots in the live recording level meter (ADR-0048). */
const val RECORDING_DOT_COUNT = 12

/**
 * Lit dot count for a normalised RMS level: `ceil(level × count)`
 * with the level clamped to `0.0..=1.0` (silence lights none, any
 * signal lights at least one). Mirrors the desktop meter's pure
 * level→segments mapping.
 */
fun litRecordingDots(level: Float, count: Int = RECORDING_DOT_COUNT): Int =
    ceil(level.coerceIn(0f, 1f) * count).toInt()

/**
 * Live microphone level as a row of yellow dots (ADR-0048):
 * Essential Yellow lit dots over `dividerStrong`, driven by the
 * recorder's normalised RMS. The level is smoothed with a
 * critically-damped spring (desktop token stiffness range, no
 * overshoot per the mobile motion law; system reduced-motion
 * duration scale snaps it instantly).
 */
@Composable
fun RecordingLevelDots(level: Float) {
    val colors = EssenciaTheme.colors
    val smoothed by animateFloatAsState(
        targetValue = level.coerceIn(0f, 1f),
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessMedium,
        ),
        label = "recordingLevel",
    )
    val lit = litRecordingDots(smoothed)
    Row(
        horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.semantics {
            contentDescription = "Microphone level"
        },
    ) {
        repeat(RECORDING_DOT_COUNT) { index ->
            Box(
                modifier = Modifier
                    .size(EssenciaSpacing.sm)
                    .clip(CircleShape)
                    .background(
                        if (index < lit) colors.essentialYellow
                        else colors.dividerStrong,
                    ),
            )
        }
    }
}
