package dev.essencia.mobile.library

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Strict JVM fake for the [AudioPlaybackTransport] OS seam. Like the
 * real `MediaPlayer` it throws `IllegalStateException` if `start()`
 * runs before the prepared callback landed, so a controller that ever
 * skips its prepared gate hits the throw instead of lying about
 * playing. Every call is counted so tests can prove the guarded path
 * never reached the transport at all, and the callbacks are driven by
 * hand (the real ones fire from the MediaPlayer's native thread).
 */
private class FakePlaybackTransport(
    private val prepareThrows: Boolean = false,
    private val startThrows: Boolean = false,
    private val releaseThrows: Boolean = false,
    private val preparedDurationMs: Int? = null,
    private val refuseSpeeds: Boolean = false,
) : AudioPlaybackTransport {
    override var onPrepared: ((durationMs: Int) -> Unit)? = null
    override var onCompleted: (() -> Unit)? = null
    override var onError: (() -> Unit)? = null

    var preparedFired = false
        private set
    /** True when [prepare] observed all three callbacks already wired. */
    var callbacksWiredAtPrepare = false
        private set
    /** Counts every entry into start(), before the throw checks: the
     *  guard tests assert this stays 0 on an early press. */
    var startAttempts = 0
        private set
    var startCalls = 0
        private set
    var pauseCalls = 0
        private set
    var seekCalls = listOf<Int>()
        private set
    var speedCalls = listOf<Float>()
        private set
    var lastSpeed = 1f
        private set
    var resetCalls = 0
        private set
    var releaseCalls = 0
        private set
    var position = 0

    override fun prepare(path: String) {
        callbacksWiredAtPrepare =
            onPrepared != null &&
            onCompleted != null &&
            onError != null
        if (prepareThrows) throw IllegalStateException("corrupt file")
        // Like a fast MediaPlayer, onPrepared can land inside prepare.
        preparedDurationMs?.let { firePrepared(it) }
    }

    fun firePrepared(durationMs: Int) {
        preparedFired = true
        onPrepared?.invoke(durationMs)
    }

    fun fireCompleted() {
        onCompleted?.invoke()
    }

    fun fireError() {
        onError?.invoke()
    }

    override fun start() {
        startAttempts++
        if (!preparedFired) throw IllegalStateException("start() before onPrepared")
        if (startThrows) throw IllegalStateException("start() failed")
        startCalls++
    }

    override fun pause() {
        pauseCalls++
    }

    override fun seekTo(ms: Int) {
        seekCalls = seekCalls + ms
    }

    override fun setSpeed(speed: Float): Boolean {
        speedCalls = speedCalls + speed
        if (refuseSpeeds && speed != 1f) return false
        lastSpeed = speed
        return true
    }

    override fun reset() {
        resetCalls++
    }

    override val currentPosition: Int
        get() = position

    override fun release() {
        releaseCalls++
        if (releaseThrows) throw IllegalStateException("double release")
    }
}

/** Player math + source resolution (desktop parity): MM:SS clock,
 *  clamped fraction/seek, audio_path-before-blob precedence — plus
 *  stateful tests over the REAL playback path (the same
 *  [AudioPlaybackController] + [openPlaybackController] the composable runs):
 *  a strict fake proves the prepared gate, the error quarter, the
 *  completion rewind and the release-on-failed-setup cleanup. */
class VoiceMemoPlayerTest {

    @Test
    fun clockTruncatesAndRolloverPastAnHour() {
        assertEquals("00:00", formatAudioClock(0))
        assertEquals("00:27", formatAudioClock(27_999))
        assertEquals("01:05", formatAudioClock(65_000))
        // Meeting rollover: 1h 1m 1s reads H:MM:SS, never 61:01.
        assertEquals("1:01:01", formatAudioClock(3_661_000))
        assertEquals("2:30:00", formatAudioClock(9_000_000))
        assertEquals("00:00", formatAudioClock(-5_000))
    }

    @Test
    fun fractionClampsToDuration() {
        assertEquals(0f, audioFraction(500, 0))
        assertEquals(0.5f, audioFraction(500, 1000), 0.001f)
        assertEquals(1f, audioFraction(5000, 1000), 0.001f)
    }

    @Test
    fun seekClampsToDuration() {
        assertEquals(500, audioSeekMs(0.5f, 1000))
        assertEquals(1000, audioSeekMs(2f, 1000))
        assertEquals(0, audioSeekMs(-1f, 1000))
        assertEquals(0, audioSeekMs(0.5f, 0))
    }

    @Test
    fun seekFractionFromOffsetClampsToRail() {
        assertEquals(0f, seekFractionFromOffset(0f, 100f), 0.001f)
        assertEquals(0.5f, seekFractionFromOffset(50f, 100f), 0.001f)
        assertEquals(1f, seekFractionFromOffset(250f, 100f), 0.001f)
        assertEquals(0f, seekFractionFromOffset(-10f, 100f), 0.001f)
        assertEquals(0f, seekFractionFromOffset(50f, 0f), 0.001f)
    }

    @Test
    fun playGateRequiresPreparedAndSuccessfulStart() {
        // Early tap before prepareAsync landed: must not claim Play.
        assertEquals("error", playerPlaybackOutcome(playing = false, prepared = false, startSucceeded = false))
        // Prepared but start() threw (corrupt/errored transport).
        assertEquals("error", playerPlaybackOutcome(playing = false, prepared = true, startSucceeded = false))
        // A start can succeed even after an error callback fired —
        // the composable passes prepared=false in that case.
        assertEquals("error", playerPlaybackOutcome(playing = false, prepared = false, startSucceeded = true))
        // The only Play path: prepared AND start succeeded.
        assertEquals("play", playerPlaybackOutcome(playing = false, prepared = true, startSucceeded = true))
        // While playing, the press is a pause regardless of transport state.
        assertEquals("pause", playerPlaybackOutcome(playing = true, prepared = true, startSucceeded = true))
        assertEquals("pause", playerPlaybackOutcome(playing = true, prepared = false, startSucceeded = false))
    }

    @Test
    fun resolvePrefersExistingAudioPathThenBlob() {
        val local = File.createTempFile("voice", ".wav")
        val blobDir = File.createTempFile("blobs", "").apply { delete() }
        blobDir.mkdirs()
        val blob = File(blobDir, "abc123").apply { writeBytes(byteArrayOf(1)) }
        try {
            assertEquals(
                local.absoluteFile,
                resolvePlayableAudio(local.absolutePath, "abc123", blobDir)?.absoluteFile,
            )
            assertEquals(
                blob.absoluteFile,
                resolvePlayableAudio("/nonexistent/memo.wav", "abc123", blobDir)?.absoluteFile,
            )
            assertNull(resolvePlayableAudio(null, "missing", blobDir))
            assertNull(resolvePlayableAudio(null, null, blobDir))
            assertNull(resolvePlayableAudio(null, "abc123", null))
        } finally {
            local.delete()
            blob.delete()
            blobDir.delete()
        }
    }

    @Test
    fun setupThrowReleasesTransportAndNeverHandsOutAHalfBuiltOne() {
        val fake = FakePlaybackTransport(prepareThrows = true)
        assertNull(openPlaybackController(File("corrupt.wav")) { fake })
        assertEquals(1, fake.releaseCalls)
        // A throwing release during cleanup must not escape either.
        val strictRelease = FakePlaybackTransport(prepareThrows = true, releaseThrows = true)
        assertNull(openPlaybackController(File("corrupt.wav")) { strictRelease })
        assertEquals(1, strictRelease.releaseCalls)
    }

    @Test
    fun callbacksAreWiredBeforePrepareRuns() {
        val fake = FakePlaybackTransport(preparedDurationMs = 1_500)
        val controller = openPlaybackController(File("memo.wav")) { fake }
        assertNotNull(controller)
        assertTrue(fake.callbacksWiredAtPrepare)
        // The prepared callback fired from inside prepare() and the
        // controller already recorded it: wiring ran before prepare.
        assertTrue(controller!!.prepared)
        assertEquals(1_500, controller.durationMs)
    }

    @Test
    fun earlyPressBeforePreparedNeverTouchesStart() {
        val fake = FakePlaybackTransport()
        val controller = openPlaybackController(File("memo.wav")) { fake }
        assertNotNull(controller)
        // The strict fake THROWS from start() before onPrepared: the
        // controller's prepared gate must keep it out of the transport
        // entirely — an attempt reaching the fake is a guard bug even
        // though runCatching would swallow the crash.
        assertFalse(controller!!.togglePlay())
        assertEquals(0, fake.startAttempts)
        assertEquals(0, fake.pauseCalls)
        assertFalse(controller.playing)
    }

    @Test
    fun playPauseResumeRoundTripThroughTransport() {
        val fake = FakePlaybackTransport()
        val controller = openPlaybackController(File("memo.wav")) { fake }!!
        fake.firePrepared(5_000)
        assertTrue(controller.prepared)
        assertEquals(5_000, controller.durationMs)

        assertTrue(controller.togglePlay())
        assertTrue(controller.playing)
        assertEquals(1, fake.startAttempts)
        assertEquals(1, fake.startCalls)

        fake.position = 1_200
        assertFalse(controller.togglePlay())
        assertFalse(controller.playing)
        assertEquals(1, fake.pauseCalls)
        assertEquals(1_200, controller.positionMs)

        assertTrue(controller.togglePlay())
        assertTrue(controller.playing)
        assertEquals(2, fake.startCalls)
    }

    @Test
    fun completionParksCursorAndReplayRewindsToZero() {
        val fake = FakePlaybackTransport()
        val controller = openPlaybackController(File("memo.wav")) { fake }!!
        fake.firePrepared(4_000)
        assertTrue(controller.togglePlay())
        fake.position = 4_000
        controller.refreshPosition()
        assertEquals(4_000, controller.positionMs)

        fake.fireCompleted()
        assertFalse(controller.playing)
        assertEquals(4_000, controller.positionMs)

        // EOF press replays from the start, like desktop.
        assertTrue(controller.togglePlay())
        assertTrue(controller.playing)
        assertEquals(listOf(0), fake.seekCalls)
        assertEquals(0, controller.positionMs)
        assertEquals(2, fake.startCalls)
    }

    @Test
    fun errorCallbackQuartersTransportAndReset() {
        val fake = FakePlaybackTransport()
        val controller = openPlaybackController(File("memo.wav")) { fake }!!
        fake.firePrepared(1_000)
        fake.fireError()
        assertTrue(controller.errored)
        assertFalse(controller.playing)
        assertEquals(1, fake.resetCalls)
        // An errored transport stays honest idle even though it was
        // prepared: no seek, no start.
        assertFalse(controller.togglePlay())
        assertEquals(0, fake.startAttempts)
        assertEquals(0, fake.seekCalls.size)
        assertFalse(controller.playing)
    }

    @Test
    fun startFailureKeepsPlayingFalse() {
        val fake = FakePlaybackTransport(startThrows = true)
        val controller = openPlaybackController(File("memo.wav")) { fake }!!
        fake.firePrepared(1_000)
        assertFalse(controller.togglePlay())
        assertFalse(controller.playing)
        assertEquals(1, fake.startAttempts)
        assertEquals(0, fake.startCalls)
    }

    @Test
    fun positionPollingClampsNegativeReadouts() {
        val fake = FakePlaybackTransport()
        val controller = openPlaybackController(File("memo.wav")) { fake }!!
        fake.firePrepared(1_000)
        fake.position = -5
        controller.refreshPosition()
        assertEquals(0, controller.positionMs)
        fake.position = 700
        controller.refreshPosition()
        assertEquals(700, controller.positionMs)
    }

    @Test
    fun prePreparedSeekAppliesOnceWhenPrepared() {
        val fake = FakePlaybackTransport()
        val controller = openPlaybackController(File("memo.wav")) { fake }!!
        // A pre-prepared marker tap queues instead of vanishing…
        controller.seekTo(500)
        assertEquals(0, fake.seekCalls.size)
        // …and applies exactly once when prepare lands (clamped).
        fake.firePrepared(1_000)
        assertEquals(listOf(500), fake.seekCalls)
        assertEquals(500, controller.positionMs)
        fake.firePrepared(1_000)
        assertEquals("pending seek must clear", listOf(500), fake.seekCalls)
    }

    @Test
    fun prePreparedSeekClampsToThePreparedDuration() {
        val fake = FakePlaybackTransport()
        val controller = openPlaybackController(File("memo.wav")) { fake }!!
        controller.seekTo(5_000)
        fake.firePrepared(1_000)
        assertEquals(listOf(1_000), fake.seekCalls)
        assertEquals(1_000, controller.positionMs)
    }

    @Test
    fun seekClampsToKnownDuration() {
        val fake = FakePlaybackTransport()
        val controller = openPlaybackController(File("memo.wav")) { fake }!!
        fake.firePrepared(1_000)
        // A marker past EOF clamps to the duration, never past it.
        controller.seekTo(5_000)
        assertEquals(listOf(1_000), fake.seekCalls)
        assertEquals(1_000, controller.positionMs)
        controller.seekTo(-500)
        assertEquals(listOf(1_000, 0), fake.seekCalls)
        assertEquals(0, controller.positionMs)
    }

    @Test
    fun seekAfterErrorIsLockedOut() {
        val fake = FakePlaybackTransport()
        val controller = openPlaybackController(File("memo.wav")) { fake }!!
        fake.firePrepared(1_000)
        fake.fireError()
        controller.seekTo(300)
        assertEquals(0, fake.seekCalls.size)
        assertEquals(0, controller.positionMs)
    }

    @Test
    fun seekByClampsAndRespectsPreparedAndErrorGates() {
        val fake = FakePlaybackTransport()
        val controller = openPlaybackController(File("memo.wav")) { fake }!!
        // Pre-prepare: no-op.
        controller.seekBy(10_000)
        assertEquals(0, fake.seekCalls.size)

        fake.firePrepared(25_000)
        controller.seekBy(10_000)
        assertEquals(10_000, controller.positionMs)
        controller.seekBy(30_000)
        assertEquals(25_000, controller.positionMs)
        controller.seekBy(-40_000)
        assertEquals(0, controller.positionMs)

        fake.fireError()
        controller.seekBy(10_000)
        assertEquals(0, controller.positionMs)
    }

    @Test
    fun balancedTransportOffsetCentersUntilEdgeZonesOverflow() {
        // Dead center while both zones + gap clear: (300-100)/2 = 100
        // beats the right clamp (300-60-8-100) = 132 and the left clamp
        // (40+8) = 48.
        assertEquals(100, computeBalancedTransportOffsetX(300, 40, 100, 60, 8))
        // A wide total zone pulls the group left: the right clamp
        // (300-120-8-100) = 72 wins over dead center 100.
        assertEquals(72, computeBalancedTransportOffsetX(300, 40, 100, 120, 8))
        // A wide elapsed zone makes the clamp range empty (zones + gap
        // exceed the row): keep the 0-floored dead center, never throw.
        assertEquals(100, computeBalancedTransportOffsetX(300, 240, 100, 60, 8))
        // Tight 360dp (1080px) hour-long roll-over: zones + transport
        // exceed the row -> the clamp range is empty, so the group
        // keeps the 0-floored dead center (never negative, never
        // throws).
        assertEquals(
            240,
            computeBalancedTransportOffsetX(1080, 200, 600, 400, 8),
        )
        // Zero overlap guarantee: dead center 390 stays inside the
        // clear region [208, 572], so the transport never crosses
        // either zone edge + gap.
        assertEquals(
            390,
            computeBalancedTransportOffsetX(1080, 200, 300, 200, 8),
        )
        // Degenerate zero-width row stays 0.
        assertEquals(0, computeBalancedTransportOffsetX(0, 0, 0, 0, 0))
    }

    @Test
    fun playbackSpeedHelpersFormatAndCycle() {
        assertEquals(listOf(1.0f, 1.25f, 1.5f, 2.0f), PLAYBACK_SPEEDS)
        assertEquals("1x", formatPlaybackSpeed(1.0f))
        assertEquals("1.25x", formatPlaybackSpeed(1.25f))
        assertEquals("1.5x", formatPlaybackSpeed(1.5f))
        assertEquals("2x", formatPlaybackSpeed(2.0f))

        assertEquals(1.25f, nextPlaybackSpeed(1.0f))
        assertEquals(1.5f, nextPlaybackSpeed(1.25f))
        assertEquals(2.0f, nextPlaybackSpeed(1.5f))
        assertEquals(1.0f, nextPlaybackSpeed(2.0f))
        // Unknown values restart cleanly at 1x.
        assertEquals(1.0f, nextPlaybackSpeed(0.75f))
    }

    @Test
    fun cycleSpeedWalksAllStepsWithoutAutoPlayAndPersistsAcrossPauseAndSeek() {
        val fake = FakePlaybackTransport()
        val controller = openPlaybackController(File("memo.wav")) { fake }!!
        fake.firePrepared(60_000)

        // Cycling while paused does not start playback.
        controller.cycleSpeed()
        assertEquals(1.25f, controller.speed)
        assertFalse(controller.playing)
        assertEquals(0, fake.startAttempts)

        // Starting keeps the queued speed and re-asserts it.
        assertTrue(controller.togglePlay())
        assertEquals(1.25f, controller.speed)
        assertEquals(1.25f, fake.lastSpeed)

        // Step through 1.5x -> 2x -> 1x while playing.
        controller.cycleSpeed()
        assertEquals(1.5f, controller.speed)
        controller.seekTo(15_000)
        assertEquals(1.5f, controller.speed)
        assertTrue(controller.togglePlay().not()) // pause
        assertEquals(1.5f, controller.speed)
        assertTrue(controller.togglePlay()) // resume
        assertEquals(1.5f, controller.speed)
        controller.cycleSpeed()
        assertEquals(2.0f, controller.speed)
        controller.cycleSpeed()
        assertEquals(1.0f, controller.speed)
    }

    @Test
    fun cycleSpeedFallsBackTo1xWhenTransportRefusesRate() {
        val fake = FakePlaybackTransport(refuseSpeeds = true)
        val controller = openPlaybackController(File("memo.wav")) { fake }!!
        fake.firePrepared(10_000)
        assertTrue(controller.togglePlay())
        controller.cycleSpeed()
        assertEquals(1.0f, controller.speed)
        assertEquals(1.0f, fake.lastSpeed)
    }

    @Test
    fun newControllerResetsSpeedTo1x() {
        val first = FakePlaybackTransport()
        val c1 = openPlaybackController(File("a.wav")) { first }!!
        first.firePrepared(10_000)
        c1.cycleSpeed()
        c1.cycleSpeed()
        assertEquals(1.5f, c1.speed)

        val second = FakePlaybackTransport()
        val c2 = openPlaybackController(File("b.wav")) { second }!!
        assertEquals(1.0f, c2.speed)
    }

    @Test
    fun cycleSpeedIsLockedOutAfterErrorAndErrorResetsSpeed() {
        val fake = FakePlaybackTransport()
        val controller = openPlaybackController(File("memo.wav")) { fake }!!
        fake.firePrepared(10_000)
        controller.cycleSpeed()
        assertEquals(1.25f, controller.speed)
        fake.fireError()
        assertEquals(1.0f, controller.speed)
        val callsBefore = fake.speedCalls.size
        controller.cycleSpeed()
        assertEquals(callsBefore, fake.speedCalls.size)
        assertEquals(1.0f, controller.speed)
    }
}
