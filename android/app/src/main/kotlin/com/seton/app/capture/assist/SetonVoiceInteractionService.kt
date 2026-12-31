package com.seton.app.capture.assist

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.view.MotionEvent
import android.view.WindowManager
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import com.seton.app.capture.media.MediaContextExtractor
import com.seton.app.capture.media.MediaUrlCorrelator
import com.seton.app.capture.ocr.OnDeviceOcrEngine
import com.seton.app.capture.ocr.TesseractOcrEngine
import kotlinx.coroutines.Dispatchers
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

open class SetonVoiceInteractionSession internal constructor(
    context: Context,
    private val ocr: OnDeviceOcrEngine,
) : VoiceInteractionSession(context) {
    constructor(context: Context) : this(context, TesseractOcrEngine(context.applicationContext))

    internal val lifecycle = AssistSessionLifecycleController(ocr) { hide() }
    val currentCapture = lifecycle.currentCapture

    val currentScreenshot = lifecycle.currentScreenshot

    fun requestScreenshotOcr(invocationId: Long) =
        lifecycle.recognizeScreenshot(invocationId, manual = true)

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        val id = lifecycle.show()
        lifecycle.launch(id) { installDismissHandlers(id) }
    }

    private fun installDismissHandlers(id: Long) {
        window.window?.apply {
            addFlags(WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH)
            // Content handles its own touches first. Unconsumed taps hit the backdrop.
            decorView.setOnClickListener { lifecycle.dismiss(id) }
            decorView.setOnTouchListener { view, event ->
                event.actionMasked == MotionEvent.ACTION_OUTSIDE && view.performClick()
            }
        }
    }

    override fun onHandleAssist(state: AssistState) {
        val id = lifecycle.invocationId ?: return
        if (!state.isFocused) return
        lifecycle.handleAssist(id) {
            withContext(Dispatchers.IO) {
                val capture = try {
                    AssistContextExtractor.extract(state.assistStructure, state.assistContent)
                } catch (_: RuntimeException) {
                    // A remote activity can disappear during lazy structure loading.
                    AssistContextExtractor.extract(null, state.assistContent)
                }
                val sessions = try {
                    MediaContextExtractor.extract(context, capture.packageName)
                } catch (_: SecurityException) {
                    // Access can be revoked while reading controller metadata.
                    emptyList()
                }
                capture.copy(
                    mediaContext = MediaUrlCorrelator.correlate(capture.webUri, capture.packageName, sessions),
                )
            }
        }
    }

    override fun onHandleScreenshot(screenshot: Bitmap?) {
        lifecycle.handleScreenshot(lifecycle.invocationId ?: return, screenshot)
    }

    // Quick-Capture retains its show ID until save completes or the user cancels.
    fun onSaved(invocationId: Long) = lifecycle.dismiss(invocationId)
    fun onCancel(invocationId: Long) = lifecycle.dismiss(invocationId)

    private fun dismiss() {
        lifecycle.invocationId?.let(lifecycle::dismiss)
    }

    override fun onBackPressed() = dismiss()
    override fun onCloseSystemDialogs() = dismiss()
    override fun onLockscreenShown() = dismiss()
    override fun onTaskFinished(intent: Intent?, taskId: Int) = dismiss()

    override fun onHide() {
        lifecycle.clear()
        super.onHide()
    }

    override fun onDestroy() {
        lifecycle.clear()
        ocr.close()
        super.onDestroy()
    }
}
