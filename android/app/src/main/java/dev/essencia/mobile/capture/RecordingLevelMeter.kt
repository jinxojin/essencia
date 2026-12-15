package dev.essencia.mobile.capture

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import kotlin.math.ceil

/** Segments in the live recording level meter (ADR-0048/0053). */
const val RECORDING_SEGMENT_COUNT = 12

/**
 * Display sensitivity gain (ADR-0055, raised 2× → 3× in
 * ADR-0064; 3× → 5× on the 2026-12-15 device-verification verdict
 * "too dull" at normal speech — retest on next build): the meter
 * lights at `level × 5` (clamped) — raw RMS sits low for normal
 * speech, so the recorder keeps its honest no-gain value
 * (ADR-0048) and the gain lives only here, at the display layer.
 */
const val RECORDING_LEVEL_GAIN = 5f

/**
 * Lit segment count for a normalised RMS level: `ceil(level × count)`
 * with the level clamped to `0.0..=1.0` (silence lights none, any
 * signal lights at least one). Mirrors the desktop meter's pure
 * level→segments mapping.
 */
fun litRecordingSegments(level: Float, count: Int = RECORDING_SEGMENT_COUNT): Int =
    ceil(level.coerceIn(0f, 1f) * count).toInt()

/**
 * Live microphone level as a row of yellow square segments
 * (ADR-0048, squared per ADR-0053): Essential Yellow lit squares
 * (sharp corners, like the desktop cells) over `dividerStrong`,
 * driven by the recorder's normalised RMS at 3× display gain
 * (ADR-0055/0064). The level is smoothed
 * with a critically-damped spring (desktop token stiffness range,
 * no overshoot per the mobile motion law; system reduced-motion
 * duration scale snaps it instantly).
 */
@Composable
fun RecordingLevelMeter(
    level: Float,
    // Segment overrides for filled containers (composer yellow
    // bar, ADR-0094: ink lit over ink-alpha unlit, like the
    // official dotted waveform). Null keeps the token colors.
    litColor: Color? = null,
    unlitColor: Color? = null,
) {
    val colors = EssenciaTheme.colors
    val smoothed by animateFloatAsState(
        targetValue = (level * RECORDING_LEVEL_GAIN).coerceIn(0f, 1f),
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessMedium,
        ),
        label = "recordingLevel",
    )
    val lit = litRecordingSegments(smoothed)
    Row(
        horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.semantics {
            contentDescription = "Microphone level"
        },
    ) {
        repeat(RECORDING_SEGMENT_COUNT) { index ->
            Box(
                modifier = Modifier
                    .size(EssenciaSpacing.sm)
                    .background(
                        if (index < lit) litColor ?: colors.essentialYellow
                        else unlitColor ?: colors.dividerStrong,
                    ),
            )
        }
    }
}
