package dev.essencia.mobile.library

import android.media.MediaPlayer
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
 * Inline voice memo player (desktop `voice_memo_player`, mobile form):
 * Row 1 = grey play/pause icon button at the left corner + spacer
 * + mono muted `MM:SS / MM:SS` readout at the right corner;
 * Row 2 = full-width seek bar (desktop `audio_seek_style` geometry:
 * 4dp pill rail, Essential Yellow passed portion, round yellow
 * handle with an `essentialYellowInk` outline). M3 1.3's stock slider
 * thumb is a vertical dash, so the rail is drawn directly; tap or
 * drag seeks. EOF auto-pauses with the cursor held at the end, like
 * desktop. The [MediaPlayer] is released when the inspector sheet
 * leaves composition.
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

    val player = remember(file) {
        MediaPlayer().apply {
            setDataSource(file.absolutePath)
            setOnPreparedListener { durationMs = it.duration.coerceAtLeast(0) }
            setOnCompletionListener {
                playing = false
                positionMs = durationMs
            }
            prepareAsync()
        }
    }
    DisposableEffect(file) {
        onDispose {
            runCatching { player.release() }
        }
    }
    LaunchedEffect(playing) {
        while (playing) {
            delay(250)
            runCatching { positionMs = player.currentPosition.coerceAtLeast(0) }
        }
    }

    fun togglePlay() {
        if (playing) {
            runCatching { player.pause() }
            runCatching { positionMs = player.currentPosition.coerceAtLeast(0) }
            playing = false
        } else {
            if (durationMs > 0 && positionMs >= durationMs) {
                runCatching { player.seekTo(0) }
                positionMs = 0
            }
            runCatching { player.start() }
            playing = true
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
            runCatching { player.seekTo(target) }
            positionMs = target
        }
        scrubFraction = null
    }

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            // Center-aligned: glyph and readout share one visual center line.
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth(),
        ) {
            // Grey icon transport at the left-most corner, flush
            // with the seek rail's start (the -5dp offset cancels
            // both glyphs' shared 5dp path inset, mirroring the
            // readout hugging the right corner); 48dp touch target.
            Box(
                modifier = Modifier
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
            Spacer(modifier = Modifier.weight(1f))
            Text(
                text = "${formatAudioClock(positionMs.toLong())} / $totalLabel",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.caption,
                fontFamily = FontFamily.Monospace,
                style = TextStyle(fontFeatureSettings = "tnum"),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .semantics {
                        contentDescription =
                            "Position ${formatAudioClock(positionMs.toLong())} of $totalLabel"
                    },
            )
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        VoiceSeekBar(
            fraction = sliderValue,
            positionLabel = formatAudioClock(positionMs.toLong()),
            totalLabel = totalLabel,
            enabled = durationMs > 0,
            onScrub = { scrubFraction = it },
            onCommit = { commitScrub(it) },
        )
    }
}

/**
 * Desktop-geometry seek rail: 4dp pill track (`dividerStrong` unpassed
 * on the raised sheet, Essential Yellow passed), 14dp round handle
 * with a 1dp `essentialYellowInk` outline. The rail sits at the top
 * of its 48dp-high hit zone (just `xs` below the transport row) so
 * glyph, readout and rail cluster tightly; taps jump anywhere in
 * the zone, drags scrub and commit on release.
 */
@Composable
private fun VoiceSeekBar(
    fraction: Float,
    positionLabel: String,
    totalLabel: String,
    enabled: Boolean,
    onScrub: (Float) -> Unit,
    onCommit: (Float) -> Unit,
) {
    val colors = EssenciaTheme.colors
    val clamped = fraction.coerceIn(0f, 1f)
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .padding(top = EssenciaSpacing.xs)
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
        contentAlignment = Alignment.TopStart,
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
