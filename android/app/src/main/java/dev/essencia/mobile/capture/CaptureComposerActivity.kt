package dev.essencia.mobile.capture

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.ImageBitmap
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.essencia.mobile.library.decodeSampled
import dev.essencia.mobile.theme.EssenciaIcons
import dev.essencia.mobile.theme.EssenciaPalette
import dev.essencia.mobile.theme.EssenciaTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File

/**
 * Standalone screenshot-input composer (ADR-0039): opened directly
 * by the Essential Key service / notification / assistant after a
 * screenshot+text or screenshot+voice gesture — the full app never
 * opens. Nothing-style capture presentation (ADR-0049/0051): the
 * screenshot shrinks into a croppable image on black above the
 * dock; the dock glides in, and send slides everything right.
 * Its own task (see manifest), excluded from recents. The
 * capture is NOT saved until send (ADR-0052): the service hands
 * over a temp screenshot file + title; dismissing discards it,
 * sending saves the (possibly cropped) image as a new capture,
 * then attaches text (`setCaptureText`, skipped when blank) or
 * voice (`attach_audio_to_capture`) and enqueues auto-processing
 * (drained next time the app is foreground). The workspace core
 * is opened just for the save and closed again — no transport
 * needed.
 */
class CaptureComposerActivity : ComponentActivity() {

    companion object {
        const val EXTRA_MODE = "dev.essencia.mobile.extra.COMPOSER_MODE"
        const val EXTRA_IMAGE_PATH = "dev.essencia.mobile.extra.COMPOSER_IMAGE_PATH"
        const val EXTRA_TITLE = "dev.essencia.mobile.extra.COMPOSER_TITLE"

        /** Hold-to-talk session id (ADR-0065); 0 = not armed. */
        const val EXTRA_PUSH_TO_TALK_SESSION =
            "dev.essencia.mobile.extra.COMPOSER_PUSH_TO_TALK_SESSION"

        /** Hardware button source for the pre-start yellow outline wrap. */
        const val EXTRA_OUTLINE_SOURCE =
            "dev.essencia.mobile.extra.COMPOSER_OUTLINE_SOURCE"

        /** Explicit outline anchor (shade triggers wrap from the top
         *  edge): edge name + fraction along it. Wins over
         *  [EXTRA_OUTLINE_SOURCE] when present. */
        const val EXTRA_OUTLINE_EDGE =
            "dev.essencia.mobile.extra.COMPOSER_OUTLINE_EDGE"
        const val EXTRA_OUTLINE_FRACTION =
            "dev.essencia.mobile.extra.COMPOSER_OUTLINE_FRACTION"
        const val MODE_TEXT = "text"
        const val MODE_VOICE = "voice"

        // Internal: the outline-origin override type is internal, and
        // every caller lives in this module.
        internal fun intent(
            context: Context,
            mode: String,
            imagePath: String,
            title: String,
            pushToTalkSessionId: Long = 0L,
            outlineSource: PushToTalkSource = PushToTalkSource.ESSENTIAL_KEY,
            outlineOriginOverride: OutlineOrigin? = null,
        ): Intent =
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
                putExtra(EXTRA_IMAGE_PATH, imagePath)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_PUSH_TO_TALK_SESSION, pushToTalkSessionId)
                putExtra(EXTRA_OUTLINE_SOURCE, outlineSource.name)
                if (outlineOriginOverride != null) {
                    putExtra(EXTRA_OUTLINE_EDGE, outlineOriginOverride.edge.name)
                    putExtra(EXTRA_OUTLINE_FRACTION, outlineOriginOverride.yFraction)
                }
            }
    }

    private var recorder: VoiceRecorder? = null

    /** Insets controller kept for the focus-time hide (ADR-0058). */
    private var insetsController: WindowInsetsControllerCompat? = null

    /** Cancel handler registered by the composer content (ADR-0055):
     *  Back runs the reverse-entry animation through it; null before
     *  composition / after dispose falls back to an instant finish. */
    private var cancelRequest: (() -> Unit)? = null

    /** True only for screenshot entries: the live system bars hide
     *  for those (the screenshot carries its own frozen bars). No-image
     *  entries keep the live bars visible and clear the nav bar with
     *  the dock inset instead of hiding/flickering it. */
    private var hasScreenshotImage: Boolean = false

    /** Temp screenshot handed over by the service (ADR-0052);
     *  deleted on destroy — the core copies its bytes on save. */
    private var tempImagePath: String? = null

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
                    // Cancel runs the entry animation backwards
                    // (ADR-0055) inside the content; only an
                    // uncomposed content finishes instantly.
                    val cancel = cancelRequest
                    if (cancel != null) cancel() else finishNoAnimation()
                }
            },
        )
        // Read the entry extras before touching the window bars: a
        // screenshot entry hides the live bars (its frozen bars ride
        // inside the image), a no-image entry must never hide or
        // flicker them.
        val palette = resolveComposerPalette(this)
        val iconPack = EssenciaIcons.savedIconPack(this)
        val mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_TEXT
        val imagePath = intent.getStringExtra(EXTRA_IMAGE_PATH).orEmpty()
        val sourceTitle = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        val pushToTalkSessionId =
            intent.getLongExtra(EXTRA_PUSH_TO_TALK_SESSION, 0L)
        val outlineSource = intent.getStringExtra(EXTRA_OUTLINE_SOURCE)
            ?.let { raw -> runCatching { PushToTalkSource.valueOf(raw) }.getOrNull() }
            ?: PushToTalkSource.ESSENTIAL_KEY
        val outlineOriginOverride = intent.getStringExtra(EXTRA_OUTLINE_EDGE)
            ?.let { raw ->
                runCatching { OutlineOriginEdge.valueOf(raw) }.getOrNull()
            }
            ?.let { edge ->
                OutlineOrigin(
                    edge,
                    intent.getFloatExtra(EXTRA_OUTLINE_FRACTION, 0.5f),
                )
            }
        val outlineOrigin =
            outlineOriginOverride ?: resolveOutlineOrigin(outlineSource)
        hasScreenshotImage = imagePath.isNotBlank()
        tempImagePath = imagePath.takeIf { it.isNotBlank() }
        // Fullscreen opaque black window (ADR-0049) for screenshot
        // entries: the Nothing Essential capture presentation — the
        // shrunk screenshot floats on black with the dock below it.
        // No-image entries stay translucent over the live screen with
        // its bars untouched; the dock clears the nav bar through
        // respectNavigationBarInset below.
        enableEdgeToEdge()
        if (hasScreenshotImage) {
            // Device-verification 2026-12-15: the focus-gained hide
            // below animates the live bars folding up at entry,
            // competing with the shrink-in. FLAG_FULLSCREEN from
            // creation should keep the status bar from ever appearing
            // for this window (no fold to watch); the
            // insets-controller hides remain for transient-swipe
            // behavior. Needs on-device confirmation (ignored on some
            // API 35+ edge-to-edge builds).
            window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        }
        val insetsController =
            WindowInsetsControllerCompat(window, window.decorView)
        this.insetsController = insetsController
        insetsController.apply {
            // Screenshot entries: icons are always light because the
            // surround is always black (ExtraDark token), whatever the
            // palette. No-image entries: bar icons follow the palette
            // over the live screen behind.
            val lightBars = !hasScreenshotImage && palette == EssenciaPalette.Light
            isAppearanceLightStatusBars = lightBars
            isAppearanceLightNavigationBars = lightBars
            if (hasScreenshotImage) {
                // Hide the live status bar for the whole presentation
                // (ADR-0058): the screenshot already contains its own
                // frozen status bar aligned to the screen rect, so a
                // visible live bar doubles it during shrink/expand and
                // its black window background swaps jankily against the
                // screenshot's bar at finish. Transient swipe reveals
                // it; the system restores it when this window finishes.
                // Posted so the hide lands before the first frame.
                systemBarsBehavior =
                    WindowInsetsControllerCompat
                        .BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                // Synchronous attempt (2026-12-15): hide before first
                // frame so bars are transparent/gone when the entry
                // animation starts, not folding during it. May no-op
                // pre-attach (see onWindowFocusChanged) — harmless.
                hide(
                    WindowInsetsCompat.Type.statusBars() or
                        WindowInsetsCompat.Type.navigationBars(),
                )
            }
        }
        if (hasScreenshotImage) {
            window.decorView.post {
                insetsController.hide(
                    WindowInsetsCompat.Type.statusBars() or
                        WindowInsetsCompat.Type.navigationBars(),
                )
            }
        }
        // Pre-decode at full resolution BEFORE the first frame
        // (ADR-0060): the async produceState decode landed
        // mid-entry, popping the image in after several black
        // frames and hitching the spring start. The decode runs
        // on IO while this window is still the black starting
        // window (windowBackground == the black surround), so
        // the wait is invisible. Null (missing/undecodable)
        // falls back to the async path in CropImageArea.
        val preloadBitmap: ImageBitmap? = if (imagePath.isBlank()) {
            null
        } else {
            runBlocking(Dispatchers.IO) {
                decodeSampled(File(imagePath), targetPx = 4096)
            }
        }
        setContent {
            EssenciaTheme(palette, iconPack) {
                ComposerContent(
                    initialMode = mode,
                    imagePath = imagePath,
                    sourceTitle = sourceTitle,
                    pushToTalkSessionId = pushToTalkSessionId,
                    initialBitmap = preloadBitmap,
                    outlineOrigin = outlineOrigin,
                    // No-image entries keep the live nav bar visible;
                    // the dock clears it cleanly through the inset.
                    respectNavigationBarInset = !hasScreenshotImage,
                    onRecorderReady = { recorder = it },
                    onFinish = { finishNoAnimation() },
                    onRegisterCancel = { cancelRequest = it },
                    onWindowAlpha = { setWindowAlpha(it) },
                    // Meeting Mode handoff (Slice 6, ADR-0111 fast
                    // entry, Android 14+ safe): the seed WAV path rides
                    // the launch intent; the opened app seeds the
                    // service from the foreground (autostart on — the
                    // composer no longer starts the session itself).
                    onMeetingHandoff = { seedWavPath ->
                        MeetingRecorderController.launchMeetingHandoff(this, seedWavPath)
                        finishNoAnimation()
                    },
                )
            }
        }
    }

    /**
     * Window-level alpha for the cancel exit fade (ADR-0060
     * follow-up): WM blends the whole window (incl. the bitmap
     * surface) over the activity below, so the aligned handoff
     * is a crossfade and the surface teardown frame is masked.
     * Only driven during the last quarter of the reverse.
     */
    private fun setWindowAlpha(alpha: Float) {
        val lp = window.attributes
        if (lp.alpha != alpha) {
            lp.alpha = alpha
            window.attributes = lp
        }
    }

    override fun onResume() {
        super.onResume()
        dev.essencia.mobile.sync.AutoSync.markForeground(this)
    }

    override fun onPause() {
        dev.essencia.mobile.sync.AutoSync.markBackground()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // The pre-attach post{} hide is a no-op (controller needs an
        // attached window — verified on device, ADR-0058): re-hide
        // on every focus gain, which is also after any transient
        // swipe reveal settles. Guarded to focus gained only.
        if (hasFocus && hasScreenshotImage) {
            // Both bars: status-only hide was ignored on this OEM
            // (verified on device) — full immersive hide is honored.
            insetsController?.hide(
                WindowInsetsCompat.Type.statusBars() or
                    WindowInsetsCompat.Type.navigationBars(),
            )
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
        // (never attached); the temp screenshot is deleted either
        // way (saved captures own their blob copy by now — ADR-0052).
        // The recorder stop runs off the main thread: stop() joins
        // the capture thread (up to 2s) and does file IO. The
        // composer's own dispose deletes the discarded .wav (and a
        // second stop here is idempotent under the recorder lock).
        val abandonedRecorder = recorder
        recorder = null
        Thread { runCatching { abandonedRecorder?.stop() } }.start()
        tempImagePath?.let { runCatching { File(it).delete() } }
        super.onDestroy()
    }

}
