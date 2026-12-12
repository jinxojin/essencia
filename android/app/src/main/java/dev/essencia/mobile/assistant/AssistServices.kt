package dev.essencia.mobile.assistant

import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import dev.essencia.mobile.MainActivity
import dev.essencia.mobile.capture.PushToTalk
import dev.essencia.mobile.capture.PushToTalkSource
import dev.essencia.mobile.essentialkey.CaptureAccessibles
import dev.essencia.mobile.essentialkey.EssentialKeyService

/**
 * Default-assistant entry (ADR-0012): when Essencia is chosen as the
 * phone's digital assistant app, the system binds [EssenciaAssistService]
 * and shows a session on the assistant gesture (hold power / home).
 * The session honors the configured assist action (screenshot+text /
 * screenshot+voice / open app, ADR-0038) and opens the app
 * accordingly, then hides.
 */
class EssenciaAssistService : VoiceInteractionService()

class EssenciaAssistSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession =
        EssenciaAssistSession(this)
}

class EssenciaAssistSession(
    service: VoiceInteractionSessionService,
) : VoiceInteractionSession(service) {

    /**
     * True only while the session is being hidden by [onShow]
     * itself (the screenshot must not include the assistant UI).
     * A later, system-initiated hide is treated as the power-key
     * lift for hold-to-talk (ADR-0065) — see [onHide].
     */
    private var hidingByUs = false

    override fun onHide() {
        super.onHide()
        if (!hidingByUs) {
            PushToTalk.release(PushToTalkSource.POWER_BUTTON)
        }
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        hidingByUs = false
        val mode = CaptureAccessibles.assistAction(context)
        // Screenshot combos (ADR-0038): hide the assistant UI first so
        // the screenshot captures the underlying screen, then the
        // service re-opens the app for text/voice input on the capture.
        val screenshotMode = when (mode) {
            CaptureAccessibles.ASSIST_SCREENSHOT_TEXT ->
                dev.essencia.mobile.capture.CaptureComposerActivity.MODE_TEXT
            CaptureAccessibles.ASSIST_SCREENSHOT_VOICE ->
                dev.essencia.mobile.capture.CaptureComposerActivity.MODE_VOICE
            else -> null
        }
        if (screenshotMode != null) {
            val keyService = EssentialKeyService.instance
            hidingByUs = true
            hide()
            if (keyService != null) {
                // Power-button hold-to-talk (ADR-0065): the user is
                // still holding power through this entry; lifting
                // it submits the voice capture. Text entries never
                // arm (captureScreen also re-checks the setting).
                keyService.captureScreen(
                    400,
                    screenshotMode,
                    holdToTalk = screenshotMode ==
                        dev.essencia.mobile.capture.CaptureComposerActivity
                            .MODE_VOICE,
                    pushToTalkSource = PushToTalkSource.POWER_BUTTON,
                )
                return
            }
            // No accessibility service: fall through to opening the app.
            openMode(MainActivity.MODE_NOTE)
            return
        }
        openMode(MainActivity.MODE_NOTE)
        hidingByUs = true
        hide()
    }

    private fun openMode(mode: String) {
        val intent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(MainActivity.EXTRA_MODE, mode)
        }
        try {
            startAssistantActivity(intent)
        } catch (e: Exception) {
            context.startActivity(intent)
        }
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
