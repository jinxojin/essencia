package dev.essencia.mobile.capture

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaTextField
import dev.essencia.mobile.identity.DeviceIdentityStore
import dev.essencia.mobile.theme.EssenciaPalette
import dev.essencia.mobile.theme.EssenciaRadius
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
 * opens. Its own task (see manifest), excluded from recents; Back
 * cancels (the bare screenshot stays in Library). Text mode attaches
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
                    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP,
                )
                putExtra(EXTRA_MODE, mode)
                putExtra(EXTRA_CAPTURE_ID, captureId)
            }
    }

    private var recorder: VoiceRecorder? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val themePrefs = getSharedPreferences("essencia_theme", MODE_PRIVATE)
        val themeMode = themePrefs.getString("theme_mode", "system") ?: "system"
        val extraDark = themePrefs.getBoolean("extra_dark", false)
        val mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_TEXT
        val captureId = intent.getStringExtra(EXTRA_CAPTURE_ID).orEmpty()
        setContent {
            val systemDark = isSystemInDarkTheme()
            val palette = when (themeMode) {
                "light" -> EssenciaPalette.Light
                "dark" -> if (extraDark) EssenciaPalette.ExtraDark else EssenciaPalette.Dark
                else -> if (systemDark) {
                    if (extraDark) EssenciaPalette.ExtraDark else EssenciaPalette.Dark
                } else {
                    EssenciaPalette.Light
                }
            }
            EssenciaTheme(palette) {
                val colors = EssenciaTheme.colors
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(colors.background)
                        .windowInsetsPadding(WindowInsets.systemBars),
                ) {
                    ComposerContent(
                        mode = mode,
                        captureId = captureId,
                        onRecorderReady = { recorder = it },
                        onFinish = { finish() },
                    )
                }
            }
        }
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
        mode: String,
        captureId: String,
        onRecorderReady: (VoiceRecorder) -> Unit,
        onFinish: () -> Unit,
    ) {
        val colors = EssenciaTheme.colors
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        var imageFile by remember { mutableStateOf<File?>(null) }
        var loadError by remember { mutableStateOf<String?>(null) }
        var busy by remember { mutableStateOf(false) }

        // Resolve the target capture and its image for the preview
        // (one short core open; closed again immediately).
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
            } else {
                imageFile = capture.imageAsset
                    ?.let { File(context.filesDir, "blobs/$it") }
                    ?.takeIf { it.isFile }
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .imePadding()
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

            val bitmap = dev.essencia.mobile.library.rememberCaptureBitmap(
                imageFile,
                "full",
            )
            if (bitmap != null) {
                Image(
                    bitmap = bitmap,
                    contentDescription = "Screenshot preview",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(209.dp)
                        .clip(RoundedCornerShape(EssenciaRadius.medium)),
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            }

            if (mode == MODE_VOICE) {
                VoiceComposer(
                    captureId = captureId,
                    onRecorderReady = onRecorderReady,
                    onFinish = onFinish,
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
                var text by remember { mutableStateOf("") }
                Text(
                    "Screenshot note",
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.body,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                EssenciaTextField(
                    value = text,
                    onValueChange = { text = it },
                    placeholder = "Add text about this screenshot…",
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    EssenciaButton(
                        label = "Cancel",
                        variant = EssenciaButtonVariant.Ghost,
                        enabled = !busy,
                        onClick = onFinish,
                    )
                    Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                    EssenciaButton(
                        label = "Save note",
                        variant = EssenciaButtonVariant.Primary,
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
            }
        }
    }

    @Composable
    private fun VoiceComposer(
        captureId: String,
        onRecorderReady: (VoiceRecorder) -> Unit,
        onFinish: () -> Unit,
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

        Text(
            "Screenshot voice",
            color = colors.textPrimary,
            fontSize = EssenciaTypeSizes.body,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        if (denied) {
            Text(
                "Microphone permission denied — this screenshot cannot take voice input.",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
            EssenciaButton(
                label = "Close",
                variant = EssenciaButtonVariant.Primary,
                modifier = Modifier.fillMaxWidth(),
                onClick = onFinish,
            )
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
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
                EssenciaButton(
                    label = "Cancel",
                    variant = EssenciaButtonVariant.Ghost,
                    enabled = !saving,
                    onClick = onFinish,
                )
                Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                EssenciaButton(
                    label = "Stop",
                    variant = EssenciaButtonVariant.Primary,
                    enabled = recording && !saving,
                    onClick = {
                        val file = recordingFile ?: return@EssenciaButton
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
                "Recording attaches to this screenshot when you stop.",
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
