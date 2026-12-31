package dev.essencia.mobile.capture

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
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
import androidx.core.content.ContextCompat
import dev.essencia.mobile.components.AdwBoxedList
import dev.essencia.mobile.components.AdwRowContainer
import dev.essencia.mobile.components.EssenciaBanner
import dev.essencia.mobile.components.EssenciaBannerTone
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaHaptic
import dev.essencia.mobile.components.EssenciaModalSheet
import dev.essencia.mobile.components.EssenciaSectionLabel
import dev.essencia.mobile.components.AdwButton
import dev.essencia.mobile.components.essenciaPressScale
import dev.essencia.mobile.components.rememberEssenciaHaptics
import dev.essencia.mobile.R
import dev.essencia.mobile.home.CaptureProcessor
import dev.essencia.mobile.theme.EssenciaIconPack
import dev.essencia.mobile.theme.EssenciaIcons
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import uniffi.essencia_core.CoreHandle

/**
 * One slot of the tape marker row: slot 0 is always the add control;
 * every other slot is a read-only timestamp pill. Pure — JVM-tested.
 */
data class TapeMarkerSlot(val isAddControl: Boolean, val stamp: String?)

/**
 * Marker-row display model (the always-visible MARKERS card): slot 0 is
 * pinned to the add control, then one read-only `MM:SS` pill per marker
 * (Tape Mode slice 3 — no inline relabel editor, no labels to edit).
 * Pure — JVM-tested.
 */
fun tapeMarkerRowSlots(markers: List<MeetingMarker>): List<TapeMarkerSlot> =
    listOf(TapeMarkerSlot(isAddControl = true, stamp = null)) +
        markers.map {
            TapeMarkerSlot(
                isAddControl = false,
                stamp = formatMeetingTimestamp(it.timestampMs),
            )
        }

/**
 * True when a marker can be added at [elapsedMs]: requires an active
 * session and no existing marker sharing the same formatted second.
 * Pure — JVM-tested.
 */
fun canAddTapeMarker(
    active: Boolean,
    elapsedMs: Long,
    markers: List<MeetingMarker>,
): Boolean {
    if (!active) return false
    val stamp = formatMeetingTimestamp(elapsedMs)
    return markers.none { formatMeetingTimestamp(it.timestampMs) == stamp }
}

/**
 * Meeting recording surface (ADR-0111 Phase 1 Slice B, deck rework):
 * a single-line header ("Tape" + the live status — Signal Red dot and
 * "Recording" while recording, muted dot and "Paused" while paused),
 * the [EssenciaTapeDeck] telemetry card (twin reels, transport, level
 * meter, cue bridge), the always-visible MARKERS card (count + slot-0
 * add pill + read-only timestamp pills), and Save as the sheet's single
 * Execute with Discard behind a confirm sheet whose destructive button
 * arms after a 3-second count. The middle Pause/Add-marker row is
 * retired: pause lives in the deck transport, markers in the card.
 *
 * The entries that ask for a fresh session autostart it the moment the
 * sheet opens (2026-12-28 on-device handout — the idle "Start
 * recording" state is retired; a denied mic grant surfaces the
 * startError banner). Closing the sheet never stops a live session: the
 * foreground service keeps recording with its notification actions, and
 * the sheet reopens onto the same session. A killed process leaves the
 * draft on disk for the scaffold's orphaned-draft recovery banner.
 */
@Composable
fun MeetingRecorderSheet(
    scope: CoroutineScope,
    handle: CoreHandle?,
    processor: CaptureProcessor,
    /** True when a gesture/tile/widget/Library-button tap asked for a
     *  fresh session: the sheet runs the permission-gated start once,
     *  then reports the consumption so the scaffold never re-arms it
     *  (ADR-0111 fast entry). */
    autoStart: Boolean = false,
    /** Seed WAV path for the autostart (ADR-0111 fast entry, Android 14+
       *  safe): a composer handoff carries its recorded take here. The
       *  permission-gated start seeds the service with it; a missing or
       *  blank path falls back to a plain start. */
    autoStartSeedPath: String? = null,
    onAutoStartConsumed: () -> Unit = {},
    onDismiss: () -> Unit,
    onSaved: (String) -> Unit,
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    // Live session readout: one 250 ms tick while the sheet is open
    // (the effect dies with the composition, so nothing polls idle).
    var uiTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(250)
            uiTick++
        }
    }
    uiTick
    // Zero-lag session readout: the service bumps sessionVersion on
    // every real transition (start/pause/resume/marker/stop/discard),
    // so the sheet re-reads state the instant a control fires instead
    // of waiting for the next 250ms tick.
    val sessionVersion by MeetingRecorderService.sessionVersion.collectAsState()
    sessionVersion
    // Optimistic marker pulse: bumped synchronously inside the + pill's
    // onClick so the deck's yellow cue glow starts on the tap frame,
    // before the service poll reports the new marker (zero-lag pulse).
    var localPulseTrigger by remember { mutableIntStateOf(0) }
    val active = MeetingRecorderService.isSessionActive()
    val paused = MeetingRecorderService.isPaused()
    val elapsedMs = MeetingRecorderService.elapsedMs()
    val markers = MeetingRecorderService.markers()
    val startError = MeetingRecorderService.startError

    var hasMicPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO,
            ) == PackageManager.PERMISSION_GRANTED
        )
    }
    // Seed path held for the permission grant that completes an
    // autostart tap (set right before the launcher fires).
    var pendingSeedPath by remember { mutableStateOf<String?>(null) }

    // Seed-aware start (ADR-0111 fast entry, Android 14+ safe): a
    // non-blank existing seed seeds the service (zero lost words); a
    // missing or blank seed falls back to a plain start, so the
    // autostart never fails on a bad seed.
    fun startSeededOrPlain(seedPath: String?) {
        val seed = seedPath?.takeIf { it.isNotBlank() }?.let(::File)
        if (seed != null && seed.isFile) {
            MeetingRecorderController.startSeeded(context, seed)
        } else {
            MeetingRecorderController.start(context)
        }
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasMicPermission = granted
        val seed = pendingSeedPath
        pendingSeedPath = null
        if (granted) {
            startSeededOrPlain(seed)
        } else {
            // Denial degrades honestly (2026-12-28 handout): the banner
            // states why nothing started, and the idle Start button
            // re-arms the grant. A composer seed is deleted off-main so
            // it never dangles in state or on disk for a later fresh
            // recording.
            MeetingRecorderService.noteStartError(
                "Microphone permission is required to record a tape.",
            )
            if (!seed.isNullOrBlank()) {
                scope.launch(Dispatchers.IO) { runCatching { File(seed).delete() } }
            }
        }
    }

    // Autostart (ADR-0111 fast entry): every meeting entry — gesture,
    // tile, widget, and the Library's floating button — opens the sheet
    // with this flag and runs the permission-gated start once, then
    // reports the consumption so a reopen never arms a second session.
    // A live session is left untouched.
    LaunchedEffect(autoStart) {
        if (!autoStart) return@LaunchedEffect
        onAutoStartConsumed()
        if (MeetingRecorderService.isSessionActive()) return@LaunchedEffect
        if (hasMicPermission) {
            startSeededOrPlain(autoStartSeedPath)
        } else {
            pendingSeedPath = autoStartSeedPath
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    var saving by remember { mutableStateOf(false) }
    var showDiscardConfirm by remember { mutableStateOf(false) }

    EssenciaModalSheet(onDismiss = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
        ) {
            // Single-line header (deck rework): "Tape" leads, the live
            // status trails. The dot stays visible while paused, muted —
            // Signal Red only while actively recording (design §0.2).
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "Tape",
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.md,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                ) {
                    if (active) {
                        Box(
                            modifier = Modifier
                                .size(EssenciaSpacing.sm)
                                .clip(CircleShape)
                                .background(
                                    if (paused) colors.textMuted else colors.error,
                                ),
                        )
                    }
                    Text(
                        text = when {
                            !active -> "Not recording"
                            paused -> "Paused"
                            else -> "Recording"
                        },
                        color = when {
                            !active -> colors.textMuted
                            paused -> colors.textMuted
                            else -> colors.error
                        },
                        fontSize = EssenciaTypeSizes.small,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (startError != null) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                EssenciaBanner(
                    message = startError,
                    tone = EssenciaBannerTone.Error,
                    copyText = startError,
                    onDismiss = { MeetingRecorderService.clearStartError() },
                )
            }
            // Idle start (deep-sweep v2): the sheet's single Execute when
            // no session is live — autostart is consumed on open, so this
            // is the retry path after a denied grant or an ended session.
            // A denied grant re-arms the permission launcher, never a
            // dead end.
            if (!active) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                AdwButton(
                    label = "Start recording",
                    modifier = Modifier.fillMaxWidth(),
                    variant = EssenciaButtonVariant.Execute,
                    onClick = {
                        if (hasMicPermission) {
                            startSeededOrPlain(null)
                        } else {
                            pendingSeedPath = null
                            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    },
                )
            }
            // Live-session chrome (2026-12-28 on-device handout): every
            // entry autostarts the moment the sheet opens; the idle Start
            // button above stays as the retry path when no session is
            // live (a denied mic grant surfaces the startError banner).
            if (active) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                // Telemetry card: the tape deck (twin reels, transport,
                // level meter, cue bridge) fills the card.
                AdwBoxedList {
                    AdwRowContainer {
                        EssenciaTapeDeck(
                            recording = active && !paused,
                            elapsedMs = elapsedMs,
                            level = if (active && !paused) {
                                MeetingRecorderService.inputLevel()
                            } else {
                                0f
                            },
                            markerCount = markers.size,
                            pulseTrigger = localPulseTrigger,
                            onTogglePlayPause = {
                                if (paused) {
                                    MeetingRecorderController.resume(context)
                                } else {
                                    MeetingRecorderController.pause(context)
                                }
                            },
                        )
                    }
                }
                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                // MARKERS card: always visible while the session runs, so
                // the row height never jumps. Slot 0 is the add pill; the
                // timestamp pills are read-only mono stamps (Tape Mode
                // slice 3 — a marker's timestamp is its whole record).
                AdwBoxedList {
                    AdwRowContainer {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            EssenciaSectionLabel(
                                text = "MARKERS",
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = markers.size.toString(),
                                color = colors.textSecondary,
                                fontSize = EssenciaTypeSizes.small,
                                fontFamily = FontFamily.Monospace,
                                style = TextStyle(fontFeatureSettings = "tnum"),
                                maxLines = 1,
                            )
                        }
                        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                        val canAddMarker = canAddTapeMarker(
                            active = active,
                            elapsedMs = elapsedMs,
                            markers = markers,
                        )
                        // Wrapping marker row (deep-sweep fix): a FlowRow, so
                        // a long marker list wraps onto more lines instead of
                        // scrolling sideways out of the card. Exact sm x sm
                        // 1:1 grid (2026-12-30 handout): the 44.dp interactive
                        // minimum is lifted so every row — add pill and stamp
                        // pills alike — is exactly 32.dp tall.
                        CompositionLocalProvider(
                            LocalMinimumInteractiveComponentSize provides Dp.Unspecified,
                        ) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                                verticalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                                itemVerticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                tapeMarkerRowSlots(markers).forEach { slot ->
                                    if (slot.isAddControl) {
                                        TapeMarkerAddPill(
                                            enabled = canAddMarker,
                                            onAdd = {
                                                // Zero-lag pulse: fire the deck's
                                                // cue glow on this frame, then let
                                                // the service catch up.
                                                localPulseTrigger++
                                                MeetingRecorderController.addMarker(context, "")
                                            },
                                        )
                                    } else {
                                        TapeMarkerPill(stamp = slot.stamp ?: "")
                                    }
                                }
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                // Save: the sheet's single Execute. The NonCancellable
                // IO save, cleanup, and auto-process live in the
                // controller; the saved id opens the inspector.
                AdwButton(
                    label = "Save",
                    modifier = Modifier.fillMaxWidth(),
                    variant = EssenciaButtonVariant.Execute,
                    enabled = !saving,
                    onClick = {
                        saving = true
                        MeetingRecorderController.save(
                            scope = scope,
                            context = context,
                            handle = handle,
                            processor = processor,
                            onSaved = { savedId -> onSaved(savedId) },
                            onDone = { saving = false },
                        )
                    },
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                AdwButton(
                    label = "Discard",
                    modifier = Modifier.fillMaxWidth(),
                    variant = EssenciaButtonVariant.Ghost,
                    enabled = !saving,
                    onClick = { showDiscardConfirm = true },
                )
            }
        }
    }
    if (showDiscardConfirm) {
        DiscardConfirmSheet(
            onDismiss = { showDiscardConfirm = false },
            onDiscard = {
                showDiscardConfirm = false
                MeetingRecorderController.discard(context)
                onDismiss()
            },
        )
    }
}

/**
 * Slot-0 add pill (MARKERS card): a raised hairline pill carrying "+"
 * at the grid's exact 32.dp row height (2026-12-30 handout — the outer
 * 48.dp envelope is gone so sm x sm spacing reads 1:1 beside the stamp
 * pills). The only marker control in the sheet — TalkBack announces
 * "Add marker", never a bare symbol.
 */
@Composable
private fun TapeMarkerAddPill(
    enabled: Boolean,
    onAdd: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    val haptics = rememberEssenciaHaptics()
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .alpha(if (enabled) 1f else 0.38f)
            .clip(CircleShape)
            .semantics {
                role = Role.Button
                contentDescription = "Add marker"
            }
            .essenciaPressScale(interaction, enabled = enabled)
            .clickable(
                enabled = enabled,
                interactionSource = interaction,
                onClick = {
                    haptics.perform(EssenciaHaptic.Tick)
                    onAdd()
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = CircleShape,
            color = colors.surfaceRaised,
            border = BorderStroke(1.dp, colors.dividerStrong),
        ) {
            // Balanced pill (deep-sweep fix): a stable 44x32dp minimum so
            // the glyph never shrinks to a sliver beside long marker
            // lists. The mark centers geometrically (2026-12-30 handout) —
            // no text-box padding around a "+", just the pack glyph.
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .widthIn(min = 44.dp)
                    .heightIn(min = 32.dp),
            ) {
                Icon(
                    painter = painterResource(
                        if (EssenciaIcons.pack() == EssenciaIconPack.DotMatrix) {
                            R.drawable.widget_meeting_mark_dot
                        } else {
                            R.drawable.widget_meeting_mark
                        },
                    ),
                    contentDescription = null,
                    tint = colors.textPrimary,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

/**
 * Read-only marker pill (MARKERS card): a raised hairline pill with the
 * tabular-mono `MM:SS` stamp. Not a control — the stamp is the record
 * (Tape Mode slice 3); seeking lives in the inspector.
 */
@Composable
private fun TapeMarkerPill(stamp: String) {
    val colors = EssenciaTheme.colors
    Surface(
        shape = CircleShape,
        color = colors.surfaceRaised,
        border = BorderStroke(1.dp, colors.dividerStrong),
        modifier = Modifier.heightIn(min = 32.dp),
    ) {
        // Centered: the Surface grows to the 32 dp minimum while the label
        // keeps its own height, so the stamp sits on the pill's midline
        // instead of hugging its top edge.
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = stamp,
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.small,
                fontFamily = FontFamily.Monospace,
                style = TextStyle(fontFeatureSettings = "tnum"),
                maxLines = 1,
                modifier = Modifier.padding(
                    horizontal = EssenciaSpacing.sm,
                    vertical = EssenciaSpacing.xs,
                ),
            )
        }
    }
}

/**
 * Discard confirm (Slice B): the destructive button arms only after a
 * 3-second count, so a mis-tap on Discard never deletes a recording
 * inside the reflex window. Cancel leaves the session untouched.
 */
@Composable
private fun DiscardConfirmSheet(
    onDismiss: () -> Unit,
    onDiscard: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    var countdown by remember { mutableIntStateOf(3) }
    LaunchedEffect(Unit) {
        while (countdown > 0) {
            delay(1_000)
            countdown--
        }
    }
    EssenciaModalSheet(onDismiss = onDismiss) {
        Text(
            text = "Discard recording?",
            color = colors.textPrimary,
            fontSize = EssenciaTypeSizes.body,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        Text(
            text = "Discard deletes the recording and its markers. " +
                "This cannot be undone.",
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.small,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
        ) {
            AdwButton(
                label = "Cancel",
                modifier = Modifier.weight(1f),
                variant = EssenciaButtonVariant.Ghost,
                onClick = onDismiss,
            )
            AdwButton(
                label = if (countdown > 0) "Discard in $countdown" else "Discard",
                modifier = Modifier.weight(1f),
                variant = EssenciaButtonVariant.Destructive,
                enabled = countdown == 0,
                onClick = onDiscard,
            )
        }
    }
}