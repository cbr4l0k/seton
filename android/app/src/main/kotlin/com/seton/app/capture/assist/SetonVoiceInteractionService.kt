package com.seton.app.capture.assist

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SetonVoiceInteractionService : VoiceInteractionService()

class SetonVoiceInteractionSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?) = SetonVoiceInteractionSession(this)
}

// Android requires a recognitionService in assistant metadata. Seton never records audio.
class SetonRecognitionService : RecognitionService() {
    override fun onStartListening(request: Intent, listener: Callback) {
        listener.error(SpeechRecognizer.ERROR_CLIENT)
    }

    override fun onStopListening(listener: Callback) = Unit
    override fun onCancel(listener: Callback) = Unit
}

class SetonVoiceInteractionSession(context: Context) : VoiceInteractionSession(context) {
    private val scope = MainScope()
    private var extraction: Job? = null
    private val capture = MutableStateFlow<AssistCaptureResult?>(null)
    val currentCapture = capture.asStateFlow()

    override fun onHandleAssist(state: AssistState) {
        if (!state.isFocused) return
        clearCapture()
        extraction = scope.launch {
            capture.value = withContext(Dispatchers.IO) {
                try {
                    AssistContextExtractor.extract(state.assistStructure, state.assistContent)
                } catch (_: RuntimeException) {
                    // A remote activity can disappear during lazy structure loading.
                    AssistContextExtractor.extract(null, state.assistContent)
                }
            }
        }
    }

    private fun clearCapture() {
        extraction?.cancel()
        capture.value = null
    }

    override fun onHide() {
        clearCapture()
        super.onHide()
    }

    override fun onDestroy() {
        clearCapture()
        scope.cancel()
        super.onDestroy()
    }
}
