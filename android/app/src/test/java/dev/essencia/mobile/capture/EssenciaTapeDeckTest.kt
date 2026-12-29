package dev.essencia.mobile.capture

import androidx.compose.ui.geometry.Offset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import dev.essencia.mobile.theme.EssenciaIconPack
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Pure deck math (task_mobile_tape_deck_visual_lock): the decoupled
 * marker glow envelope, the Minimal Ring stripe / Dot Matrix 14+3+1
 * geometry helpers, the 26 RPM / 1.12x asymmetric reel physics with
 * inertia ramps, and the MARKERS card slot-0 pinning. No Robolectric —
 * plain JVM.
 */
class EssenciaTapeDeckTest {

    // ---- Marker glow envelope: 50ms cubic attack, 750ms exit ----

    @Test
    fun envelopePeaksAtFullAlphaAndWidthInFiftyMs() {
        assertEquals(MarkerGlowEnvelope(0f, 0f), markerGlowEnvelope(0f))
        // Negative elapsed (a late first frame) clamps to rest.
        assertEquals(MarkerGlowEnvelope(0f, 0f), markerGlowEnvelope(-10f))
        val peak = markerGlowEnvelope(TAPE_CUE_ATTACK_MS)
        assertEquals(1f, peak.alpha, 1e-6f)
        assertEquals(1f, peak.width, 1e-6f)
    }

    @Test
    fun envelopeWidthOutlivesAlphaDuringTheExit() {
        // d = elapsed - 50 over 750; width decays slower than alpha.
        listOf(0.25f, 0.50f, 0.75f).forEach { d ->
            val envelope = markerGlowEnvelope(TAPE_CUE_ATTACK_MS + d * TAPE_CUE_DECAY_MS)
            assertTrue(
                "width must outlast alpha at d=$d: $envelope",
                envelope.width > envelope.alpha,
            )
            assertTrue(envelope.alpha in 0f..1f)
            assertTrue(envelope.width in 0f..1f)
        }
    }

    @Test
    fun envelopeRestsExactlyAtAndPastEightHundredMs() {
        assertEquals(MarkerGlowEnvelope(0f, 0f), markerGlowEnvelope(TAPE_CUE_TOTAL_MS))
        assertEquals(MarkerGlowEnvelope(0f, 0f), markerGlowEnvelope(TAPE_CUE_TOTAL_MS + 1f))
        assertEquals(MarkerGlowEnvelope(0f, 0f), markerGlowEnvelope(1_500f))
    }

    @Test
    fun envelopeRisesThenFallsStayingInsideZeroOne() {
        var previous = -1f
        var elapsed = 5f
        while (elapsed < TAPE_CUE_ATTACK_MS) {
            val envelope = markerGlowEnvelope(elapsed)
            assertTrue("attack must rise: t=$elapsed", envelope.alpha > previous)
            assertEquals(envelope.alpha, envelope.width, 1e-6f)
            previous = envelope.alpha
            elapsed += 5f
        }
        previous = 2f
        elapsed = TAPE_CUE_ATTACK_MS + 25f
        while (elapsed < TAPE_CUE_TOTAL_MS) {
            val envelope = markerGlowEnvelope(elapsed)
            assertTrue("exit must fall: t=$elapsed", envelope.alpha < previous)
            assertTrue(envelope.width < 1f)
            previous = envelope.alpha
            elapsed += 25f
        }
    }

    @Test
    fun envelopeCurvesMatchTheLockedFormula() {
        // Exit at d: alpha = (1-d)^1.8, width = 1-d^1.5.
        val d = 0.4f
        val envelope = markerGlowEnvelope(TAPE_CUE_ATTACK_MS + d * TAPE_CUE_DECAY_MS)
        assertEquals((1f - d).pow(1.8f), envelope.alpha, 1e-5f)
        assertEquals(1f - d.pow(1.5f), envelope.width, 1e-5f)
        // Attack is easeOutCubic: at half progress, 1-(0.5)^3 = 0.875.
        val half = markerGlowEnvelope(TAPE_CUE_ATTACK_MS / 2f)
        assertEquals(0.875f, half.alpha, 1e-5f)
        assertEquals(0.875f, half.width, 1e-5f)
    }

    @Test
    fun cueWidthsSpanRestToGlow() {
        assertEquals(1.0f, TAPE_CUE_RESTING_WIDTH_DP, 1e-6f)
        assertEquals(2.2f, TAPE_CUE_GLOW_WIDTH_DP, 1e-6f)
        assertTrue(TAPE_CUE_GLOW_WIDTH_DP > TAPE_CUE_RESTING_WIDTH_DP)
        assertEquals(1.35f, TAPE_CUE_PIN_RADIUS_DP, 1e-6f)
        assertEquals(0.55f, TAPE_CUE_PIN_GLOW_DP, 1e-6f)
        assertEquals(4.4f, TAPE_CUE_HALO_WIDTH_DP, 1e-6f)
        assertEquals(0.20f, TAPE_CUE_HALO_ALPHA, 1e-6f)
        assertEquals(0.65f, TAPE_REDUCED_MOTION_GLOW_ALPHA, 1e-6f)
        assertEquals(800f, TAPE_CUE_TOTAL_MS, 1e-6f)
    }

    // ---- Minimal Ring: ONE straight radial stripe (desktop parity F1) ----

    @Test
    fun reelStyleFollowsTheIconPack() {
        assertEquals(TapeReelStyle.MinimalRing, tapeReelStyle(EssenciaIconPack.Classic))
        assertEquals(TapeReelStyle.DotMatrix, tapeReelStyle(EssenciaIconPack.DotMatrix))
    }

    @Test
    fun minimalRingStripeIsASingleStraightSegmentInsideTheRing() {
        val radius = 24f
        val center = Offset(100f, 120f)
        val (start, end) = tapeReelStripeEndpoints(center.x, center.y, radius, 0f)
        // Strictly ONE straight segment (0.24r -> 0.84r, never 3 spokes):
        // both endpoint radii collinear with the center.
        val startDist = sqrt(
            (start.x - center.x) * (start.x - center.x) +
                (start.y - center.y) * (start.y - center.y),
        )
        val endDist = sqrt(
            (end.x - center.x) * (end.x - center.x) +
                (end.y - center.y) * (end.y - center.y),
        )
        assertEquals(radius * TAPE_REEL_STRIPE_INNER_FRACTION, startDist, 1e-3f)
        assertEquals(radius * TAPE_REEL_STRIPE_OUTER_FRACTION, endDist, 1e-3f)
        val cross = (end.x - start.x) * (start.y - center.y) -
            (end.y - start.y) * (start.x - center.x)
        assertEquals(0f, cross, 1e-2f)
        // A 37-degree rotation swings the single stripe by exactly 37
        // degrees while preserving both endpoint radii.
        val (rStart, rEnd) = tapeReelStripeEndpoints(center.x, center.y, radius, 37f)
        val twoPi = 2f * (PI.toFloat())
        val expectedSwing = 37f * (PI.toFloat() / 180f)
        val baseAngle = atan2(start.y - center.y, start.x - center.x)
        val rotatedAngle = atan2(rStart.y - center.y, rStart.x - center.x)
        val swing = (rotatedAngle - baseAngle) % twoPi
        assertEquals(
            expectedSwing,
            if (swing < 0f) swing + twoPi else swing,
            1e-3f,
        )
        val rotatedStartDist = sqrt(
            (rStart.x - center.x) * (rStart.x - center.x) +
                (rStart.y - center.y) * (rStart.y - center.y),
        )
        val rotatedEndDist = sqrt(
            (rEnd.x - center.x) * (rEnd.x - center.x) +
                (rEnd.y - center.y) * (rEnd.y - center.y),
        )
        assertEquals(radius * TAPE_REEL_STRIPE_INNER_FRACTION, rotatedStartDist, 1e-3f)
        assertEquals(radius * TAPE_REEL_STRIPE_OUTER_FRACTION, rotatedEndDist, 1e-3f)
    }

    // ---- Dot Matrix: 14 outer + 3 rotating hub + 1 static axle ----

    @Test
    fun dotMatrixOuterDotsLieOnTheReelCircle() {
        val centerX = 50f
        val centerY = 60f
        val radius = 20f
        val centers = tapeReelDotCenters(centerX, centerY, radius, 0f)
        assertEquals(TAPE_REEL_DOT_COUNT, centers.size)
        assertEquals(14, TAPE_REEL_DOT_COUNT)
        centers.forEach { center ->
            val dx = center.x - centerX
            val dy = center.y - centerY
            assertEquals(radius, sqrt(dx * dx + dy * dy), 1e-3f)
        }
    }

    @Test
    fun dotMatrixHubDotsSitOnTheInnerHubCircle() {
        val radius = 24f
        val centers = tapeReelHubDotCenters(0f, 0f, radius * TAPE_DOT_HUB_FRACTION, 0f)
        assertEquals(TAPE_REEL_HUB_DOT_COUNT, centers.size)
        assertEquals(3, TAPE_REEL_HUB_DOT_COUNT)
        val hubRadius = radius * TAPE_DOT_HUB_FRACTION
        centers.forEach { center ->
            assertEquals(hubRadius, sqrt(center.x * center.x + center.y * center.y), 1e-3f)
        }
        // Hub dots rotate with the reel: 360/3 = 120-degree steps.
        val rotated = tapeReelHubDotCenters(0f, 0f, hubRadius, 120f)
        centers.indices.forEach { index ->
            val next = (index + 1) % centers.size
            assertEquals(centers[next].x, rotated[index].x, 1e-3f)
            assertEquals(centers[next].y, rotated[index].y, 1e-3f)
        }
    }

    @Test
    fun dotMatrixRotationMovesEveryOuterDotAlongTheCircle() {
        val centers = tapeReelDotCenters(0f, 0f, 12f, 0f)
        val rotated = tapeReelDotCenters(0f, 0f, 12f, 36f)
        centers.indices.forEach { index ->
            assertFalse("dot $index must move", centers[index] == rotated[index])
            val dx = rotated[index].x
            val dy = rotated[index].y
            assertEquals(12f, sqrt(dx * dx + dy * dy), 1e-3f)
        }
    }

    // ---- Reel physics: 26 RPM supply, 1.12x take-up, inertia ramps ----

    @Test
    fun supplyReelRunsAtTwentySixRpm() {
        assertEquals(156f, TAPE_SUPPLY_DEG_PER_SEC, 1e-6f)
        // 26 RPM × 360° / 60 s = 156°/s, so degrees-per-second ÷ 6 = RPM.
        assertEquals(26f, TAPE_SUPPLY_DEG_PER_SEC / 6f, 1e-6f)
        assertEquals(1.12f, TAPE_TAKEUP_MULTIPLIER, 1e-6f)
        assertEquals(174.72f, TAPE_TAKEUP_DEG_PER_SEC, 1e-4f)
        assertEquals(
            TAPE_SUPPLY_DEG_PER_SEC * TAPE_TAKEUP_MULTIPLIER,
            TAPE_TAKEUP_DEG_PER_SEC,
            1e-6f,
        )
    }

    @Test
    fun takeupReelSpinsExactlyOnePointOneTwoTimesTheSupply() {
        val supplyStep = tapeReelStepDegrees(velocity = 1f, deltaSeconds = 1f)
        val takeupStep = tapeReelStepDegrees(velocity = 1f, deltaSeconds = 1f, multiplier = TAPE_TAKEUP_MULTIPLIER)
        assertEquals(TAPE_SUPPLY_DEG_PER_SEC, supplyStep, 1e-6f)
        assertEquals(TAPE_TAKEUP_DEG_PER_SEC, takeupStep, 1e-4f)
        assertEquals(TAPE_TAKEUP_MULTIPLIER, takeupStep / supplyStep, 1e-6f)
        // Half velocity and a 0.5s frame scale both reels linearly.
        assertEquals(
            supplyStep / 2f * 0.5f,
            tapeReelStepDegrees(0.5f, 0.5f),
            1e-6f,
        )
        assertEquals(
            takeupStep / 2f * 0.5f,
            tapeReelStepDegrees(0.5f, 0.5f, TAPE_TAKEUP_MULTIPLIER),
            1e-4f,
        )
    }

    @Test
    fun independentTakeupAngleDoesNotSnapBackwardAcrossWrap() {
        var left = 0f
        var right = 0f
        val dt = 0.05f
        repeat(200) {
            val prevRight = right
            left = (left + tapeReelStepDegrees(1f, dt)) % 360f
            right = (right + tapeReelStepDegrees(1f, dt, TAPE_TAKEUP_MULTIPLIER)) % 360f
            val forwardDelta = (right - prevRight + 360f) % 360f
            assertEquals(
                tapeReelStepDegrees(1f, dt, TAPE_TAKEUP_MULTIPLIER),
                forwardDelta,
                1e-3f,
            )
        }
    }

    @Test
    fun spinUpAndCoastRampsAreMirroredEaseOutCurves() {
        assertEquals(0f, tapeVelocityAt(0f, TAPE_SPIN_UP_MS, 0f, 1f), 1e-6f)
        assertEquals(1f, tapeVelocityAt(TAPE_SPIN_UP_MS, TAPE_SPIN_UP_MS, 0f, 1f), 1e-6f)
        assertEquals(1f, tapeVelocityAt(0f, TAPE_COAST_STOP_MS, 1f, 0f), 1e-6f)
        assertEquals(0f, tapeVelocityAt(TAPE_COAST_STOP_MS, TAPE_COAST_STOP_MS, 1f, 0f), 1e-6f)
        // Midpoints: easeOutCubic(0.5) = 0.875, mirrored for the coast.
        assertEquals(0.875f, tapeVelocityAt(TAPE_SPIN_UP_MS / 2f, TAPE_SPIN_UP_MS, 0f, 1f), 1e-5f)
        assertEquals(0.125f, tapeVelocityAt(TAPE_COAST_STOP_MS / 2f, TAPE_COAST_STOP_MS, 1f, 0f), 1e-5f)
        // Past the ramp the velocity holds at the target (no overshoot).
        assertEquals(1f, tapeVelocityAt(900f, TAPE_SPIN_UP_MS, 0f, 1f), 1e-6f)
        assertEquals(0f, tapeVelocityAt(900f, TAPE_COAST_STOP_MS, 1f, 0f), 1e-6f)
        // An interrupted ramp eases from the live velocity, never a snap:
        // at t=0 the velocity is still `from`, and it lands on `target`.
        assertEquals(0.4f, tapeVelocityAt(0f, TAPE_SPIN_UP_MS, 0.4f, 1f), 1e-6f)
        assertEquals(0.4f, tapeVelocityAt(0f, TAPE_COAST_STOP_MS, 0.4f, 0f), 1e-6f)
        assertEquals(0f, tapeVelocityAt(TAPE_COAST_STOP_MS, TAPE_COAST_STOP_MS, 0.4f, 0f), 1e-6f)
        assertEquals(1f, tapeVelocityAt(TAPE_SPIN_UP_MS, TAPE_SPIN_UP_MS, 0.4f, 1f), 1e-6f)
    }

    @Test
    fun velocityStaysInsideZeroOneAcrossBothRamps() {
        var elapsed = 0f
        while (elapsed <= TAPE_COAST_STOP_MS) {
            val up = tapeVelocityAt(elapsed, TAPE_SPIN_UP_MS, 0f, 1f)
            val down = tapeVelocityAt(elapsed, TAPE_COAST_STOP_MS, 1f, 0f)
            assertTrue("spin-up out of range: t=$elapsed", up in 0f..1f)
            assertTrue("coast out of range: t=$elapsed", down in 0f..1f)
            elapsed += 10f
        }
        // The coast decays slower than the spin-up rises (250ms vs 180ms).
        assertTrue(TAPE_COAST_STOP_MS > TAPE_SPIN_UP_MS)
        assertEquals(180f, TAPE_SPIN_UP_MS, 1e-6f)
        assertEquals(250f, TAPE_COAST_STOP_MS, 1e-6f)
        assertEquals(0.001f, TAPE_VELOCITY_EPSILON, 1e-9f)
    }

    // ---- Zero-lag pulse: optimistic tap fires, catch-up dedupes ----

    @Test
    fun pulseHelperStaysSilentWhenNothingChanged() {
        val state = TapePulseDedupeState(
            lastHandledMarkerCount = 2,
            lastHandledTrigger = 1,
            pendingOptimisticPulses = 0,
        )
        val outcome = tapePulseObserve(state, pulseTrigger = 1, markerCount = 2)
        assertFalse(outcome.firePulse)
        assertEquals(state, outcome.state)
    }

    @Test
    fun inSheetTapFiresImmediatelyAndArmsOnePendingPulse() {
        val state = TapePulseDedupeState(lastHandledMarkerCount = 0, lastHandledTrigger = 0, pendingOptimisticPulses = 0)
        val outcome = tapePulseObserve(state, pulseTrigger = 1, markerCount = 0)
        assertTrue("the tap must pulse on its own frame", outcome.firePulse)
        assertEquals(1, outcome.state.pendingOptimisticPulses)
        assertEquals(1, outcome.state.lastHandledTrigger)
        assertEquals(0, outcome.state.lastHandledMarkerCount)
    }

    @Test
    fun markerCatchUpAfterAnInSheetTapDedupesWithoutRefiring() {
        val armed = TapePulseDedupeState(
            lastHandledMarkerCount = 0,
            lastHandledTrigger = 1,
            pendingOptimisticPulses = 1,
        )
        val outcome = tapePulseObserve(armed, pulseTrigger = 1, markerCount = 1)
        assertFalse("the catch-up must not double-fire", outcome.firePulse)
        assertEquals(0, outcome.state.pendingOptimisticPulses)
        assertEquals(1, outcome.state.lastHandledMarkerCount)
    }

    @Test
    fun externalMarkerDropWithNothingPendingStillFires() {
        val idle = TapePulseDedupeState(
            lastHandledMarkerCount = 1,
            lastHandledTrigger = 0,
            pendingOptimisticPulses = 0,
        )
        val outcome = tapePulseObserve(idle, pulseTrigger = 0, markerCount = 2)
        assertTrue("a widget/Essential-Key drop must pulse", outcome.firePulse)
        assertEquals(0, outcome.state.pendingOptimisticPulses)
        assertEquals(2, outcome.state.lastHandledMarkerCount)
    }

    @Test
    fun twoTapsThenOneCatchUpConsumesOnlyOnePendingPulse() {
        var state = TapePulseDedupeState(0, 0, 0)
        state = tapePulseObserve(state, pulseTrigger = 1, markerCount = 0).state
        state = tapePulseObserve(state, pulseTrigger = 2, markerCount = 0).state
        assertEquals(2, state.pendingOptimisticPulses)
        val catchUp = tapePulseObserve(state, pulseTrigger = 2, markerCount = 1)
        assertFalse(catchUp.firePulse)
        assertEquals(1, catchUp.state.pendingOptimisticPulses)
        // The second marker's catch-up dedupes the remaining pending pulse.
        val second = tapePulseObserve(catchUp.state, pulseTrigger = 2, markerCount = 2)
        assertFalse(second.firePulse)
        assertEquals(0, second.state.pendingOptimisticPulses)
    }

    // ---- MARKERS card: slot 0 is always the add control ----

    @Test
    fun markerRowPinsTheAddControlAtSlotZero() {
        val empty = tapeMarkerRowSlots(emptyList())
        assertEquals(1, empty.size)
        assertTrue(empty[0].isAddControl)
        assertNull(empty[0].stamp)

        val slots = tapeMarkerRowSlots(
            listOf(
                MeetingMarker("m0", 8_000, ""),
                MeetingMarker("m1", 19_000, "ignored label"),
            ),
        )
        assertEquals(3, slots.size)
        assertTrue(slots[0].isAddControl)
        assertNull(slots[0].stamp)
        // Read-only mono stamps follow the add control, in order.
        assertEquals("00:08", slots[1].stamp)
        assertFalse(slots[1].isAddControl)
        assertEquals("00:19", slots[2].stamp)
        assertFalse(slots[2].isAddControl)
    }

    @Test
    fun canAddTapeMarkerBlocksDuplicateSecondsAndInactiveSessions() {
        val existing = listOf(MeetingMarker("m0", 5_000, ""))
        assertFalse(canAddTapeMarker(active = false, elapsedMs = 0L, markers = emptyList()))
        assertTrue(canAddTapeMarker(active = true, elapsedMs = 4_999L, markers = existing))
        assertFalse(canAddTapeMarker(active = true, elapsedMs = 5_000L, markers = existing))
        assertFalse(canAddTapeMarker(active = true, elapsedMs = 5_400L, markers = existing))
        assertTrue(canAddTapeMarker(active = true, elapsedMs = 6_000L, markers = existing))
    }
}