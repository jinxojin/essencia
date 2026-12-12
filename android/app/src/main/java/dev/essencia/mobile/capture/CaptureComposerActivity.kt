package dev.essencia.mobile.capture

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.material3.Icon
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.core.content.ContextCompat
import dev.essencia.mobile.R
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaTextField
import dev.essencia.mobile.identity.DeviceIdentityStore
import dev.essencia.mobile.theme.EssenciaPalette
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.essencia_core.CoreHandle
import java.io.File

/**
 * Standalone screenshot-input composer (ADR-0039): opened directly
 * by the Essential Key service / notification / assistant after a
 * screenshot+text or screenshot+voice gesture — the full app never
 * opens. Presented as a bottom sheet over a translucent window
 * (ADR-0040): the app behind stays visible above the sheet, and
 * tapping that visible area cancels, like Back. Its own task
 * (see manifest), excluded from recents; Back cancels (the bare
 * screenshot stays in Library). Inside it is a message row
 * (ADR-0042): mode toggle left, field/timer middle, yellow send
 * right; modes switch in-sheet. Text mode attaches
 * typed input via `setCaptureText`; voice mode records and attaches
 * via `attach_audio_to_capture`; either then enqueues auto-processing
 * (drained next time the app is foreground). The workspace core is
 * opened just for the save and closed again — no transport needed.
 */
class CaptureComposerActivity : ComponentActivity() {

    companion object {
        const val EXTRA_MODE = "dev.essencia.mobile.extra.COMPOSER_MODE"
        const val EXTRA_CAPTURE_ID = "dev.essencia.mobile.extra.COMPOSER_CAPTURE_ID"
        const val MODE_TEXT = "text"
        const val MODE_VOICE = "voice"

        fun intent(context: Context, mode: String, captureId: String): Intent =
            Intent(context, CaptureComposerActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        // No shell launch animation (ADR-0044): the OEM
                        // OPEN transition animates this window's black
                        // pre-first-frame surface over the app behind.
                        Intent.FLAG_ACTIVITY_NO_ANIMATION,
                )
                putExtra(EXTRA_MODE, mode)
                putExtra(EXTRA_CAPTURE_ID, captureId)
            }
    }

    private var recorder: VoiceRecorder? = null

    /** True while a save is in flight (mirrored from Compose): an
     *  outside tap must not finish mid-save (ADR-0045). */
    private var savingComposer = false

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        // Partial-height window (ADR-0045): touches outside the
        // sheet are delivered here as ACTION_OUTSIDE thanks to
        // FLAG_WATCH_OUTSIDE_TOUCH. They cancel, like Back.
        if (ev.action == MotionEvent.ACTION_OUTSIDE && !savingComposer) {
            finishNoAnimation()
            return true
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Belt-and-braces with FLAG_ACTIVITY_NO_ANIMATION (ADR-0044):
        // zero-length open transition from the activity side too.
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(
                OVERRIDE_TRANSITION_OPEN, 0, 0,
            )
        }
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    finishNoAnimation()
                }
            },
        )
        // Partial-height bottom window (ADR-0045): bounds hug the
        // sheet (layout sizes it here; gravity pins it bottom), so
        // SystemUI leaves bar appearance to the app behind instead
        // of painting its black translucent-window bar scrim over
        // this window. Deliberately NOT enableEdgeToEdge() and NOT
        // windowIsFloating (system side margins on this OEM).
        window.setLayout(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        window.setGravity(Gravity.BOTTOM)
        // Taps outside the sheet arrive as ACTION_OUTSIDE (handled
        // in dispatchTouchEvent) instead of a full-screen scrim.
        // NOT_TOUCH_MODAL is required alongside it (the dialog
        // pairing): without it this window captures outside touches
        // itself and no OUTSIDE event is ever delivered.
        window.addFlags(
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        )
        val themePrefs = getSharedPreferences("essencia_theme", MODE_PRIVATE)
        val themeMode = themePrefs.getString("theme_mode", "system") ?: "system"
        val extraDark = themePrefs.getBoolean("extra_dark", false)
        val systemDark = (resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        val palette = when (themeMode) {
            "light" -> EssenciaPalette.Light
            "dark" -> if (extraDark) EssenciaPalette.ExtraDark else EssenciaPalette.Dark
            else -> if (systemDark) {
                if (extraDark) EssenciaPalette.ExtraDark else EssenciaPalette.Dark
            } else {
                EssenciaPalette.Light
            }
        }
        val mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_TEXT
        val captureId = intent.getStringExtra(EXTRA_CAPTURE_ID).orEmpty()
        setContent {
            EssenciaTheme(palette) {
                // Partial-height window hugs the sheet (ADR-0045): wrap
                // height so the window never covers the display.
                Box(modifier = Modifier.fillMaxWidth()) {
                    ComposerContent(
                        initialMode = mode,
                        captureId = captureId,
                        onRecorderReady = { recorder = it },
                        onBusyChanged = { savingComposer = it },
                        onFinish = { finishNoAnimation() },
                    )
                }
            }
        }
    }

    /** Finishes with no close transition (ADR-0044). */
    private fun finishNoAnimation() {
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(
                OVERRIDE_TRANSITION_CLOSE, 0, 0,
            )
        }
        finish()
    }

    override fun onDestroy() {
        // Leaving without Stop discards the in-progress recording
        // (never attached); the bare screenshot stays unprocessed.
        runCatching { recorder?.stop() }
        super.onDestroy()
    }

    /** Opens the workspace core for one save, then closes it. */
    private suspend fun withCore(block: (CoreHandle) -> Unit): Boolean =
        withContext(Dispatchers.IO) {
            val stored = DeviceIdentityStore(applicationContext).load()
                ?: return@withContext false
            val core = CoreHandle.open(
                File(applicationContext.filesDir, "essencia.db").absolutePath,
                stored.deviceId,
                stored.vaultKeyBase64,
            )
            try {
                block(core)
                true
            } finally {
                core.close()
            }
        }

    @Composable
    private fun ComposerContent(
        initialMode: String,
        captureId: String,
        onRecorderReady: (VoiceRecorder) -> Unit,
        onBusyChanged: (Boolean) -> Unit,
        onFinish: () -> Unit,
    ) {
        val colors = EssenciaTheme.colors
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        var loadError by remember { mutableStateOf<String?>(null) }
        var busy by remember { mutableStateOf(false) }
        // Switchable in-sheet (ADR-0042): the gesture chooses the
        // starting mode; the left icon flips between text and voice
        // without finishing. The draft text is hoisted so a
        // text -> voice -> text round trip keeps it.
        var composerMode by remember { mutableStateOf(initialMode) }
        var text by remember { mutableStateOf("") }
        LaunchedEffect(busy) { onBusyChanged(busy) }

        // Resolve the target capture (one short core open; closed
        // again immediately). No image preview is shown (ADR-0041):
        // the bottom sheet leaves the real screen visible above it,
        // which is the screenshot's own context.
        LaunchedEffect(captureId) {
            if (captureId.isBlank()) {
                loadError = "Missing capture."
                return@LaunchedEffect
            }
            val capture = withContext(Dispatchers.IO) {
                val stored = DeviceIdentityStore(context).load()
                if (stored == null) {
                    null
                } else {
                    val core = CoreHandle.open(
                        File(context.filesDir, "essencia.db").absolutePath,
                        stored.deviceId,
                        stored.vaultKeyBase64,
                    )
                    try {
                        core.getCapture(captureId)
                    } finally {
                        core.close()
                    }
                }
            }
            if (capture == null) {
                loadError = "Capture not found."
            }
        }

        // Bottom inset the sheet must clear: whichever is taller, the
        // IME when it is up or the navigation bar when it is not. This
        // replaces the old full-screen windowInsetsPadding/imePadding
        // pair now that only the sheet is laid out (ADR-0040).
        val density = LocalDensity.current
        val bottomInset = with(density) {
            maxOf(
                WindowInsets.ime.getBottom(density),
                WindowInsets.navigationBars.getBottom(density),
            ).toDp()
        }
        val sheetSource = remember { MutableInteractionSource() }

        // Partial-height window (ADR-0045): this Box wraps the sheet, so
        // the window bounds hug it. Taps outside arrive as
        // ACTION_OUTSIDE on the activity (see dispatchTouchEvent)
        // and cancel the same way; there is no full-screen scrim.
        Box(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = bottomInset)
                    // Floating dock margins (ADR-0046), mirroring the
                    // search dock: detached from the screen edges by
                    // token margins — md sides, sm below the sheet
                    // (on top of the IME/nav clearance above).
                    .padding(
                        start = EssenciaSpacing.md,
                        end = EssenciaSpacing.md,
                        bottom = EssenciaSpacing.sm,
                    )
                    .clip(CircleShape)
                    .background(colors.surfaceRaised, CircleShape)
                    .border(1.dp, colors.essentialYellow, CircleShape)
                    // The sheet consumes its own taps so touches on
                    // non-button parts (labels, field) never leak to
                    // the app behind the window.
                    .clickable(
                        interactionSource = sheetSource,
                        indication = null,
                    ) { }
                    .padding(
                        start = EssenciaSpacing.md,
                        end = EssenciaSpacing.md,
                        top = EssenciaSpacing.md,
                        bottom = EssenciaSpacing.md,
                    ),
            ) {
                if (loadError != null) {
                    Text(
                        loadError!!,
                        color = colors.textPrimary,
                        fontSize = EssenciaTypeSizes.body,
                    )
                    Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
                    EssenciaButton(
                        label = "Close",
                        variant = EssenciaButtonVariant.Primary,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onFinish,
                    )
                    return@Column
                }

                if (composerMode == MODE_VOICE) {
                    VoiceComposer(
                        captureId = captureId,
                        onRecorderReady = onRecorderReady,
                        onFinish = onFinish,
                        onSwitchToText = { composerMode = MODE_TEXT },
                        onSave = { file, durationMs, done ->
                            scope.launch {
                                busy = true
                                val ok = runCatching {
                                    withCore { core ->
                                        core.attachAudioToCapture(
                                            captureId,
                                            file.absolutePath,
                                            durationMs.toULong(),
                                        )
                                    }
                                }.getOrDefault(false)
                                if (ok) {
                                    AutoProcessQueue.enqueue(context, captureId)
                                }
                                busy = false
                                done(ok)
                            }
                        },
                    )
                } else {
                    // Message-composer row (ADR-0042): mode toggle on
                    // the left, the field filling the middle, the
                    // yellow send icon on the right. No header, no
                    // Cancel — tap outside or Back dismisses.
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ComposerModeToggle(
                            iconRes = R.drawable.ic_microphone,
                            description = "Voice input",
                            enabled = !busy,
                            onClick = { composerMode = MODE_VOICE },
                        )
                        Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                        EssenciaTextField(
                            value = text,
                            onValueChange = { text = it },
                            placeholder = "Add text about this screenshot…",
                            // Single line (ADR-0042): the narrower field
                            // would otherwise wrap the placeholder to
                            // two lines when empty, growing the sheet
                            // vs. its typed/voice heights.
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                        ComposerSendButton(
                            enabled = text.isNotBlank() && !busy,
                            onClick = {
                                busy = true
                                scope.launch {
                                    val ok = runCatching {
                                        withCore { core ->
                                            core.setCaptureText(
                                                captureId,
                                                sharedTextTitle(text),
                                                sharedTextBody(text),
                                            )
                                        }
                                    }.getOrDefault(false)
                                    if (ok) {
                                        AutoProcessQueue.enqueue(context, captureId)
                                        onFinish()
                                    } else {
                                        busy = false
                                    }
                                }
                            },
                        )
                    }
                    // Equaliser (ADR-0042): voice mode's hint line
                    // below its row makes that sheet taller; this
                    // spacer gives text mode the same height (tuned
                    // on device). Kept last so the toggle/field row
                    // sits at the same y in both modes.
                    Spacer(
                        modifier = Modifier.height(
                            EssenciaSpacing.md + EssenciaSpacing.xs,
                        ),
                    )
                }
            }
        }
    }

    /**
     * Left-edge mode toggle (ADR-0042): microphone in text mode,
     * keyboard in voice mode. A 48dp hit area with a 24dp glyph;
     * no fill — the yellow send at the other end is the sheet's
     * one action.
     */
    @Composable
    private fun ComposerModeToggle(
        iconRes: Int,
        description: String,
        enabled: Boolean,
        onClick: () -> Unit,
    ) {
        val colors = EssenciaTheme.colors
        Box(
            modifier = Modifier
                .size(EssenciaSpacing.xxl)
                .clip(CircleShape)
                .semantics { contentDescription = description }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    enabled = enabled,
                ) { onClick() },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = if (enabled) colors.textPrimary else colors.textMuted,
                modifier = Modifier.size(EssenciaSpacing.lg),
            )
        }
    }

    /**
     * Yellow send icon (ADR-0042, always yellow per ADR-0046):
     * solid Essential Yellow circle — the sheet's one Execute —
     * with the ink plane glyph. Disabled (nothing to send / save
     * in flight) the fill stays yellow and only the glyph fades
     * to translucent ink.
     */
    @Composable
    private fun ComposerSendButton(
        enabled: Boolean,
        onClick: () -> Unit,
    ) {
        val colors = EssenciaTheme.colors
        Box(
            modifier = Modifier
                .size(EssenciaSpacing.xxl)
                .clip(CircleShape)
                .background(colors.essentialYellow)
                .semantics { contentDescription = "Send" }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    enabled = enabled,
                ) { onClick() },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_send),
                contentDescription = null,
                // Disabled: translucent ink glyph on the same yellow
                // fill (essentialYellowText would vanish into the
                // fill in the Dark palettes, where both are #FFD400).
                tint = if (enabled) {
                    colors.essentialYellowInk
                } else {
                    colors.essentialYellowInk.copy(alpha = 0.4f)
                },
                modifier = Modifier.size(EssenciaSpacing.lg),
            )
        }
    }

    @Composable
    private fun VoiceComposer(
        captureId: String,
        onRecorderReady: (VoiceRecorder) -> Unit,
        onFinish: () -> Unit,
        onSwitchToText: () -> Unit,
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
        var denied by remember { mutableStateOf(false) }
        var saving by remember { mutableStateOf(false) }
        var recordingFile by remember { mutableStateOf<File?>(null) }

        val permissionLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { granted ->
            if (granted) {
                startRecording(recorder) { file ->
                    recordingFile = file
                    recording = true
                }
            } else {
                denied = true
            }
        }

        LaunchedEffect(Unit) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO,
            ) == PackageManager.PERMISSION_GRANTED
            if (granted) {
                startRecording(recorder) { file ->
                    recordingFile = file
                    recording = true
                }
            } else {
                permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }

        LaunchedEffect(recording) {
            while (recording) {
                elapsedMs = recorder.elapsedMs()
                kotlinx.coroutines.delay(200)
            }
        }

        // Leaving voice mode without sending discards the recording
        // (ADR-0042), exactly like Cancel/Back did: stop the recorder
        // so no orphan recording keeps running over the text mode.
        // stop() is idempotent, so the post-save dispose is a no-op.
        DisposableEffect(recorder) {
            onDispose { runCatching { recorder.stop() } }
        }

        if (denied) {
            // No header/Cancel (ADR-0042): the keyboard toggle on the
            // left is the way back to a working mode.
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ComposerModeToggle(
                    iconRes = R.drawable.ic_keyboard,
                    description = "Text input",
                    enabled = true,
                    onClick = onSwitchToText,
                )
                Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                Text(
                    "Microphone permission denied — this screenshot cannot take voice input.",
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.small,
                    modifier = Modifier.weight(1f),
                )
            }
            // Same height as the normal voice sheet (hint row omitted
            // here, so pad to the text-mode equaliser instead).
            Spacer(
                modifier = Modifier.height(
                    EssenciaSpacing.lg + EssenciaSpacing.md,
                ),
            )
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ComposerModeToggle(
                    iconRes = R.drawable.ic_keyboard,
                    description = "Text input",
                    enabled = !saving,
                    onClick = onSwitchToText,
                )
                Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                Box(
                    modifier = Modifier
                        .padding(horizontal = EssenciaSpacing.sm)
                        .size(EssenciaSpacing.sm)
                        .clip(CircleShape)
                        .background(colors.error),
                )
                Text(
                    text = dev.essencia.mobile.home.formatElapsed(elapsedMs),
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.body,
                    fontFamily = FontFamily.Monospace,
                    style = TextStyle(fontFeatureSettings = "tnum"),
                )
                Spacer(modifier = Modifier.weight(1f))
                // Yellow send = stop + attach (ADR-0042); it takes the
                // Stop button's old place and action.
                ComposerSendButton(
                    enabled = recording && !saving,
                    onClick = {
                        val file = recordingFile ?: return@ComposerSendButton
                        saving = true
                        recording = false
                        scope.launch {
                            // stop() finalizes the WAV and returns the
                            // recorded duration (the attach label).
                            val durationMs =
                                withContext(Dispatchers.IO) { recorder.stop() }
                            onSave(file, durationMs) { ok ->
                                if (ok) {
                                    onFinish()
                                } else {
                                    saving = false
                                }
                            }
                        }
                    },
                )
            }
            Text(
                "Recording attaches to this screenshot when you send.",
                color = colors.textMuted,
                fontSize = EssenciaTypeSizes.small,
                modifier = Modifier.padding(top = EssenciaSpacing.sm),
            )
        }
    }

    private fun startRecording(
        recorder: VoiceRecorder,
        onStarted: (File) -> Unit,
    ) {
        // VoiceRecorder.start blocks on AudioRecord init; callers are
        // composition/permission callbacks — keep it off the main path
        // via a short-lived thread (recorder itself is thread-safe
        // around start/stop, matching CaptureProcessor's IO usage).
        Thread {
            val dir = File(applicationContext.filesDir, "audio").apply { mkdirs() }
            val file = File(dir, "voice-${System.currentTimeMillis()}.wav")
            val started = runCatching { recorder.start(file) }.getOrDefault(false)
            if (started) {
                runOnUiThread { onStarted(file) }
            }
        }.start()
    }
}
