package dev.essencia.mobile.assistant

import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import dev.essencia.mobile.EssenciaActivity
import dev.essencia.mobile.capture.CaptureComposerActivity
import dev.essencia.mobile.capture.ComposerContent
import dev.essencia.mobile.capture.MeetingRecorderController
import dev.essencia.mobile.capture.OverlayRootLayout
import dev.essencia.mobile.capture.OverlayViewTreeOwner
import dev.essencia.mobile.capture.PushToTalkSource
import dev.essencia.mobile.capture.VoiceRecorder
import dev.essencia.mobile.capture.copyToSoftwareBitmap
import dev.essencia.mobile.capture.resolveComposerPalette
import dev.essencia.mobile.capture.resolveOutlineOrigin
import dev.essencia.mobile.essentialkey.CaptureAccessibles
import dev.essencia.mobile.essentialkey.EssentialKeyService
import dev.essencia.mobile.theme.EssenciaIcons
import dev.essencia.mobile.theme.EssenciaPalette
import dev.essencia.mobile.theme.EssenciaTheme

/**
 * Default-assistant entry (ADR-0012): when Essencia is chosen as the
 * phone's digital assistant app, the system binds [EssenciaAssistService]
 * and shows a session on the assistant gesture (hold power / home).
 *
 * Screenshot+text / screenshot+voice modes host [ComposerContent] directly
 * inside the native `TYPE_VOICE_INTERACTION` session window and consume
 * Android's system-supplied [VoiceInteractionSession.onHandleScreenshot]
 * callback with zero 400 ms delay or Activity launch.
 */
internal enum class AssistScreenshotAction {
    SHOW_NATIVE,
    FALLBACK_KEY_SERVICE,
    SHOW_DOCK_ONLY,
}

internal fun resolveAssistScreenshotAction(
    hasScreenshot: Boolean,
    hasKeyService: Boolean,
): AssistScreenshotAction = when {
    hasScreenshot -> AssistScreenshotAction.SHOW_NATIVE
    hasKeyService -> AssistScreenshotAction.FALLBACK_KEY_SERVICE
    else -> AssistScreenshotAction.SHOW_DOCK_ONLY
}

class EssenciaAssistService : VoiceInteractionService()

class EssenciaAssistSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession =
        EssenciaAssistSession(this)
}

class EssenciaAssistSession(
    service: VoiceInteractionSessionService,
) : VoiceInteractionSession(service) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val treeOwner = OverlayViewTreeOwner()
    private var composerMode by mutableStateOf<String?>(null)
    private var screenshotBitmap by mutableStateOf<Bitmap?>(null)
    private var screenshotResolved by mutableStateOf(false)
    private var showCloseButton by mutableStateOf(false)
    private var palette by mutableStateOf(EssenciaPalette.Dark)
    private var pendingScreenshot: Bitmap? = null
    private var sessionGeneration: Long = 0L
    private var activeRecorder: VoiceRecorder? = null
    private var cancelHandler: (() -> Unit)? = null

    private val screenshotFallback = Runnable {
        if (!screenshotResolved) {
            fallbackToKeyServiceOrDockOnly()
        }
    }

    override fun onCreateContentView(): View {
        val root = OverlayRootLayout(context) {
            val cancel = cancelHandler
            if (cancel != null) cancel() else finish()
        }
        root.isFocusableInTouchMode = true

        val composeView = ComposeView(context)
        treeOwner.attachTo(root)
        treeOwner.attachTo(composeView)

        palette = resolveComposerPalette(context)
        val iconPack = EssenciaIcons.savedIconPack(context)
        composeView.setContent {
            val mode = composerMode
            if (mode != null && screenshotResolved) {
                EssenciaTheme(palette, iconPack) {
                    ComposerContent(
                        initialMode = mode,
                        imagePath = "",
                        sourceTitle = "Screenshot",
                        // Power-button voice is tap-to-talk, never hold-to-talk (ADR-0102).
                        pushToTalkSessionId = 0L,
                        initialBitmap = null,
                        inMemoryBitmap = screenshotBitmap,
                        showCloseButton = showCloseButton,
                        outlineOrigin = resolveOutlineOrigin(PushToTalkSource.POWER_BUTTON),
                        // Session window draws beside the live nav bar.
                        respectNavigationBarInset = true,
                        onRecorderReady = { activeRecorder = it },
                        onFinish = { finish() },
                        onRegisterCancel = { cancelHandler = it },
                        onWindowAlpha = { /* Window alpha managed by VoiceInteractionSession */ },
                        // Meeting Mode handoff (Slice 6, ADR-0111 fast
                        // entry, Android 14+ safe): the session never
                        // calls startForegroundService from the
                        // background — the seed WAV path rides the
                        // assistant activity launch and the opened app
                        // seeds the service from the foreground.
                        onMeetingHandoff = { seedWavPath ->
                            launchMeetingHandoff(seedWavPath)
                            finish()
                        },
                    )
                }
            }
        }
        root.addView(
            composeView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        return root
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        val mode = CaptureAccessibles.assistAction(context)
        val targetComposerMode = when (mode) {
            CaptureAccessibles.ASSIST_SCREENSHOT_TEXT -> CaptureComposerActivity.MODE_TEXT
            CaptureAccessibles.ASSIST_SCREENSHOT_VOICE -> CaptureComposerActivity.MODE_VOICE
            else -> null
        }
        if (targetComposerMode != null) {
            // Preserve any screenshot delivered by the system right before onShow().
            // sessionGeneration only bumps on hide/destroy so an early copy that
            // completes right after onShow() still attaches cleanly.
            val earlyScreenshot = pendingScreenshot
            pendingScreenshot = null
            resetCaptureState()
            palette = resolveComposerPalette(context)
            showCloseButton =
                context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
            composerMode = targetComposerMode
            window?.window?.setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
            )
            treeOwner.moveToResumed()
            if (earlyScreenshot != null) {
                screenshotBitmap = earlyScreenshot
                screenshotResolved = true
            } else {
                // Wait briefly for onHandleScreenshot; if the system delivers null
                // or omits it, fall back to EssentialKeyService overlay capture.
                mainHandler.postDelayed(screenshotFallback, SCREENSHOT_WAIT_MS)
            }
            return
        }
        openMode(EssenciaActivity.MODE_NOTE)
        hide()
    }

    override fun onHandleScreenshot(screenshot: Bitmap?) {
        super.onHandleScreenshot(screenshot)
        if (screenshot == null) {
            if (composerMode != null && !screenshotResolved) {
                mainHandler.removeCallbacks(screenshotFallback)
                fallbackToKeyServiceOrDockOnly()
            }
            return
        }
        val expectedGen = sessionGeneration
        Thread {
            val copied = copyToSoftwareBitmap(screenshot)
            mainHandler.post {
                if (copied == null) {
                    if (sessionGeneration == expectedGen && composerMode != null && !screenshotResolved) {
                        mainHandler.removeCallbacks(screenshotFallback)
                        fallbackToKeyServiceOrDockOnly()
                    }
                    return@post
                }
                if (sessionGeneration != expectedGen) {
                    if (!copied.isRecycled) copied.recycle()
                    return@post
                }
                if (screenshotResolved) {
                    // Late arrival: the wait already resolved (dock-only
                    // or key-service fallback) — never swap the image
                    // under a live composer.
                    if (!copied.isRecycled) copied.recycle()
                    return@post
                }
                if (composerMode == null) {
                    // System delivered screenshot before onShow(); buffer it.
                    val previous = pendingScreenshot
                    pendingScreenshot = copied
                    if (previous != null && previous !== copied && !previous.isRecycled) {
                        previous.recycle()
                    }
                    return@post
                }
                mainHandler.removeCallbacks(screenshotFallback)
                // No recycle of the previous bitmap (ADR-0051
                // amendment, 2026-12-21): it may still be composed
                // or mid-save on Dispatchers.IO — GC reclaims it.
                screenshotBitmap = copied
                screenshotResolved = true
            }
        }.start()
    }

    private fun fallbackToKeyServiceOrDockOnly() {
        val mode = composerMode ?: return
        val keyService = EssentialKeyService.instance
        when (resolveAssistScreenshotAction(hasScreenshot = false, hasKeyService = keyService != null)) {
            AssistScreenshotAction.FALLBACK_KEY_SERVICE -> {
                hide()
                // Power-button voice is tap-to-talk, never hold-to-talk (ADR-0102).
                keyService?.captureScreen(
                    delayMs = FALLBACK_CAPTURE_DELAY_MS,
                    composerMode = mode,
                    holdToTalk = false,
                    pushToTalkSource = PushToTalkSource.POWER_BUTTON,
                )
            }
            AssistScreenshotAction.SHOW_DOCK_ONLY,
            AssistScreenshotAction.SHOW_NATIVE,
            -> screenshotResolved = true
        }
    }

    override fun onHide() {
        mainHandler.removeCallbacks(screenshotFallback)
        sessionGeneration += 1L
        stopActiveRecorder()
        treeOwner.moveToPaused()
        resetCaptureState()
        clearPendingScreenshot()
        super.onHide()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(screenshotFallback)
        sessionGeneration += 1L
        stopActiveRecorder()
        resetCaptureState()
        clearPendingScreenshot()
        treeOwner.moveToDestroyed()
        super.onDestroy()
    }

    private fun clearPendingScreenshot() {
        val pending = pendingScreenshot
        pendingScreenshot = null
        if (pending != null && !pending.isRecycled) {
            pending.recycle()
        }
    }

    private fun resetCaptureState() {
        // No recycle of the previous bitmap (ADR-0051 amendment,
        // 2026-12-21): it may still be composed or mid-save on
        // Dispatchers.IO — recycling it crashed the send path. GC
        // reclaims it.
        screenshotBitmap = null
        screenshotResolved = false
        showCloseButton = false
        composerMode = null
        cancelHandler = null
    }

    private fun stopActiveRecorder() {
        val abandoned = activeRecorder
        activeRecorder = null
        if (abandoned != null) {
            Thread { runCatching { abandoned.stop() } }.start()
        }
    }

    private fun openMode(mode: String) {
        val intent = Intent(context, EssenciaActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(EssenciaActivity.EXTRA_MODE, mode)
        }
        try {
            startAssistantActivity(intent)
        } catch (e: Exception) {
            context.startActivity(intent)
        }
    }

    /** Meeting handoff (ADR-0111 fast entry, Android 14+ safe): launches
      *  the assistant activity carrying the composer's seed WAV path;
      *  the opened app seeds the service from the foreground. Falls back
      *  to a plain startActivity when the assistant launch is rejected
      *  (the same fallback as [openMode]). */
    private fun launchMeetingHandoff(seedWavPath: String?) {
        val intent = MeetingRecorderController.meetingHandoffIntent(context, seedWavPath)
        try {
            startAssistantActivity(intent)
        } catch (e: Exception) {
            context.startActivity(intent)
        }
    }

    private companion object {
        const val SCREENSHOT_WAIT_MS = 500L
        const val FALLBACK_CAPTURE_DELAY_MS = 80L
    }
}

/**
 * Required companion of an assistant app. Essencia does not offer
 * speech-to-text to other apps, so it politely declines with
 * ERROR_CLIENT instead of pretending to listen.
 */
class EssenciaAssistRecognition : RecognitionService() {
    override fun onStartListening(
        recognizerIntent: Intent?,
        listener: Callback?,
    ) {
        listener?.error(SpeechRecognizer.ERROR_CLIENT)
    }

    override fun onCancel(listener: Callback?) {}

    override fun onStopListening(listener: Callback?) {}
}
