package dev.essencia.mobile.capture

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.material3.Icon
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.core.content.ContextCompat
import dev.essencia.mobile.components.AppToasts
import dev.essencia.mobile.components.EssenciaHaptic
import dev.essencia.mobile.components.EssenciaMotion
import dev.essencia.mobile.components.essenciaPressScale
import dev.essencia.mobile.components.rememberEssenciaHaptics
import dev.essencia.mobile.theme.EssenciaIcons
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import dev.essencia.mobile.theme.UiIcon
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

import android.os.Handler
import android.os.Looper

/**
 * State/action bridge for the voice middle slot (2026-12-28 anchored
 * dock handout): the anchored ComposerModeToggle and ComposerSendButton
 * in ComposerContent read this instead of the slot's internal state, so
 * Text <-> Voice switching glides ONLY the middle slot and neither end
 * button jitters. The slot publishes its live state inside a SideEffect
 * only while [isActiveSlot] is true — the 2026-12-24 audit guarantee:
 * an exiting slot can never overwrite a re-entering slot or stale-enable
 * Send ([resetForEntry] clears it for a fresh entry).
 */
internal class VoiceDockBridge {
    var canSend by mutableStateOf(false)
    var submitted by mutableStateOf(false)
    var saving by mutableStateOf(false)
    var denied by mutableStateOf(false)
    var submit: (() -> Unit)? = null
    var discardForSwitch: (() -> Unit)? = null

    fun resetForEntry() {
        canSend = false
        submitted = false
        saving = false
        denied = false
        submit = null
        discardForSwitch = null
    }
}

/**
 * Left-edge mode toggle (ADR-0042): microphone in text mode,
 * keyboard in voice mode. A 48dp hit area with a 24dp glyph;
 * no fill — the yellow send at the other end is the sheet's
 * one action. The glyph cross-fades in place (2026-12-28 handout):
 * the 48dp touch target never moves across modes.
 */
@Composable
internal fun ComposerModeToggle(
    icon: UiIcon,
    description: String,
    enabled: Boolean,
    // Filled-container ink (composer yellow bar, ADR-0094);
    // null keeps the theme text colors. Disabled fades by alpha.
    tint: androidx.compose.ui.graphics.Color? = null,
    onClick: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    // Press compression + Tick detent (2026-12-24 micro-interactions
    // handout): one shared interaction source drives both; the detent
    // fires before the mode switch.
    val interaction = remember { MutableInteractionSource() }
    val haptics = rememberEssenciaHaptics()
    Box(
        modifier = Modifier
            .size(EssenciaSpacing.xxl)
            .essenciaPressScale(interaction, enabled = enabled, pressedScale = 0.92f)
            .clip(CircleShape)
            .semantics { contentDescription = description }
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
            ) {
                haptics.perform(EssenciaHaptic.Tick)
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        // Stationary glyph cross-fade (2026-12-28 handout): the icon
        // swaps with a fade while the 48dp target stays put — no
        // horizontal jitter of the anchored toggle.
        AnimatedContent(
            targetState = icon,
            transitionSpec = {
                (fadeIn(tween(EssenciaMotion.MORPH_MS, easing = EssenciaMotion.EaseOut)) togetherWith
                    fadeOut(tween(80)))
            },
            label = "composerToggleIcon",
        ) { glyph ->
            Icon(
                painter = EssenciaIcons.painter(glyph),
                contentDescription = null,
                tint = tint?.copy(alpha = if (enabled) 1f else 0.45f)
                    ?: if (enabled) colors.textPrimary else colors.textMuted,
                modifier = Modifier.size(EssenciaSpacing.lg),
            )
        }
    }
}

/**
 * Send icon (ADR-0042; restyled ADR-0094 after the official
 * Essential Space bar): solid-ink circle — the sheet's one
 * Execute — with the Essential-Yellow forward-arrow glyph.
 * Disabled (nothing to send / save in flight) is conveyed by
 * the glyph alone being inert — the fill stays ink.
 *
 * [submitted] morphs the arrow into a checkmark (2026-12-24
 * micro-interactions handout): the glyph snaps over during the
 * first 130ms of the send exit — zero added delay to the exit
 * window (ADR-0051 timings untouched).
 */
@Composable
internal fun ComposerSendButton(
    enabled: Boolean,
    submitted: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    // Press compression + Confirm detent share one interaction source
    // (2026-12-24 micro-interactions handout).
    val interaction = remember { MutableInteractionSource() }
    val haptics = rememberEssenciaHaptics()
    Box(
        modifier = Modifier
            .size(EssenciaSpacing.xxl)
            .essenciaPressScale(interaction, enabled = enabled, pressedScale = 0.92f)
            .clip(CircleShape)
            .background(colors.essentialYellowInk)
            .semantics { contentDescription = "Send" }
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
            ) {
                haptics.perform(EssenciaHaptic.Confirm)
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        AnimatedContent(
            targetState = submitted,
            transitionSpec = {
                (fadeIn(tween(110, easing = EssenciaMotion.EaseOut)) +
                    scaleIn(
                        animationSpec = tween(130, easing = EssenciaMotion.EaseOut),
                        initialScale = 0.55f,
                    )) togetherWith
                    (fadeOut(tween(80)) +
                        scaleOut(animationSpec = tween(80), targetScale = 0.65f))
            },
            label = "composerSendMorph",
        ) { done ->
            Icon(
                painter = EssenciaIcons.painter(
                    if (done) UiIcon.Check else UiIcon.ArrowForward,
                ),
                contentDescription = null,
                // Yellow glyph on ink in both states (ADR-0094):
                // the disabled fade tested too faint.
                tint = colors.essentialYellow,
                modifier = Modifier.size(EssenciaSpacing.lg),
            )
        }
    }
}

@Composable
internal fun VoiceComposer(
    // Screenshot presence (ADR-0051 amendment, 2026-12-21): picks
    // the mic-denied copy — screenshot wording vs. generic.
    hasImage: Boolean = false,
    // Hold-to-talk session (ADR-0065); 0 = classic tap-send.
    // Non-zero only for a voice entry begun while its key was
    // still held — the key-lift submits via [submitRecording].
    pushToTalkSessionId: Long = 0L,
    onRecorderReady: (VoiceRecorder) -> Unit,
    onFinish: () -> Unit,
    onSwitchToText: () -> Unit,
    // True while this slot is the composer's live voice mode
    // (2026-12-24 audit): the send/mode buttons read the parent's live
    // mode, never a latched flag. AnimatedContent re-enters the exiting
    // Voice slot on a rapid Voice->Text->Voice toggle and reuses its
    // state; a latched "switchingToText" stayed true on re-entry and
    // left the composer stuck with every button disabled.
    isActiveSlot: () -> Boolean,
    // Meeting-mode handoff in flight (ADR-0111 fast entry): the parent
    // owns the flag so this slot never deletes the recorded WAV out
    // from under MeetingRecorderService (zero lost words) and a late
    // background start landing after the handoff undoes itself instead
    // of recording live over the meeting session.
    handedOff: () -> Boolean = { false },
    // Anchored-dock bridge (2026-12-28 handout): this slot renders only
    // the middle content (timer + level meter, or the mic-denied copy);
    // the parent's anchored toggle/send read [bridge].
    bridge: VoiceDockBridge,
    // Monotonic voice-entry generation (2026-12-28 handout): the parent
    // bumps it on every Text -> Voice entry. A changing Int parameter
    // guarantees Strong Skipping recomposes this slot on rapid re-entry,
    // so SideEffect always republishes [bridge], and a late background
    // start from an older generation can never attach over a newer one.
    entryGen: Int = 0,
    onSave: (File, Long, (Boolean) -> Unit) -> Unit,
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val recorder = remember {
        VoiceRecorder(context).also(onRecorderReady)
    }
    var recording by remember { mutableStateOf(false) }
    var elapsedMs by remember { mutableStateOf(0L) }
    var level by remember { mutableStateOf(0f) }
    var denied by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var submitted by remember { mutableStateOf(false) }
    var saveSucceeded by remember { mutableStateOf(false) }
    var recordingFile by remember { mutableStateOf<File?>(null) }
    // The 2026-12-24 audit removed the latched `switchingToText` flag:
    // the send/mode buttons now read [isActiveSlot] (the parent's live
    // mode), which disarms them the moment the mode flips to text and
    // re-arms them when AnimatedContent re-enters this slot — a latch
    // survived the re-entry and stuck every button disabled.
    // Set when this composer leaves composition. A background
    // start() that lands after dispose raced the dispose-stop (the
    // recorder lock makes stop() and start() atomic but cannot order
    // them): that recording must undo itself instead of orphaning a
    // live recording over the next mode.
    val disposed = remember { AtomicBoolean(false) }
    // Latest entry generation + the serialized discard job (2026-12-28
    // handout): LaunchedEffect(entryGen) is the single owner of arming/
    // re-arming the mic and joins the in-flight discard first, so a
    // rapid Voice->Text->Voice toggle never races recorder.stop() or
    // the file delete.
    val latestEntryGen by rememberUpdatedState(entryGen)
    val discardJob = remember { mutableStateOf<Job?>(null) }

    // Single submit path (ADR-0065): the yellow send button and
    // the hold-to-talk key-lift both land here — stop, finalize
    // the WAV, save+attach, exit. Guarded to run once per
    // recording. A failed save resets the guards (the recorder
    // is already stopped, so the send stays disabled and Back
    // dismisses — the pre-ADR-0065 failure behavior, unchanged).
    fun submitRecording() {
        if (submitted || saving) return
        // A meeting handoff owns the WAV now (Slice 6): the send button
        // can never submit the seed a second time as a normal capture.
        if (handedOff()) return
        val file = recordingFile ?: return
        if (!recording) return
        submitted = true
        saving = true
        recording = false
        scope.launch {
            // stop() finalizes the WAV and returns the
            // recorded duration (the attach label).
            val durationMs =
                withContext(Dispatchers.IO) { recorder.stop() }
            onSave(file, durationMs) { ok ->
                if (ok) {
                    saveSucceeded = true
                    onFinish()
                } else {
                    saving = false
                    submitted = false
                }
            }
        }
    }
    val submitLatest by rememberUpdatedState { submitRecording() }

    // Recording-start hook shared by both permission paths: if
    // the key was already lifted while the screenshot/recording
    // was getting going (latched release), submit right away.
    fun onRecordingStarted(file: File) {
        recordingFile = file
        recording = true
        if (
            pushToTalkSessionId != 0L &&
            PushToTalk.isReleased(pushToTalkSessionId)
        ) {
            submitRecording()
        }
    }

    // Hold-to-talk observer (ADR-0065): the armed key's lift
    // submits exactly like the send button. Leaving voice mode
    // (mode switch / cancel / dispose) removes this collector
    // and disarms below, so a later lift can never submit a
    // text-mode composer.
    if (pushToTalkSessionId != 0L) {
        LaunchedEffect(pushToTalkSessionId) {
            PushToTalk.state.collect { s ->
                if (
                    s.sessionId == pushToTalkSessionId && s.released
                ) {
                    submitLatest()
                }
            }
        }
        DisposableEffect(pushToTalkSessionId) {
            onDispose { PushToTalk.disarm(pushToTalkSessionId) }
        }
    }

    // Background-start landing (see startRecording): if the composer
    // already disposed or left the active slot, this start won the race
    // against the stop — undo it (stop + delete) and reset local meter
    // state instead of recording live over the next mode. A meeting
    // handoff in flight ([handedOff]) lands here too: the seed was
    // already handed to MeetingRecorderService, so a late start must
    // undo itself, never record a second live stream over it. The
    // [expectedGen] guard (2026-12-28 handout) also drops a start from
    // an OLDER generation: a rapid re-entry bumped the generation, so
    // the late file can never attach over the newer recording — it is
    // discarded without touching the newer slot's meter state.
    fun handleStarted(file: File, expectedGen: Int) {
        if (
            disposed.get() || !isActiveSlot() || handedOff() ||
            expectedGen != latestEntryGen
        ) {
            if (expectedGen == latestEntryGen) {
                recording = false
                recordingFile = null
                elapsedMs = 0L
                level = 0f
            }
            discardStartedRecording(recorder, file)
        } else {
            onRecordingStarted(file)
        }
    }

    // Main-thread start failure (ADR-0051 amendment, 2026-12-21):
    // the recorder could not start — honest toast, then fall back to
    // text mode where send still works.
    fun handleStartFailed() {
        AppToasts.notify(context, "Recording could not start.")
        onSwitchToText()
    }

    // Leaving voice mode discards the recording (ADR-0042) — the stop
    // must not wait for the exit slide's dispose (2026-12-24 audit).
    // Discard-ONLY since the 2026-12-28 handout: the conditional
    // restart moved OUT to LaunchedEffect(entryGen), the single owner
    // of arming — a rapid toggle serializes here (previous?.join()) and
    // the re-entry effect starts exactly once, so no double-start and
    // no dropped recording. A real exit still lands the dispose-stop
    // (idempotent) for anything this job had not finished.
    fun discardRecordingForModeSwitch() {
        // A meeting handoff owns the WAV now (Slice 6): the mode switch
        // must never delete the seed the service is about to copy, nor
        // re-arm the mic over the meeting session.
        if (handedOff()) return
        val discardFile = recordingFile
        val wasSaved = saveSucceeded
        recordingFile = null
        recording = false
        elapsedMs = 0L
        level = 0f
        val previous = discardJob.value
        discardJob.value = scope.launch {
            previous?.join()
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching { recorder.stop() }
                deleteUnsubmittedRecording(discardFile, wasSaved)
            }
        }
    }

    val hasRegistryOwner = LocalActivityResultRegistryOwner.current != null
    val requestMicPermission = rememberMicPermissionRequester(
        hasRegistryOwner = hasRegistryOwner,
    ) { granted ->
        if (disposed.get() || !isActiveSlot()) return@rememberMicPermissionRequester
        if (granted) {
            startRecording(
                context,
                recorder,
                onStarted = { handleStarted(it, latestEntryGen) },
                onFailed = ::handleStartFailed,
            )
        } else {
            denied = true
        }
    }

    // Single owner of mic arming (2026-12-28 handout): every Text ->
    // Voice entry bumps entryGen and restarts this effect (Strong
    // Skipping recomposes the slot, so SideEffect republishes the
    // bridge). Join the in-flight discard FIRST — a rapid toggle never
    // races recorder.stop() / the file delete — then re-check the mic
    // permission for THIS generation only.
    LaunchedEffect(entryGen) {
        discardJob.value?.join()
        if (disposed.get() || !isActiveSlot() || handedOff()) return@LaunchedEffect
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        when (resolveMicPermissionAction(granted, requestMicPermission != null)) {
            MicPermissionAction.START_RECORDING -> {
                denied = false
                startRecording(
                    context,
                    recorder,
                    onStarted = { handleStarted(it, entryGen) },
                    onFailed = ::handleStartFailed,
                )
            }
            // Only re-prompt while not denied: a rapid re-toggle after
            // an explicit denial in the same session must not spam the
            // OS dialog.
            MicPermissionAction.REQUEST_IN_PLACE -> {
                if (!denied) requestMicPermission?.invoke()
            }
            MicPermissionAction.DENY_WITHOUT_LAUNCHER ->
                denied = true
        }
    }

    LaunchedEffect(recording) {
        while (recording) {
            elapsedMs = recorder.elapsedMs()
            level = recorder.inputLevel
            kotlinx.coroutines.delay(50)
        }
    }

    // Leaving voice mode without sending discards the recording
    // (ADR-0042), exactly like Cancel/Back did: stop the recorder
    // so no orphan recording keeps running over the text mode.
    // stop() is idempotent, so the post-save dispose is a no-op.
    // The stop AND the discarded-file delete run off the main
    // thread: stop() joins the capture thread (up to 2s) and does
    // file IO, and onDispose runs on the main thread. A recording
    // that was submitted (saved) belongs to the capture's
    // audio_path and is never deleted here.
    DisposableEffect(recorder) {
        onDispose {
            disposed.set(true)
            val discardFile = recordingFile
            // A meeting handoff consumed the WAV as its seed: the
            // service deletes it once the copy lands (zero lost
            // words), so dispose must never delete it first.
            val wasSaved = saveSucceeded || handedOff()
            Thread {
                runCatching { recorder.stop() }
                deleteUnsubmittedRecording(discardFile, wasSaved)
            }.start()
        }
    }

    // Publish live state for the anchored dock buttons (2026-12-28
    // handout) — ONLY while this slot is the composer's live voice
    // mode: the 2026-12-24 audit guarantee, an exiting slot can never
    // overwrite a re-entering slot or stale-enable Send.
    SideEffect {
        if (isActiveSlot()) {
            bridge.canSend = recording && !saving && !denied && !handedOff()
            bridge.submitted = submitted || saving
            bridge.saving = saving
            bridge.denied = denied
            bridge.submit = { submitRecording() }
            bridge.discardForSwitch = { discardRecordingForModeSwitch() }
        }
    }

    if (denied) {
        // No header/Cancel (ADR-0042): the anchored keyboard toggle on
        // the left is the way back to a working mode. The parent hides
        // the anchored send in this state — the full-width denied copy
        // keeps the old layout.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                micDeniedMessage(hasImage, canRequestInPlace = hasRegistryOwner),
                color = colors.essentialYellowInk,
                fontSize = EssenciaTypeSizes.small,
                modifier = Modifier.weight(1f),
            )
        }
    } else {
        // Middle slot only (2026-12-28 handout): live timer + square-
        // segment level meter (ADR-0048/0053, desktop recording strip
        // order), ink-on-yellow per the ADR-0094 bar rework (official
        // waveform: solid ink bars, dotted tail). No hint label
        // (ADR-0053): timer + meter + send say it all. Locked to the
        // denied branch's exact 56dp row so the slot never shrinks
        // mid-glide (vertical bounce fix, 2026-12-28 handout).
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = dev.essencia.mobile.home.formatElapsed(elapsedMs),
                color = colors.essentialYellowInk,
                fontSize = EssenciaTypeSizes.body,
                fontFamily = FontFamily.Monospace,
                style = TextStyle(fontFeatureSettings = "tnum"),
            )
            Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
            RecordingLevelMeter(
                level,
                litColor = colors.essentialYellowInk,
                unlitColor = colors.essentialYellowInk.copy(alpha = 0.25f),
            )
        }
    }
}

internal enum class MicPermissionAction {
    START_RECORDING,
    REQUEST_IN_PLACE,
    DENY_WITHOUT_LAUNCHER,
}

internal fun resolveMicPermissionAction(
    hasPermission: Boolean,
    canRequestInPlace: Boolean,
): MicPermissionAction = when {
    hasPermission -> MicPermissionAction.START_RECORDING
    canRequestInPlace -> MicPermissionAction.REQUEST_IN_PLACE
    else -> MicPermissionAction.DENY_WITHOUT_LAUNCHER
}

/**
 * Mic-denied copy (ADR-0051 amendment, 2026-12-21): honest about
 * what the user can still do. [canRequestInPlace] distinguishes hosts
 * that can re-ask in place (Activity registry owner) from overlay /
 * session hosts that cannot; [hasImage] swaps the screenshot-specific
 * wording. Pure — unit-tested.
 */
internal fun micDeniedMessage(hasImage: Boolean, canRequestInPlace: Boolean): String = when {
    canRequestInPlace && hasImage ->
        "Microphone permission denied. Allow it in system settings, or switch to text for this screenshot."
    canRequestInPlace ->
        "Microphone permission denied. Allow it in system settings, or switch to text."
    hasImage ->
        "Microphone permission denied. This screenshot cannot take voice input."
    else ->
        "Microphone permission denied. Voice input is unavailable here."
}

/**
 * Only attaches an ActivityResult permission launcher when hosted inside an
 * owner that provides [LocalActivityResultRegistryOwner]. Overlay and
 * VoiceInteractionSession composer hosts lack that owner, so calling
 * [rememberLauncherForActivityResult] unconditionally crashed on Text -> Voice.
 */
@Composable
private fun rememberMicPermissionRequester(
    hasRegistryOwner: Boolean,
    onResult: (Boolean) -> Unit,
): (() -> Unit)? {
    if (!hasRegistryOwner) return null
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
        onResult = onResult,
    )
    return { launcher.launch(Manifest.permission.RECORD_AUDIO) }
}

internal fun startRecording(
    context: Context,
    recorder: VoiceRecorder,
    onStarted: (File) -> Unit,
    onFailed: () -> Unit = {},
) {
    // VoiceRecorder.start blocks on AudioRecord init; callers are
    // composition/permission callbacks — keep it off the main path
    // via a short-lived thread (VoiceRecorder's start/stop are
    // lock-synchronized against each other, matching Capture-
    // Processor's IO usage).
    Thread {
        val dir = File(context.applicationContext.filesDir, "audio").apply { mkdirs() }
        val file = File(dir, "voice-${System.currentTimeMillis()}.wav")
        val started = runCatching { recorder.start(file) }.getOrDefault(false)
        // Both outcomes post to the main thread (ADR-0051 amendment,
        // 2026-12-21): the failure path toasts and switches to text.
        Handler(Looper.getMainLooper()).post {
            if (started) onStarted(file) else onFailed()
        }
    }.start()
}

/** Undoes a start that landed after the composer was disposed (see
 *  [disposed] in VoiceComposer): stops the recorder and deletes the
 *  never-submitted .wav, both off the main thread. */
internal fun discardStartedRecording(recorder: VoiceRecorder, file: File) {
    Thread {
        runCatching { recorder.stop() }
        deleteUnsubmittedRecording(file, submitted = false)
    }.start()
}
