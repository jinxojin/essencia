package dev.essencia.mobile.capture

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import dev.essencia.mobile.components.ADW_ROW_PAD_H
import dev.essencia.mobile.components.ADW_ROW_PAD_V
import dev.essencia.mobile.components.AdwBoxedList
import dev.essencia.mobile.components.AdwButton
import dev.essencia.mobile.components.EssenciaBanner
import dev.essencia.mobile.components.EssenciaBannerTone
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.EssenciaModalSheet
import dev.essencia.mobile.components.EssenciaTextField
import dev.essencia.mobile.home.CaptureProcessor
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
 * Meeting recording surface (ADR-0111 Phase 1 Slice B): the sheet over
 * the [MeetingRecorderService] session — live state line (Signal Red
 * dot strictly while actively recording, muted dot while paused), timer,
 * level meter, Pause/Resume,
 * Add marker, the marker list (tap a row to relabel it, IME Done
 * commits), and Save as the sheet's single Execute. Discard is Ghost
 * behind a confirm sheet whose destructive button arms after a
 * 3-second count.
 *
 * Closing the sheet never stops a live session: the foreground service
 * keeps recording with its notification actions, and the sheet reopens
 * onto the same session. A killed process leaves the draft on disk for
 * the scaffold's orphaned-draft recovery banner.
 */
@Composable
fun MeetingRecorderSheet(
    scope: CoroutineScope,
    handle: CoreHandle?,
    processor: CaptureProcessor,
    /** True when a gesture/tile/widget asked for a fresh session: the
     *  sheet runs the same permission-gated start as the idle button,
     *  once, then reports the consumption so the scaffold never
     *  re-arms it (ADR-0111 fast entry). */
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
        // The seed leaves state on every outcome (2026-12-28 handout):
        // the grant completes the start the user already tapped; a
        // denial deletes the composer seed WAV off-main so it never
        // dangles in state or on disk for a later fresh recording.
        val seed = pendingSeedPath
        pendingSeedPath = null
        if (granted) {
            startSeededOrPlain(seed)
        } else if (!seed.isNullOrBlank()) {
            scope.launch(Dispatchers.IO) { runCatching { File(seed).delete() } }
        }
    }

    // Autostart (ADR-0111 fast entry): a gesture/tile/widget tap opens
    // the sheet with this flag. Run the idle button's permission-gated
    // start once, then report the consumption so a reopen never arms a
    // second session. A live session is left untouched.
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
    // Marker relabel draft (null = none editing); the IME Done commits
    // through the service action.
    var editingMarker by remember { mutableStateOf<MeetingMarker?>(null) }
    var editingLabel by remember { mutableStateOf("") }
    val editFocus: FocusRequester = remember { FocusRequester() }

    EssenciaModalSheet(onDismiss = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
        ) {
            // One header row (2026-12-28 on-device handout): the
            // level-meter boxes sit dead-center — two equal weighted
            // side blocks carry the status (leading) and the timer
            // (trailing), so no state change can shift the meter. The
            // dot stays visible while paused, colored consistently
            // with the label (Signal Red only while actively recording,
            // design §0.2; muted when paused).
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Box(modifier = Modifier.weight(1f)) {
                    Row(
                        modifier = Modifier.align(Alignment.CenterStart),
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
                RecordingLevelMeter(
                    level = if (active && !paused) MeetingRecorderService.inputLevel() else 0f,
                )
                Box(modifier = Modifier.weight(1f)) {
                    Row(modifier = Modifier.align(Alignment.CenterEnd)) {
                        Text(
                            text = formatMeetingTimestamp(elapsedMs),
                            color = colors.textPrimary,
                            fontSize = EssenciaTypeSizes.md,
                            fontFamily = FontFamily.Monospace,
                            style = TextStyle(fontFeatureSettings = "tnum"),
                        )
                    }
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
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            if (!active) {
                // Idle state: the single Execute starts the session;
                // without the mic grant the tap opens the grant flow
                // and the grant completes the start.
                AdwButton(
                    label = "Start recording",
                    modifier = Modifier.fillMaxWidth(),
                    variant = EssenciaButtonVariant.Execute,
                    enabled = !saving,
                    onClick = {
                        if (hasMicPermission) {
                            MeetingRecorderController.start(context)
                        } else {
                            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    },
                )
            } else {
                if (markers.isNotEmpty()) {
                    AdwBoxedList {
                        markers.forEachIndexed { index, marker ->
                            if (index > 0) EssenciaDivider()
                            val stamp = formatMeetingTimestamp(marker.timestampMs)
                            if (editingMarker?.id == marker.id) {
                                EssenciaTextField(
                                    value = editingLabel,
                                    onValueChange = { editingLabel = it },
                                    placeholder = "Marker label",
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(
                                        imeAction = ImeAction.Done,
                                    ),
                                    keyboardActions = KeyboardActions(
                                        onDone = {
                                            MeetingRecorderController.editMarkerLabel(
                                                context,
                                                marker.id,
                                                editingLabel,
                                            )
                                            editingMarker = null
                                        },
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .focusRequester(editFocus)
                                        .padding(
                                            horizontal = ADW_ROW_PAD_H,
                                            vertical = ADW_ROW_PAD_V,
                                        ),
                                )
                            } else {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .semantics {
                                            contentDescription = "Edit marker at $stamp"
                                        }
                                        .clickable {
                                            editingMarker = marker
                                            editingLabel = marker.label
                                        }
                                        .padding(
                                            horizontal = ADW_ROW_PAD_H,
                                            vertical = ADW_ROW_PAD_V,
                                        ),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(
                                        EssenciaSpacing.sm,
                                    ),
                                ) {
                                    Text(
                                        text = "[$stamp]",
                                        color = colors.textPrimary,
                                        fontSize = EssenciaTypeSizes.body,
                                        fontFamily = FontFamily.Monospace,
                                        style = TextStyle(fontFeatureSettings = "tnum"),
                                    )
                                    Text(
                                        text = marker.label.ifBlank { "(no label)" },
                                        color = colors.textSecondary,
                                        fontSize = EssenciaTypeSizes.body,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    // Compact uniform control row (2026-12-28 handout):
                    // sm gap keeps Pause/Add marker tight under the card.
                    horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                ) {
                    AdwButton(
                        label = if (paused) "Resume" else "Pause",
                        modifier = Modifier.weight(1f),
                        variant = EssenciaButtonVariant.Secondary,
                        onClick = {
                            if (paused) {
                                MeetingRecorderController.resume(context)
                            } else {
                                MeetingRecorderController.pause(context)
                            }
                        },
                    )
                    AdwButton(
                        label = "Add marker",
                        modifier = Modifier.weight(1f),
                        variant = EssenciaButtonVariant.Secondary,
                        onClick = { MeetingRecorderController.addMarker(context, "Marker") },
                    )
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
    LaunchedEffect(editingMarker?.id) {
        // runCatching: a marker list change between tap and effect can
        // detach the field; focus loss is harmless, a crash is not.
        if (editingMarker != null) runCatching { editFocus.requestFocus() }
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