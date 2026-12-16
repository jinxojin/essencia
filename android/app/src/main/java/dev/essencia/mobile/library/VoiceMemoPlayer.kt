package dev.essencia.mobile.library

import android.media.MediaPlayer
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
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
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import java.io.File
import kotlinx.coroutines.delay

/** Monospace clock mirroring desktop `format_mm_ss`: truncated seconds,
 *  zero-padded minutes that keep counting past an hour. */
internal fun formatAudioClock(ms: Long): String {
    val totalSecs = ms.coerceAtLeast(0L) / 1000
    return "%02d:%02d".format(totalSecs / 60, totalSecs % 60)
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
 *  succeeded. Extracted so the MediaPlayer state gate is JVM-test-
 *  able without Robolectric. */
internal fun playerPlaybackOutcome(
    playing: Boolean,
    prepared: Boolean,
    startSucceeded: Boolean,
): String = when {
    playing -> "pause"
    !prepared || !startSucceeded -> "error"
    else -> "play"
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
 * Inline voice memo player (desktop `voice_memo_player`, mobile form,
 * one-line layout 2026-12-14): grey play/pause icon button at the
 * left, seek bar taking the middle, mono muted `MM:SS / MM:SS`
 * timer at the right — one vertically centered row. The seek bar
 * keeps desktop `audio_seek_style` geometry: 4dp pill rail,
 * Essential Yellow passed portion, round yellow handle with an
 * `essentialYellowInk` outline. M3 1.3's stock slider thumb is a
 * vertical dash, so the rail is drawn directly; tap or drag seeks.
 * EOF auto-pauses with the cursor held at the end, like desktop.
 * A corrupt/undecodable file must not crash: setup is `runCatching`-
 * wrapped, `OnErrorListener` keeps the transport out of the play
 * state, and the fallback duration label stays the honest cue. The
 * [MediaPlayer] is released when the inspector sheet leaves
 * composition.
 */
@Composable
internal fun VoiceMemoPlayer(
    file: File,
    fallbackDurationLabel: String?,
    modifier: Modifier = Modifier,
) {
    val colors = EssenciaTheme.colors
    var durationMs by remember(file) { mutableIntStateOf(0) }
    var positionMs by remember(file) { mutableIntStateOf(0) }
    var playing by remember(file) { mutableStateOf(false) }
    var scrubFraction by remember(file) { mutableStateOf<Float?>(null) }
    // Gate the Play state on a transport that actually exists: a
    // corrupt .wav can throw out of MediaPlayer setup (crash) or out
    // of start() (state lying about playing), and both reset on the
    // next [file] key.
    var prepared by remember(file) { mutableStateOf(false) }
    var errored by remember(file) { mutableStateOf(false) }

    val player = remember(file) {
        runCatching {
            MediaPlayer().apply {
                setDataSource(file.absolutePath)
                setOnPreparedListener {
                    prepared = true
                    durationMs = it.duration.coerceAtLeast(0)
                }
                setOnCompletionListener {
                    playing = false
                    positionMs = durationMs
                }
                setOnErrorListener { mp, what, extra ->
                    // Undecodable stream: leave the transport idle and
                    // honest — the fallback label keeps the duration cue.
                    errored = true
                    playing = false
                    runCatching { mp.reset() }
                    true
                }
                prepareAsync()
            }
        }.getOrNull()
    }
    DisposableEffect(file) {
        onDispose {
            player?.let { runCatching { it.release() } }
        }
    }
    LaunchedEffect(playing) {
        while (playing && player != null) {
            delay(250)
            runCatching { positionMs = player.currentPosition.coerceAtLeast(0) }
        }
    }

    fun togglePlay() {
        val transport = player ?: return
        if (playing) {
            runCatching { transport.pause() }
            runCatching { positionMs = transport.currentPosition.coerceAtLeast(0) }
            playing = false
        } else {
            if (durationMs > 0 && positionMs >= durationMs) {
                runCatching { transport.seekTo(0) }
                positionMs = 0
            }
            // An early tap (before prepareAsync landed) or a press on
            // an errored transport must not claim Play: playing flips
            // only when the transport is prepared AND start()
            // genuinely succeeded.
            playing = playerPlaybackOutcome(
                playing = playing,
                prepared = prepared && !errored,
                startSucceeded = runCatching { transport.start() }.isSuccess,
            ) == "play"
        }
    }

    val totalLabel = if (durationMs > 0) {
        formatAudioClock(durationMs.toLong())
    } else {
        fallbackDurationLabel ?: "00:00"
    }
    val sliderValue = scrubFraction ?: audioFraction(positionMs, durationMs)
    fun commitScrub(fraction: Float) {
        if (durationMs > 0) {
            val target = audioSeekMs(fraction, durationMs)
            runCatching { player?.seekTo(target) }
            positionMs = target
        }
        scrubFraction = null
    }

    // One line (2026-12-14): play/pause at the left, seeker taking
    // the middle, MM:SS timer at the right — all vertically centered
    // (was transport+timer row over a full-width seek row). The
    // seeker extends left to lg+xs (28.dp) from the row start —
    // just past
    // the play glyph's visible right edge — so the rail-to-glyph
    // gap matches the rail-to-timer gap (sm) instead of stranding
    // the play button's empty 48.dp box width between them. The
    // timer's measured width insets the seeker's right end by
    // exactly that same sm gap. Layout is a Box (not a spaced Row)
    // so the seeker can start inside the play box's empty right
    // portion; the glyph itself stays fully tappable.
    var timerWidthPx by remember(file) { mutableIntStateOf(0) }
    val density = LocalDensity.current
    Box(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp),
    ) {
        // Grey icon transport at the left-most corner (the -5dp
        // offset cancels the glyph's shared 5dp path inset, so the
        // visible glyph hugs the left edge); 48dp touch target.
        Box(
            modifier = Modifier
                .align(Alignment.CenterStart)
                .size(48.dp)
                .semantics {
                    role = Role.Button
                    contentDescription =
                        if (playing) "Pause voice memo" else "Play voice memo"
                }
                .clickable { togglePlay() },
            contentAlignment = Alignment.CenterStart,
        ) {
            Icon(
                painter = painterResource(
                    if (playing) {
                        dev.essencia.mobile.R.drawable.ic_pause
                    } else {
                        dev.essencia.mobile.R.drawable.ic_play
                    },
                ),
                contentDescription = null,
                tint = colors.textMuted,
                modifier = Modifier
                    .offset(x = (-5).dp)
                    .size(24.dp),
            )
        }
        Text(
            text = "${formatAudioClock(positionMs.toLong())} / $totalLabel",
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.caption,
            fontFamily = FontFamily.Monospace,
            style = TextStyle(fontFeatureSettings = "tnum"),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .onGloballyPositioned { timerWidthPx = it.size.width }
                .semantics {
                    contentDescription =
                        "Position ${formatAudioClock(positionMs.toLong())} of $totalLabel"
                },
        )
        VoiceSeekBar(
            fraction = sliderValue,
            positionLabel = formatAudioClock(positionMs.toLong()),
            totalLabel = totalLabel,
            enabled = durationMs > 0,
            onScrub = { scrubFraction = it },
            onCommit = { commitScrub(it) },
            modifier = Modifier
                .align(Alignment.CenterStart)
                .fillMaxWidth()
                .padding(
                    start = EssenciaSpacing.lg + EssenciaSpacing.xs,
                    end = with(density) { timerWidthPx.toDp() } +
                        EssenciaSpacing.sm,
                ),
        )
    }
}

/**
 * Desktop-geometry seek rail: 4dp pill track (`dividerStrong` unpassed
 * on the raised sheet, Essential Yellow passed), 14dp round handle
 * with a 1dp `essentialYellowInk` outline. The rail is vertically
 * centered in its 48dp-high hit zone so it sits on the same center
 * line as the play/pause button and timer in the one-line player
 * row; taps jump anywhere in the zone, drags scrub and commit on
 * release.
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
            .heightIn(min = 48.dp)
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
