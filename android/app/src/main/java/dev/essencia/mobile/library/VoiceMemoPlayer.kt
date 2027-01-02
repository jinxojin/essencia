package dev.essencia.mobile.library

import android.media.MediaPlayer
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.essencia.mobile.theme.EssenciaIcons
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import dev.essencia.mobile.theme.UiIcon
import java.io.File
import kotlinx.coroutines.delay

/** Monospace clock mirroring desktop `format_mm_ss`: truncated seconds,
 *  zero-padded minutes below one hour; `H:MM:SS` rollover at one hour and
 *  above (hours not zero-padded, meeting recordings run long). */
internal fun formatAudioClock(ms: Long): String {
    val totalSecs = ms.coerceAtLeast(0L) / 1000
    return if (totalSecs >= 3600) {
        "%d:%02d:%02d".format(totalSecs / 3600, (totalSecs % 3600) / 60, totalSecs % 60)
    } else {
        "%02d:%02d".format(totalSecs / 60, totalSecs % 60)
    }
}

/** Playback fraction for the seek slider; 0 until a duration is known. */
internal fun audioFraction(positionMs: Int, durationMs: Int): Float =
    if (durationMs <= 0) 0f else (positionMs.toFloat() / durationMs).coerceIn(0f, 1f)

/** Seek target for a slider fraction, clamped to the known duration. */
internal fun audioSeekMs(fraction: Float, durationMs: Int): Int =
    (durationMs * fraction.coerceIn(0f, 1f)).toInt().coerceIn(0, durationMs.coerceAtLeast(0))

/** Fraction for a pointer x-position on the seek rail, clamped 0..1. */
internal fun seekFractionFromOffset(xPx: Float, widthPx: Float): Float =
    if (widthPx <= 0f) 0f else (xPx / widthPx).coerceIn(0f, 1f)

/** Transport outcome for a play/pause press: `pause` while playing;
 *  `error` when a start attempt fails or nothing was ever prepared
 *  (corrupt file — the player must show the honest idle state, never
 *  a lie about playing); `play` only when prepared and the start
 *  succeeded. The state table [AudioPlaybackController.togglePlay]
 *  walks lives here as a pure decision, JVM-tested without Robolectric. */
internal fun playerPlaybackOutcome(
    playing: Boolean,
    prepared: Boolean,
    startSucceeded: Boolean,
): String = when {
    playing -> "pause"
    !prepared || !startSucceeded -> "error"
    else -> "play"
}

/** Playback speeds the speed pill cycles through, in order. */
internal val PLAYBACK_SPEEDS: List<Float> = listOf(1.0f, 1.25f, 1.5f, 2.0f)

/** Short label for a playback speed: `1x`, `1.25x`, `1.5x`, `2x`. */
internal fun formatPlaybackSpeed(speed: Float): String {
    val text = "%.2f".format(java.util.Locale.ROOT, speed).trimEnd('0').trimEnd('.')
    return "${text}x"
}

/** The speed after [current] in [PLAYBACK_SPEEDS]; wraps 2x back to 1x.
 *  An unknown value restarts the cycle at 1x. */
internal fun nextPlaybackSpeed(current: Float): Float {
    val index = PLAYBACK_SPEEDS.indexOfFirst { kotlin.math.abs(it - current) < 0.001f }
    return if (index < 0) PLAYBACK_SPEEDS.first() else PLAYBACK_SPEEDS[(index + 1) % PLAYBACK_SPEEDS.size]
}

/**
 * The locally playable file for a voice capture, desktop-style: the
 * device-local `audio_path` when it still exists, else the synced
 * `audio_asset` blob under [blobDir]. Null when neither is on this
 * device (the inspector then shows the honest duration cue only).
 */
internal fun resolvePlayableAudio(
    audioPath: String?,
    audioAsset: String?,
    blobDir: File?,
): File? {
    audioPath?.let { if (File(it).isFile) return File(it) }
    if (blobDir != null && !audioAsset.isNullOrBlank()) {
        val blob = File(blobDir, audioAsset)
        if (blob.isFile) return blob
    }
    return null
}

/**
 * The OS seam around `MediaPlayer` (ADR-0008 §7): the inspector's
 * transport is reached through this interface, so
 * [AudioPlaybackController]'s prepared/error/completion state machine
 * is JVM-testable with strict fakes — no Robolectric. Callbacks are
 * wired before [prepare] and fire like the MediaPlayer listeners do,
 * from the framework's own thread.
 */
internal interface AudioPlaybackTransport {

    /** Fires once with the duration in ms when `onPrepared` lands. */
    var onPrepared: ((durationMs: Int) -> Unit)?

    /** Fires when playback reached EOF. */
    var onCompleted: (() -> Unit)?

    /** Fires when the framework reported a decode error. */
    var onError: (() -> Unit)?

    /** setDataSource + prepareAsync; throws when the file cannot be
     *  opened or decoded (corrupt memo). */
    fun prepare(path: String)

    /** May throw if nothing is prepared yet, like MediaPlayer's
     *  IllegalStateException — the controller's prepared gate is what
     *  keeps it from ever firing that way. */
    fun start()

    fun pause()

    fun seekTo(ms: Int)

    /** Set the playback rate. Returns false when the device refuses the
     *  rate (some OEM builds); the transport then runs at 1x. Must not
     *  start or resume playback. */
    fun setSpeed(speed: Float): Boolean

    /** Live play cursor in ms, clamped to 0 by the controller. */
    val currentPosition: Int

    fun reset()

    /** Idempotent framework release; framework never throws. */
    fun release()
}

/** Device default: one `MediaPlayer` per inspector open, released when
 *  the sheet leaves composition. */
private class MediaPlayerAudioTransport : AudioPlaybackTransport {
    private val player = MediaPlayer()
    override var onPrepared: ((durationMs: Int) -> Unit)? = null
    override var onCompleted: (() -> Unit)? = null
    override var onError: (() -> Unit)? = null

    override fun prepare(path: String) {
        player.setDataSource(path)
        player.setOnPreparedListener { mp -> onPrepared?.invoke(mp.duration) }
        player.setOnCompletionListener { onCompleted?.invoke() }
        player.setOnErrorListener { _, _, _ ->
            // Handled: the controller quarters the transport — staying
            // idle and honest instead of lying about playing.
            onError?.invoke()
            true
        }
        player.prepareAsync()
    }

    /** Requested rate. Rate params are set only while playing: on
     *  Android, setting them on a paused player can resume playback. */
    private var pendingSpeed = 1f
    private var appliedSpeed = 1f

    private fun applyRate(rate: Float): Boolean = runCatching {
        player.playbackParams = player.playbackParams.setSpeed(rate)
    }.isSuccess

    /** Push [pendingSpeed] to the player. A refused rate drops back to
     *  1x: [appliedSpeed] then tracks what the player really runs at
     *  (1x when the reset lands, else the last accepted rate). */
    private fun applyPendingSpeed(): Boolean {
        if (pendingSpeed == appliedSpeed) return true
        val target = pendingSpeed
        if (applyRate(target)) {
            appliedSpeed = target
            return true
        }
        pendingSpeed = 1f
        if (appliedSpeed != 1f && applyRate(1f)) appliedSpeed = 1f
        return false
    }

    override fun setSpeed(speed: Float): Boolean {
        pendingSpeed = speed
        val playing = runCatching { player.isPlaying }.getOrDefault(false)
        return if (playing) applyPendingSpeed() else true
    }

    override fun start() {
        player.start()
        applyPendingSpeed()
    }

    override fun pause() = player.pause()
    override fun seekTo(ms: Int) = player.seekTo(ms)
    override val currentPosition: Int get() = player.currentPosition
    override fun reset() {
        pendingSpeed = 1f
        appliedSpeed = 1f
        player.reset()
    }

    override fun release() = player.release()
}

/** Build a transport for [file], wire the controller callbacks
 *  (`onPrepared`, `onCompleted`, `onError`), then prepare. Callbacks
 *  are attached before `prepare()` because `prepareAsync` can land a
 *  callback before the call returns; a throwing setup (corrupt .wav)
 *  releases the transport and yields null. */
internal fun openPlaybackController(
    file: File,
    onStateChanged: () -> Unit = {},
    factory: () -> AudioPlaybackTransport,
): AudioPlaybackController? {
    val transport = runCatching(factory).getOrNull() ?: return null
    val controller = AudioPlaybackController(transport, onStateChanged)
    if (runCatching { transport.prepare(file.absolutePath) }.isFailure) {
        controller.release()
        return null
    }
    return controller
}

/**
 * The play/pause/seek state machine behind the inspector player —
 * THE real transport path the composable drives, so the honest-idle
 * gate ([playerPlaybackOutcome]) is testable against stateful fakes,
 * not only the pure helper: an early press before `onPrepared` never
 * reaches [AudioPlaybackTransport.start] at all (the strict fake in
 * VoiceMemoPlayerTest throws there, like the real MediaPlayer), an
 * error callback quarters the transport, EOF parks the cursor, and
 * replay rewinds to zero. [onStateChanged] lets the host recompose
 * when listeners land off the UI thread.
 */
internal class AudioPlaybackController(
    private val transport: AudioPlaybackTransport,
    private val onStateChanged: () -> Unit = {},
) {

    var playing = false
        private set
    var prepared = false
        private set
    var errored = false
        private set
    var durationMs = 0
        private set
    var positionMs = 0
        private set

    /** Current playback rate; always one of [PLAYBACK_SPEEDS]. Resets to
     *  1x with a new controller (the host scopes it to the file). */
    var speed = 1f
        private set

    /** A marker seek requested before prepare (the inspector queues
      *  pre-prepared marker taps): applied — clamped to the known
      *  duration — exactly once when `onPrepared` lands, then cleared. */
    private var pendingSeekMs: Int? = null

    init {
        transport.onPrepared = { duration ->
            prepared = true
            durationMs = duration.coerceAtLeast(0)
            val pending = pendingSeekMs
            pendingSeekMs = null
            if (pending != null && durationMs > 0) {
                val clamped = pending.coerceIn(0, durationMs)
                runCatching { transport.seekTo(clamped) }
                positionMs = clamped
            }
            onStateChanged()
        }
        transport.onCompleted = {
            playing = false
            positionMs = durationMs
            onStateChanged()
        }
        transport.onError = {
            // Undecodable stream: leave the transport idle and honest
            // — the fallback label keeps the duration cue.
            errored = true
            playing = false
            speed = 1f
            runCatching { transport.reset() }
            onStateChanged()
        }
    }

    /** The press handler; returns whether the transport plays after
     *  it. An early tap (before prepareAsync landed) or a press on an
     *  errored transport must not touch seek/start and must not claim
     *  Play — the gate here is the `error` row of
     *  [playerPlaybackOutcome]. */
    fun togglePlay(): Boolean {
        if (playing) {
            runCatching { transport.pause() }
            positionMs = runCatching { transport.currentPosition }
                .getOrDefault(positionMs)
                .coerceAtLeast(0)
            playing = false
            onStateChanged()
            return false
        }
        if (!prepared || errored) return false
        if (durationMs > 0 && positionMs >= durationMs) {
            runCatching { transport.seekTo(0) }
            positionMs = 0
        }
        playing = runCatching { transport.start() }.isSuccess
        // Re-assert the rate once playing: a paused change was only queued.
        if (playing && speed != 1f && !runCatching { transport.setSpeed(speed) }.getOrDefault(false)) {
            speed = 1f
            runCatching { transport.setSpeed(1f) }
        }
        onStateChanged()
        return playing
    }

    /** Step the speed 1x, 1.25x, 1.5x, 2x, 1x. Keeps the play state and
     *  cursor; a paused change stays paused. When the device refuses the
     *  rate the player drops to 1x and shows it. */
    fun cycleSpeed() {
        if (errored) return
        val next = nextPlaybackSpeed(speed)
        val ok = runCatching { transport.setSpeed(next) }.getOrDefault(false)
        speed = if (ok) next else 1f
        if (!ok) runCatching { transport.setSpeed(1f) }
        onStateChanged()
    }

    /** Seek [ms] into a known duration. Before prepare (and not errored)
      *  the request queues and applies on prepare; after an error there
      *  is no live transport to seek and no lie to commit. */
    fun seekTo(ms: Int) {
        if (errored) return
        if (!prepared) {
            // Pre-prepared marker tap: queue it, apply on prepare.
            pendingSeekMs = ms
            return
        }
        if (durationMs <= 0) return
        val clamped = ms.coerceIn(0, durationMs)
        runCatching { transport.seekTo(clamped) }
        positionMs = clamped
        onStateChanged()
    }

    /** Relative seek (e.g. `-10_000` / `+10_000`), clamped to `0..durationMs`.
     *  No-op before prepare, after error, or with unknown duration. */
    fun seekBy(deltaMs: Int) {
        if (!prepared || errored || durationMs <= 0) return
        seekTo((positionMs + deltaMs).coerceIn(0, durationMs))
    }

    /** Poll the live cursor (the 250 ms ticker); a throwing or
     *  negative framework readout keeps the last honest position. */
    fun refreshPosition() {
        positionMs = runCatching { transport.currentPosition }
            .getOrDefault(positionMs)
            .coerceAtLeast(0)
        onStateChanged()
    }

    fun release() {
        runCatching { transport.release() }
    }
}

/** Horizontal offset of the transport group inside the balanced
 *  3-zone transport row (2026-12-30 Pass 1.4, replacing Pass 1.2's
 *  right-timer-only clamp): dead-center while both the left elapsed
 *  and right total zones plus the `sm` gaps stay clear, then clamped
 *  inside `[left + gap, total - right - gap - transport]` (coerced to
 *  0 on overflow) so elapsed, transport, and total never overlap even
 *  on hour-long recordings at 360dp. Pure — JVM-tested. */
internal fun computeBalancedTransportOffsetX(
    totalWidthPx: Int,
    leftWidthPx: Int,
    transportWidthPx: Int,
    rightWidthPx: Int,
    gapPx: Int,
): Int {
    val lower = (leftWidthPx + gapPx).coerceAtLeast(0)
    val upper = (totalWidthPx - rightWidthPx - gapPx - transportWidthPx).coerceAtLeast(0)
    // Over-constrained (zones + gap wider than the row): keep dead
    // center, floored — `coerceIn` would throw on an empty range.
    if (upper < lower) return ((totalWidthPx - transportWidthPx) / 2).coerceAtLeast(0)
    return ((totalWidthPx - transportWidthPx) / 2).coerceIn(lower, upper)
}

/**
 * Inline voice memo player (desktop `voice_memo_player`, mobile form,
 * two-row layout 2026-12-30 Pass 1.2): the seek rail takes the full
 * width on row 1; row 2 centers [-10s] [Play/Pause] [+10s] via
 * [computeTransportOffsetX] and pins the mono muted `MM:SS / MM:SS`
 * timer at the right edge (maxLines = 1). The seek bar
 * keeps desktop `audio_seek_style` geometry: 4dp pill rail,
 * Essential Yellow passed portion, round yellow handle with an
 * `essentialYellowInk` outline. M3 1.3's stock slider thumb is a
 * vertical dash, so the rail is drawn directly; tap or drag seeks.
 * EOF auto-pauses with the cursor held at the end, like desktop.
 * A corrupt/undecodable file must not crash: setup is
 * [openPlaybackController]-wrapped, `onError` keeps the transport out of the
 * play state, and the fallback duration label stays the honest cue.
 * The transport is an [AudioPlaybackTransport] seam
 * ([AudioPlaybackController] owns the state machine) so its gate is
 * JVM-testable; the released [MediaPlayer] goes away when the
 * inspector sheet leaves composition.
 */
@Composable
internal fun VoiceMemoPlayer(
    file: File,
    fallbackDurationLabel: String?,
    modifier: Modifier = Modifier,
    transportFactory: () -> AudioPlaybackTransport = ::MediaPlayerAudioTransport,
    // External seek (ADR-0111 Phase 1, meeting markers): a
    // `(timestampMs, nonce)` pair — the nonce changes on every tap so
    // re-tapping the same marker re-seeks; null means no request.
    // Pre-prepare taps queue in the controller and apply on prepare;
    // the error gate still ignores them.
    seekRequest: Pair<Long, Int>? = null,
    // Auto-compact 1-row mini-player (2026-12-30 Pass 1.4): the
    // controller stays remember(file)-scoped above, so Overview <-> Ask
    // never interrupts playback or resets the seek position.
    compact: Boolean = false,
    // Live cursor feed for the inspector (tap-to-seek transcript):
    // called with the position in ms and the play state whenever
    // either changes.
    onPlaybackProgress: ((positionMs: Int, playing: Boolean) -> Unit)? = null,
) {
    val colors = EssenciaTheme.colors
    var uiTick by remember(file) { mutableIntStateOf(0) }
    // Gate the Play state on a transport that actually exists: a
    // corrupt .wav can throw out of setup (crash) or out of start()
    // (state lying about playing), and both reset on the next [file]
    // key.
    val controller = remember(file) {
        openPlaybackController(file, onStateChanged = { uiTick++ }, factory = transportFactory)
    }
    DisposableEffect(file) {
        onDispose {
            controller?.release()
        }
    }
    LaunchedEffect(seekRequest) {
        val request = seekRequest ?: return@LaunchedEffect
        controller?.seekTo(request.first.toInt().coerceAtLeast(0))
    }
    LaunchedEffect(controller?.playing) {
        while (controller != null && controller.playing) {
            delay(250)
            controller.refreshPosition()
        }
    }
    // Read the invalidation counter: transport callbacks that land on
    // the framework thread recompose this row through it.
    uiTick
    val playing = controller?.playing ?: false
    val errored = controller?.errored ?: false
    val positionMs = controller?.positionMs ?: 0
    val durationMs = controller?.durationMs ?: 0
    val speed = controller?.speed ?: 1f
    val latestProgress by rememberUpdatedState(onPlaybackProgress)
    LaunchedEffect(positionMs, playing) { latestProgress?.invoke(positionMs, playing) }

    var scrubFraction by remember(file) { mutableStateOf<Float?>(null) }

    val totalLabel = if (durationMs > 0) {
        formatAudioClock(durationMs.toLong())
    } else {
        fallbackDurationLabel ?: "00:00"
    }
    val sliderValue = scrubFraction ?: audioFraction(positionMs, durationMs)
    fun commitScrub(fraction: Float) {
        if (durationMs > 0) controller?.seekTo(audioSeekMs(fraction, durationMs))
        scrubFraction = null
    }

    val skipEnabled = controller?.prepared == true && durationMs > 0 && !errored
    val skipLabelColor = if (skipEnabled) colors.textSecondary else colors.textMuted
    val playTint = if (skipEnabled) colors.textPrimary else colors.textMuted
    val elapsedLabel = formatAudioClock(positionMs.toLong())
    val density = LocalDensity.current
    if (compact) {
        // Auto-compact 1-row mini-player (2026-12-30 Pass 1.4): play/pause
        // left, full-width seek rail center, mono `MM:SS / MM:SS` right.
        Row(
            modifier = modifier
                .fillMaxWidth()
                .heightIn(min = 36.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
        ) {
            Box(
                // Flush-left glyph (2026-12-30 Pass 1.5): the 18dp play
                // icon aligns on the sheet's left axis with the title,
                // capsule, reply text, citation pill, and input dock.
                modifier = Modifier
                    .size(width = 26.dp, height = 36.dp)
                    .semantics {
                        role = Role.Button
                        contentDescription =
                            if (playing) "Pause voice memo" else "Play voice memo"
                    }
                    .clickable { controller?.togglePlay() },
                contentAlignment = Alignment.CenterStart,
            ) {
                Icon(
                    painter = EssenciaIcons.painter(
                        if (playing) UiIcon.Pause else UiIcon.Play,
                    ),
                    contentDescription = null,
                    tint = playTint,
                    modifier = Modifier.size(18.dp),
                )
            }
            VoiceSeekBar(
                fraction = sliderValue,
                positionLabel = elapsedLabel,
                totalLabel = totalLabel,
                enabled = durationMs > 0 && !errored,
                onScrub = { scrubFraction = it },
                onCommit = { commitScrub(it) },
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 28.dp),
            )
            Text(
                text = "$elapsedLabel / $totalLabel",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.caption,
                fontFamily = FontFamily.Monospace,
                style = TextStyle(fontFeatureSettings = "tnum"),
                maxLines = 1,
            )
        }
        return
    }
    // Full two-row transport (2026-12-30 Pass 1.4 symmetrical layout,
    // Pass 1.5 tighter rhythm): row 1 is the full-width 22dp seek rail
    // sitting flush on row 2 (no column gap) — row 2 balances [-10s]
    // [Play/Pause 36x36, 22.dp glyph] [+10s] at true center via
    // [computeBalancedTransportOffsetX] with the mono elapsed at the
    // far left and the mono total at the far right (maxLines = 1). No
    // overlap hacks: the custom Layout measures all children loose and
    // places them deterministically.
    val gapPx = with(density) { EssenciaSpacing.xs.roundToPx() }
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.Top,
    ) {
        VoiceSeekBar(
            fraction = sliderValue,
            positionLabel = elapsedLabel,
            totalLabel = totalLabel,
            enabled = durationMs > 0 && !errored,
            onScrub = { scrubFraction = it },
            onCommit = { commitScrub(it) },
            modifier = Modifier
                .fillMaxWidth()
                .height(22.dp),
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 36.dp),
        ) {
            Layout(
                content = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .heightIn(min = 36.dp)
                                .clickable(enabled = skipEnabled) { controller?.seekBy(-10_000) }
                                .padding(horizontal = EssenciaSpacing.xs, vertical = EssenciaSpacing.xs)
                                .semantics {
                                    role = Role.Button
                                    contentDescription = "Rewind 10 seconds"
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "-10s",
                                color = skipLabelColor,
                                fontSize = EssenciaTypeSizes.caption,
                                fontFamily = FontFamily.Monospace,
                                style = TextStyle(fontFeatureSettings = "tnum"),
                                maxLines = 1,
                            )
                        }
                        Box(
                            modifier = Modifier
                                .size(width = 36.dp, height = 36.dp)
                                .semantics {
                                    role = Role.Button
                                    contentDescription =
                                        if (playing) "Pause voice memo" else "Play voice memo"
                                }
                                .clickable { controller?.togglePlay() },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                painter = EssenciaIcons.painter(
                                    if (playing) UiIcon.Pause else UiIcon.Play,
                                ),
                                contentDescription = null,
                                tint = playTint,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .heightIn(min = 36.dp)
                                .clickable(enabled = skipEnabled) { controller?.seekBy(10_000) }
                                .padding(horizontal = EssenciaSpacing.xs, vertical = EssenciaSpacing.xs)
                                .semantics {
                                    role = Role.Button
                                    contentDescription = "Forward 10 seconds"
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "+10s",
                                color = skipLabelColor,
                                fontSize = EssenciaTypeSizes.caption,
                                fontFamily = FontFamily.Monospace,
                                style = TextStyle(fontFeatureSettings = "tnum"),
                                maxLines = 1,
                            )
                        }
                    }
                    Text(
                        text = elapsedLabel,
                        color = colors.textSecondary,
                        fontSize = EssenciaTypeSizes.caption,
                        fontFamily = FontFamily.Monospace,
                        style = TextStyle(fontFeatureSettings = "tnum"),
                        maxLines = 1,
                        modifier = Modifier.semantics {
                            contentDescription = "Position $elapsedLabel"
                        },
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        // Speed pill lives in the right zone beside the total,
                        // not in the transport group, so -10s / Play / +10s
                        // keep their geometry; the balanced offset clamps the
                        // group clear of it at 360dp / 1.3x.
                        Box(
                            modifier = Modifier
                                .heightIn(min = 36.dp)
                                .widthIn(min = 40.dp)
                                .clip(CircleShape)
                                .clickable(enabled = skipEnabled) { controller?.cycleSpeed() }
                                .semantics {
                                    role = Role.Button
                                    contentDescription =
                                        "Playback speed ${formatPlaybackSpeed(speed)}"
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = formatPlaybackSpeed(speed),
                                color = skipLabelColor,
                                fontSize = EssenciaTypeSizes.caption,
                                fontFamily = FontFamily.Monospace,
                                style = TextStyle(fontFeatureSettings = "tnum"),
                                maxLines = 1,
                                modifier = Modifier
                                    .border(1.dp, colors.dividerSubtle, CircleShape)
                                    .padding(
                                        horizontal = EssenciaSpacing.sm,
                                        vertical = EssenciaSpacing.xs,
                                    ),
                            )
                        }
                        Text(
                            text = totalLabel,
                            color = colors.textSecondary,
                            fontSize = EssenciaTypeSizes.caption,
                            fontFamily = FontFamily.Monospace,
                            style = TextStyle(fontFeatureSettings = "tnum"),
                            maxLines = 1,
                            modifier = Modifier
                                .padding(start = EssenciaSpacing.xs)
                                .semantics {
                                    contentDescription = "Total $totalLabel"
                                },
                        )
                    }
                },
            ) { measurables, constraints ->
                val loose = constraints.copy(minWidth = 0, minHeight = 0)
                val transport = measurables[0].measure(loose)
                val elapsed = measurables[1].measure(loose)
                val total = measurables[2].measure(loose)
                val width = constraints.maxWidth
                val offsetX = computeBalancedTransportOffsetX(
                    totalWidthPx = width,
                    leftWidthPx = elapsed.width,
                    transportWidthPx = transport.width,
                    rightWidthPx = total.width,
                    gapPx = gapPx,
                )
                val height = maxOf(constraints.minHeight, transport.height, elapsed.height, total.height)
                layout(width, height) {
                    elapsed.place(0, (height - elapsed.height) / 2)
                    total.place(width - total.width, (height - total.height) / 2)
                    transport.place(offsetX, (height - transport.height) / 2)
                }
            }
        }
    }
}

/**
 * Desktop-geometry seek rail: 4dp pill track (`dividerStrong` unpassed
 * on the raised sheet, Essential Yellow passed), 14dp round handle
 * with a 1dp `essentialYellowInk` outline. The caller owns the hit-zone
 * height (the two-row player passes 34.dp); the rail is vertically
 * centered in the zone, taps jump anywhere in the zone, drags scrub and
 * commit on release.
 */
@Composable
private fun VoiceSeekBar(
    fraction: Float,
    positionLabel: String,
    totalLabel: String,
    enabled: Boolean,
    onScrub: (Float) -> Unit,
    onCommit: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EssenciaTheme.colors
    val clamped = fraction.coerceIn(0f, 1f)
    BoxWithConstraints(
        modifier = modifier
            .semantics {
                contentDescription = "Seek voice memo, $positionLabel of $totalLabel"
                progressBarRangeInfo = ProgressBarRangeInfo(clamped, 0f..1f)
            }
            .pointerInput(enabled) {
                if (enabled) {
                    detectTapGestures { offset ->
                        onCommit(seekFractionFromOffset(offset.x, size.width.toFloat()))
                    }
                }
            }
            .pointerInput(enabled) {
                if (enabled) {
                    var current = clamped
                    detectDragGestures(
                        onDragStart = { offset ->
                            current = seekFractionFromOffset(offset.x, size.width.toFloat())
                            onScrub(current)
                        },
                        onDragEnd = { onCommit(current) },
                        onDragCancel = { onCommit(current) },
                    ) { change, _ ->
                        current = seekFractionFromOffset(change.position.x, size.width.toFloat())
                        onScrub(current)
                    }
                }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        val thumbDiameter = 14.dp
        val railWidth = maxWidth
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(thumbDiameter),
            contentAlignment = Alignment.CenterStart,
        ) {
            // Unpassed rail.
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(colors.dividerStrong),
            )
            // Passed portion in Essential Yellow.
            if (clamped > 0f) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(clamped)
                        .height(4.dp)
                        .clip(CircleShape)
                        .background(colors.essentialYellow),
                )
            }
            // Round handle, centered on the fraction (clamped inside).
            val thumbOffset = (railWidth * clamped - thumbDiameter / 2).coerceIn(
                0.dp,
                (railWidth - thumbDiameter).coerceAtLeast(0.dp),
            )
            Box(
                modifier = Modifier
                    .offset(x = thumbOffset)
                    .size(thumbDiameter)
                    .clip(CircleShape)
                    .background(colors.essentialYellow)
                    .border(1.dp, colors.essentialYellowInk, CircleShape),
            )
        }
    }
}
