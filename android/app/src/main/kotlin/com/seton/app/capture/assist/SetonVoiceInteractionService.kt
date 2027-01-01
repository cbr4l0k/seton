package com.seton.app.capture.assist

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.core.view.WindowCompat
import com.seton.app.capture.media.MediaContextExtractor
import com.seton.app.capture.media.MediaUrlCorrelator
import com.seton.app.capture.ocr.OnDeviceOcrEngine
import com.seton.app.capture.ocr.TesseractOcrEngine
import com.seton.app.ui.SetonTheme
import com.seton.app.ui.capture.CaptureWindowOwner
import com.seton.app.ui.capture.QuickCaptureSheet
import com.seton.app.ui.capture.assistDraft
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

    internal val lifecycle = AssistSessionLifecycleController(ocr) { finish() }
    val currentCapture = lifecycle.currentCapture

    val currentScreenshot = lifecycle.currentScreenshot

    fun requestScreenshotOcr(invocationId: Long) =
        lifecycle.recognizeScreenshot(invocationId, manual = true)

    private var windowOwner: CaptureWindowOwner? = null

    override fun onCreateContentView(): View {
        val owner = CaptureWindowOwner().also { windowOwner = it }
        window.window?.apply {
            owner.attachTo(decorView)
            // The sheet draws behind the system bars and follows the keyboard itself.
            WindowCompat.setDecorFitsSystemWindows(this, false)
            @Suppress("DEPRECATION")
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        return ComposeView(context).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnLifecycleDestroyed(owner))
            setContent {
                val id by lifecycle.currentInvocation.collectAsState()
                // One window serves every show, so each one starts from a fresh sheet.
                id?.let { key(it) { SetonTheme { Sheet(it) } } }
            }
        }
    }

    @Composable
    private fun Sheet(id: Long) {
        val capture by currentCapture.collectAsState()
        val screenshot by currentScreenshot.collectAsState()
        val packageName = capture?.packageName
        val appLabel by produceState<String?>(null, packageName) {
            value = withContext(Dispatchers.IO) { packageName?.let(::labelOf) }
        }
        var askedToRead by remember { mutableStateOf(false) }
        val canRead = !askedToRead && screenshot != null && capture?.needsScreenshotOcrFallback == false
        QuickCaptureSheet(
            remember(capture, screenshot, appLabel, askedToRead) {
                assistDraft(capture, screenshot, appLabel, askedToRead)
            },
            onSaved = { onSaved(id) },
            onDismiss = { onCancel(id) },
            onReadScreen = if (canRead) {
                {
                    askedToRead = true
                    requestScreenshotOcr(id)
                }
            } else null,
        )
    }

    /** Falls back to known app names when Android 11+ package visibility hides the app. */
    private fun labelOf(packageName: String): String? = try {
        context.packageManager.run { getApplicationLabel(getApplicationInfo(packageName, 0)).toString() }
    } catch (_: PackageManager.NameNotFoundException) {
        KNOWN_APP_LABELS[packageName]
    }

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
        windowOwner?.destroy()
        super.onDestroy()
    }

    private companion object {
        val KNOWN_APP_LABELS = mapOf(
            "org.readera" to "ReadEra",
            "com.gitlab.mudlej.MjPdfReader" to "MJ PDF",
            "org.telegram.messenger" to "Telegram",
            "com.brave.browser" to "Brave",
            "com.whatsapp" to "WhatsApp",
        )
    }
}
