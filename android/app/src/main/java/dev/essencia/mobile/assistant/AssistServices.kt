package dev.essencia.mobile.assistant

import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import dev.essencia.mobile.MainActivity
import dev.essencia.mobile.essentialkey.CaptureAccessibles
import dev.essencia.mobile.essentialkey.EssentialKeyService

/**
 * Default-assistant entry (ADR-0012): when Essencia is chosen as the
 * phone's digital assistant app, the system binds [EssenciaAssistService]
 * and shows a session on the assistant gesture (hold power / home).
 * The session honors the configured assist action (voice/note/
 * screenshot) and opens the app at that mode, then hides.
 */
class EssenciaAssistService : VoiceInteractionService()

class EssenciaAssistSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession =
        EssenciaAssistSession(this)
}

class EssenciaAssistSession(
    service: VoiceInteractionSessionService,
) : VoiceInteractionSession(service) {

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        val mode = CaptureAccessibles.assistAction(context)
        if (mode == CaptureAccessibles.ASSIST_SCREENSHOT) {
            val keyService = EssentialKeyService.instance
            hide()
            if (keyService != null) {
                keyService.captureScreen(400)
                return
            }
            // No accessibility service: fall through to the note sheet.
            openMode(MainActivity.MODE_NOTE)
            return
        }
        openMode(mode)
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
