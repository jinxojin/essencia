package dev.essencia.mobile.capture

import android.content.Context
import android.provider.Settings
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.essencia.mobile.components.EssenciaHaptic
import dev.essencia.mobile.components.essenciaPressScale
import dev.essencia.mobile.components.rememberEssenciaHaptics
import dev.essencia.mobile.theme.EssenciaIcons
import dev.essencia.mobile.theme.EssenciaIconPack
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import dev.essencia.mobile.theme.UiIcon
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/**
 * Tape deck telemetry (Tape Mode sheet, task task_mobile_tape_deck_ui,
 * v5 visual lock task_mobile_tape_deck_visual_lock): a pure Compose
 * Canvas twin-reel readout with a centered transport.
 * The reels follow the active icon pack — a 3-primitive Minimal Ring
 * (outer ring + one radial stripe + center dot) for Classic, a 14+3+1
 * Dot Matrix ring for Dot Matrix — both 48.dp reels spin asymmetrically
 * while the tape records (26 RPM supply / 1.12x take-up) and coast to a
 * stop with inertia when it pauses. The centered [Play/Pause] +
 * `MM:SS` tabular-mono readout toggles the session, the 12-square
 * [RecordingLevelMeter] sits directly below it, and the cue bridge
 * linking the reel inner edges flashes Essential Yellow (decoupled
 * [MarkerGlowEnvelope]: 50ms easeOutCubic attack, 750ms exit with a
 * slower width decay) while yellow glow overlays wash both reels
 * whenever a marker is dropped.
 *
 * Frame law: the rotation and the envelope are read in the Canvas draw
 * phase only (the [ProcessingBorder] pattern) — per-frame state writes
 * cost a draw invalidation, never a recomposition. Reduced motion keeps
 * the reel angles at 0f and pulses opacity only (0.65 * envelope alpha,
 * fixed resting widths).
 */

/** Twin-reel glyph family, derived from the active icon pack. */
enum class TapeReelStyle {
    /** Classic pack: an outer ring, one radial stripe, and a center dot. */
    MinimalRing,

    /** Dot Matrix pack: a rotating 14-dot ring, 3 rotating hub dots,
     *  and one static axle dot. */
    DotMatrix,
}

/** Pack → reel style: Classic keeps the Minimal Ring, Dot Matrix gets
 *  the dot-ring reel. Pure — JVM-tested. */
fun tapeReelStyle(pack: EssenciaIconPack): TapeReelStyle = when (pack) {
    EssenciaIconPack.Classic -> TapeReelStyle.MinimalRing
    EssenciaIconPack.DotMatrix -> TapeReelStyle.DotMatrix
}

/** Outer dot count of the Dot Matrix reel ring (14 outer + 3 hub + 1 axle). */
const val TAPE_REEL_DOT_COUNT = 14

/** Rotating hub-dot count of the Dot Matrix reel (the 3 in 14+3+1). */
const val TAPE_REEL_HUB_DOT_COUNT = 3

/** Minimal Ring stroke widths and the center-dot radius (v5 lock). */
const val TAPE_REEL_STROKE_DP = 1.8f
const val TAPE_MINIMAL_RING_CENTER_DOT_DP = 1.4f

/** Dot Matrix dot radii (v5 lock): 14 outer 1.45dp, 3 hub 1.85dp, axle 1.35dp. */
const val TAPE_DOT_OUTER_RADIUS_DP = 1.45f
const val TAPE_DOT_HUB_RADIUS_DP = 1.85f
const val TAPE_DOT_CENTER_RADIUS_DP = 1.35f

/** Minimal Ring stripe span as fractions of the reel radius (0.24r → 0.84r). */
const val TAPE_REEL_STRIPE_INNER_FRACTION = 0.24f
const val TAPE_REEL_STRIPE_OUTER_FRACTION = 0.84f

/** Dot Matrix hub-dot ring radius as a fraction of the reel radius (0.48r). */
const val TAPE_DOT_HUB_FRACTION = 0.48f

/** Cue-envelope timing (task contract): 50ms attack, 750ms exit. */
const val TAPE_CUE_ATTACK_MS = 50f
const val TAPE_CUE_DECAY_MS = 750f
const val TAPE_CUE_TOTAL_MS = TAPE_CUE_ATTACK_MS + TAPE_CUE_DECAY_MS

/** Cue-bridge widths: 1.0dp resting hairline → 2.2dp yellow glow. */
const val TAPE_CUE_RESTING_WIDTH_DP = 1.0f
const val TAPE_CUE_GLOW_WIDTH_DP = 2.2f

/** Cue-bridge end pins: 1.35dp resting, +0.55dp * envelope width glowing. */
const val TAPE_CUE_PIN_RADIUS_DP = 1.35f
const val TAPE_CUE_PIN_GLOW_DP = 0.55f

/** Cue-bridge halo (optional, full motion only): 4.4dp * width at 0.20 * alpha. */
const val TAPE_CUE_HALO_WIDTH_DP = 4.4f
const val TAPE_CUE_HALO_ALPHA = 0.20f

/** Cue bridge spans the reel inner edges: 4dp gap, y = centerY + 0.78r. */
const val TAPE_CUE_EDGE_GAP_DP = 4f
const val TAPE_CUE_Y_FRACTION = 0.78f

/** Reduced-motion pulse: opacity only, 0.65 * envelope alpha. */
const val TAPE_REDUCED_MOTION_GLOW_ALPHA = 0.65f

/** Reel physics (v5 lock): 26 RPM supply, 1.12x take-up, inertia ramps. */
const val TAPE_SUPPLY_DEG_PER_SEC = 156f
const val TAPE_TAKEUP_MULTIPLIER = 1.12f
const val TAPE_TAKEUP_DEG_PER_SEC = TAPE_SUPPLY_DEG_PER_SEC * TAPE_TAKEUP_MULTIPLIER
const val TAPE_SPIN_UP_MS = 180f
const val TAPE_COAST_STOP_MS = 250f
const val TAPE_VELOCITY_EPSILON = 0.001f

/**
 * Decoupled marker pulse envelope (v5 lock): alpha and width evolve on
 * separate curves — a 50ms easeOutCubic attack to (1.0, 1.0), then a
 * 750ms exit where alpha = (1-d)^1.8 and width = 1-d^1.5 (the width
 * decays slower than the alpha), then exactly (0.0, 0.0) at and past
 * 800ms. Pure — JVM-tested.
 */
data class MarkerGlowEnvelope(val alpha: Float, val width: Float)

/** Ease-out cubic on a clamped 0..1 progress: 0 → 1, fast start, soft land. */
fun easeOutCubic(progress: Float): Float {
    val remaining = (1f - progress).coerceIn(0f, 1f)
    return 1f - remaining * remaining * remaining
}

/** Marker pulse envelope for [elapsedMs] since the marker drop. Pure — JVM-tested. */
fun markerGlowEnvelope(elapsedMs: Float): MarkerGlowEnvelope {
    if (elapsedMs <= 0f) return MarkerGlowEnvelope(0f, 0f)
    if (elapsedMs < TAPE_CUE_ATTACK_MS) {
        val eased = easeOutCubic(elapsedMs / TAPE_CUE_ATTACK_MS)
        return MarkerGlowEnvelope(eased, eased)
    }
    if (elapsedMs >= TAPE_CUE_TOTAL_MS) return MarkerGlowEnvelope(0f, 0f)
    val d = (elapsedMs - TAPE_CUE_ATTACK_MS) / TAPE_CUE_DECAY_MS
    return MarkerGlowEnvelope(
        alpha = (1f - d).pow(1.8f),
        width = 1f - d.pow(1.5f),
    )
}

/** Dedupe bookkeeping for one deck observation (zero-lag pulse).
 *  Pure — JVM-tested. */
data class TapePulseDedupeState(
    val lastHandledMarkerCount: Int,
    val lastHandledTrigger: Int,
    val pendingOptimisticPulses: Int,
)

/** Result of one (pulseTrigger, markerCount) observation. Pure — JVM-tested. */
data class TapePulseOutcome(val state: TapePulseDedupeState, val firePulse: Boolean)

/**
 * Zero-lag pulse dedupe (deep-sweep fix): the sheet's + pill bumps
 * [pulseTrigger] synchronously on tap and fires the pulse immediately,
 * arming one pending optimistic pulse; when the service marker list
 * later catches up ([markerCount] grew), the pending pulse is consumed
 * instead of firing a second time. A marker growth with nothing pending
 * is an external drop (widget / Essential Key) and fires. Pure —
 * JVM-tested.
 */
fun tapePulseObserve(
    state: TapePulseDedupeState,
    pulseTrigger: Int,
    markerCount: Int,
): TapePulseOutcome {
    val tapped = pulseTrigger > state.lastHandledTrigger
    val grew = markerCount > state.lastHandledMarkerCount
    var pending = state.pendingOptimisticPulses
    var fire = false
    if (tapped) {
        fire = true
        pending += 1
    } else if (grew && pending > 0) {
        // Catch-up for an in-sheet tap that already fired: dedupe.
        pending -= 1
    } else if (grew) {
        fire = true
    }
    return TapePulseOutcome(
        state = TapePulseDedupeState(markerCount, pulseTrigger, pending),
        firePulse = fire,
    )
}

/**
 * Reel inertia: velocity 0..1 for [elapsedMs] into a [rampMs] ramp from
 * [from] toward [target], ease-out cubic — spin-up is 0→1 over 180ms,
 * coast-to-stop is 1→0 over 250ms. An interrupted ramp eases from the
 * live velocity. Pure — JVM-tested.
 */
fun tapeVelocityAt(elapsedMs: Float, rampMs: Float, from: Float, target: Float): Float {
    if (rampMs <= 0f) return target
    val eased = easeOutCubic(elapsedMs / rampMs)
    return from + (target - from) * eased
}

/** Supply-reel rotation step in degrees for one frame. Pure — JVM-tested. */
fun tapeReelStepDegrees(velocity: Float, deltaSeconds: Float, multiplier: Float = 1f): Float =
    TAPE_SUPPLY_DEG_PER_SEC * velocity * deltaSeconds * multiplier

/**
 * Minimal Ring stripe endpoints in pixels: ONE straight radial stripe
 * (desktop parity, F1), from 0.24r to 0.84r along [rotationDegrees].
 * Pure — JVM-tested.
 */
fun tapeReelStripeEndpoints(
    centerX: Float,
    centerY: Float,
    radius: Float,
    rotationDegrees: Float,
): Pair<Offset, Offset> {
    val angle = rotationDegrees * (PI / 180).toFloat()
    val cosA = cos(angle)
    val sinA = sin(angle)
    return Offset(
        centerX + radius * TAPE_REEL_STRIPE_INNER_FRACTION * cosA,
        centerY + radius * TAPE_REEL_STRIPE_INNER_FRACTION * sinA,
    ) to Offset(
        centerX + radius * TAPE_REEL_STRIPE_OUTER_FRACTION * cosA,
        centerY + radius * TAPE_REEL_STRIPE_OUTER_FRACTION * sinA,
    )
}

/**
 * Reel spoke angles in radians: [count] evenly spaced angles rotated by
 * [rotationDegrees] — the Dot Matrix dot placement law (desktop parity).
 * Pure — JVM-tested.
 */
fun tapeReelSpokeAngles(rotationDegrees: Float, count: Int): FloatArray =
    FloatArray(count) { i ->
        (i * (360f / count) + rotationDegrees) * (PI / 180).toFloat()
    }

/**
 * Dot Matrix reel dot centers: [TAPE_REEL_DOT_COUNT] points evenly
 * spaced on the circle ([centerX], [centerY], [radius]) rotated by
 * [rotationDegrees] — every center sits exactly [radius] from the
 * center. Pure — JVM-tested.
 */
fun tapeReelDotCenters(
    centerX: Float,
    centerY: Float,
    radius: Float,
    rotationDegrees: Float,
    count: Int = TAPE_REEL_DOT_COUNT,
): List<Offset> = tapeReelSpokeAngles(rotationDegrees, count).map { angle ->
    Offset(centerX + radius * cos(angle), centerY + radius * sin(angle))
}

/**
 * Dot Matrix hub-dot centers: [TAPE_REEL_HUB_DOT_COUNT] points evenly
 * spaced on the 0.48r hub circle, rotated by [rotationDegrees] with the
 * reel. Pure — JVM-tested.
 */
fun tapeReelHubDotCenters(
    centerX: Float,
    centerY: Float,
    hubRadius: Float,
    rotationDegrees: Float,
    count: Int = TAPE_REEL_HUB_DOT_COUNT,
): List<Offset> = tapeReelDotCenters(centerX, centerY, hubRadius, rotationDegrees, count)

/** Twin-reel diameter (48dp) and deck height (96dp — deep-sweep fix:
 *  the taller deck keeps the top-anchored transport + meter cleanly
 *  above the cue bridge). */
private val TapeReelDiameter: Dp = EssenciaSpacing.xxl
private val TapeDeckHeight: Dp = 96.dp

private fun isTapeReducedMotionEnabled(context: Context): Boolean =
    runCatching {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) == 0f
    }.getOrDefault(false)

/**
 * Minimal Ring — strictly 3 primitives (v5 lock, desktop parity F1):
 * the outer 360° circle (r, 1.8dp, muted), ONE straight radial stripe
 * (0.24r → 0.84r, 1.8dp, round cap, primary — the rotation cue), and
 * the center dot (1.4dp, muted).
 */
private fun DrawScope.drawTapeReel(
    style: TapeReelStyle,
    center: Offset,
    radius: Float,
    rotationDegrees: Float,
    muted: Color,
    primary: Color,
) {
    val stroke = Stroke(width = TAPE_REEL_STROKE_DP.dp.toPx())
    when (style) {
        TapeReelStyle.MinimalRing -> {
            drawCircle(color = muted, radius = radius, center = center, style = stroke)
            val (stripeStart, stripeEnd) =
                tapeReelStripeEndpoints(center.x, center.y, radius, rotationDegrees)
            drawLine(
                color = primary,
                start = stripeStart,
                end = stripeEnd,
                strokeWidth = TAPE_REEL_STROKE_DP.dp.toPx(),
                cap = StrokeCap.Round,
            )
            drawCircle(
                color = muted,
                radius = TAPE_MINIMAL_RING_CENTER_DOT_DP.dp.toPx(),
                center = center,
            )
        }
        TapeReelStyle.DotMatrix -> {
            tapeReelDotCenters(center.x, center.y, radius, rotationDegrees)
                .forEach { dotCenter ->
                    drawCircle(color = muted, radius = TAPE_DOT_OUTER_RADIUS_DP.dp.toPx(), center = dotCenter)
                }
            tapeReelHubDotCenters(center.x, center.y, radius * TAPE_DOT_HUB_FRACTION, rotationDegrees)
                .forEach { dotCenter ->
                    drawCircle(color = primary, radius = TAPE_DOT_HUB_RADIUS_DP.dp.toPx(), center = dotCenter)
                }
            // Static axle dot: the reel's center, never a rotation cue.
            drawCircle(color = muted, radius = TAPE_DOT_CENTER_RADIUS_DP.dp.toPx(), center = center)
        }
    }
}

/**
 * Yellow glow overlay — the same primitives re-drawn in Essential
 * Yellow at [alpha] (v5 lock: both reels pulse per marker). Layered
 * alpha strokes only (the ProcessingBorder precedent, confined to this
 * transient indicator; no shadow/gradient/blur APIs).
 */
private fun DrawScope.drawTapeReelGlow(
    style: TapeReelStyle,
    center: Offset,
    radius: Float,
    rotationDegrees: Float,
    yellow: Color,
    alpha: Float,
) {
    when (style) {
        TapeReelStyle.MinimalRing -> {
            drawCircle(
                color = yellow.copy(alpha = alpha),
                radius = radius,
                center = center,
                style = Stroke(width = TAPE_REEL_STROKE_DP.dp.toPx()),
            )
            val (stripeStart, stripeEnd) =
                tapeReelStripeEndpoints(center.x, center.y, radius, rotationDegrees)
            drawLine(
                color = yellow.copy(alpha = alpha),
                start = stripeStart,
                end = stripeEnd,
                strokeWidth = TAPE_REEL_STROKE_DP.dp.toPx(),
                cap = StrokeCap.Round,
            )
            drawCircle(
                color = yellow.copy(alpha = alpha),
                radius = TAPE_MINIMAL_RING_CENTER_DOT_DP.dp.toPx(),
                center = center,
            )
        }
        TapeReelStyle.DotMatrix -> {
            tapeReelDotCenters(center.x, center.y, radius, rotationDegrees)
                .forEach { dotCenter ->
                    drawCircle(
                        color = yellow.copy(alpha = alpha),
                        radius = TAPE_DOT_OUTER_RADIUS_DP.dp.toPx(),
                        center = dotCenter,
                    )
                }
            tapeReelHubDotCenters(center.x, center.y, radius * TAPE_DOT_HUB_FRACTION, rotationDegrees)
                .forEach { dotCenter ->
                    drawCircle(
                        color = yellow.copy(alpha = alpha),
                        radius = TAPE_DOT_HUB_RADIUS_DP.dp.toPx(),
                        center = dotCenter,
                    )
                }
            drawCircle(
                color = yellow.copy(alpha = alpha),
                radius = TAPE_DOT_CENTER_RADIUS_DP.dp.toPx(),
                center = center,
            )
        }
    }
}

/**
 * Cue bridge between the reel inner edges: a resting hairline + end
 * pins (always visible), then the Essential Yellow glow overlay scaled
 * by the [MarkerGlowEnvelope] — core 2.2dp * width, pins 1.35 + 0.55 *
 * width dp, plus the 4.4dp * width halo at 0.20 * alpha. Reduced
 * motion keeps fixed resting widths and pulses opacity only.
 */
private fun DrawScope.drawCueBridge(
    startX: Float,
    endX: Float,
    y: Float,
    envelope: MarkerGlowEnvelope,
    reducedMotion: Boolean,
    restingColor: Color,
    yellow: Color,
) {
    val restingWidth = TAPE_CUE_RESTING_WIDTH_DP.dp.toPx()
    val pinRadius = TAPE_CUE_PIN_RADIUS_DP.dp.toPx()
    drawLine(
        color = restingColor,
        start = Offset(startX, y),
        end = Offset(endX, y),
        strokeWidth = restingWidth,
        cap = StrokeCap.Round,
    )
    drawCircle(color = restingColor, radius = pinRadius, center = Offset(startX, y))
    drawCircle(color = restingColor, radius = pinRadius, center = Offset(endX, y))
    val alpha: Float
    val width: Float
    if (reducedMotion) {
        alpha = TAPE_REDUCED_MOTION_GLOW_ALPHA * envelope.alpha
        width = 0f // opacity-only pulse: fixed resting widths, no halo
    } else {
        alpha = envelope.alpha
        width = envelope.width
    }
    if (alpha <= 0f) return
    if (!reducedMotion) {
        // Halo under the glowing core (layered alpha strokes only).
        drawLine(
            color = yellow.copy(alpha = TAPE_CUE_HALO_ALPHA * alpha),
            start = Offset(startX, y),
            end = Offset(endX, y),
            strokeWidth = TAPE_CUE_HALO_WIDTH_DP.dp.toPx() * width,
            cap = StrokeCap.Round,
        )
    }
    val glowWidth = if (reducedMotion) {
        TAPE_CUE_RESTING_WIDTH_DP
    } else {
        TAPE_CUE_GLOW_WIDTH_DP * width
    }
    val glowPin = if (reducedMotion) {
        TAPE_CUE_PIN_RADIUS_DP
    } else {
        TAPE_CUE_PIN_RADIUS_DP + TAPE_CUE_PIN_GLOW_DP * width
    }
    drawLine(
        color = yellow.copy(alpha = alpha),
        start = Offset(startX, y),
        end = Offset(endX, y),
        strokeWidth = glowWidth.dp.toPx(),
        cap = StrokeCap.Round,
    )
    drawCircle(color = yellow.copy(alpha = alpha), radius = glowPin.dp.toPx(), center = Offset(startX, y))
    drawCircle(color = yellow.copy(alpha = alpha), radius = glowPin.dp.toPx(), center = Offset(endX, y))
}

/**
 * The tape deck readout: twin pack-aware 48dp reels (Canvas) spinning
 * at 26 RPM supply / 1.12x take-up with 180ms spin-up and 250ms
 * coast-to-stop inertia, the top-anchored [Play/Pause] transport +
 * tabular-mono `MM:SS` timer, the 12-square level meter below it, and
 * the Essential Yellow cue bridge + reel glow between the reels.
 * [recording] drives the rotation; a pause coasts the reels to rest.
 * [markerCount] pulses the envelope on every new marker (the widget and
 * the Essential Key all grow the list); [pulseTrigger] lets an in-sheet
 * + tap fire the pulse on the tap frame with zero poll lag (the
 * dedupe helper consumes the eventual markerCount catch-up).
 * [onTogglePlayPause] toggles pause/resume.
 */
@Composable
fun EssenciaTapeDeck(
    recording: Boolean,
    elapsedMs: Long,
    level: Float,
    markerCount: Int,
    pulseTrigger: Int = 0,
    onTogglePlayPause: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    val reducedMotion = remember(context) { isTapeReducedMotionEnabled(context) }
    val reelStyle = tapeReelStyle(EssenciaIcons.pack())
    val haptics = rememberEssenciaHaptics()
    val transportInteraction = remember { MutableInteractionSource() }

    var reelRotation by remember { mutableFloatStateOf(0f) }
    var rightReelRotation by remember { mutableFloatStateOf(0f) }
    var spinVelocity by remember { mutableFloatStateOf(0f) }
    var markerEnvelope by remember { mutableStateOf(MarkerGlowEnvelope(0f, 0f)) }

    // Reel inertia: one frame loop while recording or coasting (the
    // velocity eases 0→1 over 180ms on start and 1→0 over 250ms on
    // stop, ease-out cubic, resuming from the live velocity when the
    // user retargets mid-ramp); it exits cleanly at rest and the reels
    // freeze at the final angle (no snap-back). Reduced motion keeps
    // the angles at 0f.
    LaunchedEffect(recording, reducedMotion) {
        if (reducedMotion) {
            spinVelocity = 0f
            return@LaunchedEffect
        }
        var rampFrom = spinVelocity
        var rampStartMs = -1f
        var lastFrameNanos = 0L
        while (recording || spinVelocity > TAPE_VELOCITY_EPSILON) {
            val frameNanos = withFrameNanos { it }
            if (rampStartMs < 0f) {
                rampStartMs = frameNanos / 1_000_000f
                lastFrameNanos = frameNanos
                continue
            }
            val deltaSeconds = (frameNanos - lastFrameNanos) / 1_000_000_000f
            lastFrameNanos = frameNanos
            spinVelocity = tapeVelocityAt(
                elapsedMs = frameNanos / 1_000_000f - rampStartMs,
                rampMs = if (recording) TAPE_SPIN_UP_MS else TAPE_COAST_STOP_MS,
                from = rampFrom,
                target = if (recording) 1f else 0f,
            )
            reelRotation =
                (reelRotation + tapeReelStepDegrees(spinVelocity, deltaSeconds)) % 360f
            rightReelRotation =
                (rightReelRotation + tapeReelStepDegrees(spinVelocity, deltaSeconds, TAPE_TAKEUP_MULTIPLIER)) % 360f
        }
        spinVelocity = 0f
    }

    // Zero-lag marker pulse (deep-sweep fix): an in-sheet + tap bumps
    // pulseTrigger synchronously, so the glow starts on the very next
    // frame without waiting for the service poll; the dedupe helper
    // consumes the eventual markerCount catch-up (no double-fire) and
    // external drops (widget / Essential Key) still pulse. Observation
    // and playback are SPLIT into two effects: the markerCount
    // catch-up restarts only the observer, so it never cancels the
    // running 800ms playback (a self-cancelled loop used to freeze the
    // envelope mid-glow — the stuck-yellow bug). The envelope clock
    // starts at the effect's first instant — never at a frame boundary
    // — and the first sampled frame is floored at 8ms so the glow is
    // already visible on the tap frame. The loop runs under reduced
    // motion too — the pulse is opacity-only.
    var pulseDedupe by remember {
        mutableStateOf(
            TapePulseDedupeState(
                lastHandledMarkerCount = markerCount,
                lastHandledTrigger = pulseTrigger,
                pendingOptimisticPulses = 0,
            ),
        )
    }
    // Observation only: decides whether a new pulse id is armed. A key
    // change here (the dedupe catch-up) must never touch playback.
    var activePulseId by remember { mutableIntStateOf(0) }
    LaunchedEffect(pulseTrigger, markerCount) {
        val outcome = tapePulseObserve(pulseDedupe, pulseTrigger, markerCount)
        pulseDedupe = outcome.state
        if (outcome.firePulse) activePulseId++
    }
    // Playback only: one effect per pulse id. A re-tap restarts it and
    // the finally resets the envelope, so no glow is ever left stuck;
    // observer restarts leave it running to completion.
    LaunchedEffect(activePulseId) {
        if (activePulseId == 0) return@LaunchedEffect
        val triggerNanos = System.nanoTime()
        try {
            while (true) {
                val frameNanos = withFrameNanos { it }
                val elapsed =
                    ((frameNanos - triggerNanos) / 1_000_000f).coerceAtLeast(8f)
                markerEnvelope = markerGlowEnvelope(elapsed)
                if (elapsed >= TAPE_CUE_TOTAL_MS) break
            }
        } finally {
            markerEnvelope = MarkerGlowEnvelope(0f, 0f)
        }
    }

    val reelRadiusPx = with(LocalDensity.current) { (TapeReelDiameter / 2).toPx() }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(TapeDeckHeight),
        contentAlignment = Alignment.TopCenter,
    ) {
        Canvas(
            modifier = Modifier.fillMaxSize(),
        ) {
            val centerY = size.height / 2f
            val leftCenter = Offset(reelRadiusPx, centerY)
            val rightCenter = Offset(size.width - reelRadiusPx, centerY)
            val glowAlpha = if (reducedMotion) {
                TAPE_REDUCED_MOTION_GLOW_ALPHA * markerEnvelope.alpha
            } else {
                markerEnvelope.alpha
            }
            drawTapeReel(reelStyle, leftCenter, reelRadiusPx, reelRotation, colors.textMuted, colors.textPrimary)
            drawTapeReel(reelStyle, rightCenter, reelRadiusPx, rightReelRotation, colors.textMuted, colors.textPrimary)
            if (glowAlpha > 0f) {
                drawTapeReelGlow(reelStyle, leftCenter, reelRadiusPx, reelRotation, colors.essentialYellow, glowAlpha)
                drawTapeReelGlow(reelStyle, rightCenter, reelRadiusPx, rightReelRotation, colors.essentialYellow, glowAlpha)
            }
            drawCueBridge(
                startX = leftCenter.x + reelRadiusPx + TAPE_CUE_EDGE_GAP_DP.dp.toPx(),
                endX = rightCenter.x - reelRadiusPx - TAPE_CUE_EDGE_GAP_DP.dp.toPx(),
                y = centerY + reelRadiusPx * TAPE_CUE_Y_FRACTION,
                envelope = markerEnvelope,
                reducedMotion = reducedMotion,
                restingColor = colors.dividerStrong,
                yellow = colors.essentialYellow,
            )
        }
        // Top-anchored transport + meter column (deep-sweep fix): kept
        // clear of the reels horizontally and above the cue bridge
        // vertically, so the meter never overlaps the yellow pulse.
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .padding(top = 4.dp)
                .padding(horizontal = TapeReelDiameter + EssenciaSpacing.xs),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(EssenciaSpacing.xxl)
                        .semantics {
                            role = Role.Button
                            contentDescription =
                                if (recording) "Pause tape" else "Resume tape"
                        }
                        .essenciaPressScale(transportInteraction, enabled = true)
                        .clickable(
                            interactionSource = transportInteraction,
                            onClick = {
                                haptics.perform(EssenciaHaptic.Tap)
                                onTogglePlayPause()
                            },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = EssenciaIcons.painter(
                            if (recording) UiIcon.Pause else UiIcon.Play,
                        ),
                        contentDescription = null,
                        tint = colors.textPrimary,
                        modifier = Modifier.size(24.dp),
                    )
                }
                Text(
                    text = formatMeetingTimestamp(elapsedMs),
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.md,
                    fontWeight = FontWeight.Medium,
                    fontFamily = FontFamily.Monospace,
                    style = TextStyle(fontFeatureSettings = "tnum"),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(modifier = Modifier.height(2.dp))
            RecordingLevelMeter(level = level)
        }
    }
}