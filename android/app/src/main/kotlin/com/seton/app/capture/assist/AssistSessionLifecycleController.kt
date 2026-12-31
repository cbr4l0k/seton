package com.seton.app.capture.assist

import android.graphics.Bitmap
import com.seton.app.capture.ocr.OnDeviceOcrEngine
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Main-thread owner of one show. UI and OCR callbacks must retain the ID from registration. */
internal class AssistSessionLifecycleController(
    private val ocr: OnDeviceOcrEngine,
    private val hide: () -> Unit,
) {
    private var nextId = 0L
    private var active: Invocation? = null
    val invocationId get() = active?.id

    private val invocation = MutableStateFlow<Long?>(null)

    /** [invocationId] for the UI. Null while the session is hidden. */
    val currentInvocation = invocation.asStateFlow()

    private val capture = MutableStateFlow<AssistCaptureResult?>(null)
    val currentCapture = capture.asStateFlow()
    private val screenshot = MutableStateFlow<Bitmap?>(null)
    val currentScreenshot = screenshot.asStateFlow()

    private inner class Invocation(val id: Long) {
        var receivedAssist = false
        var requestedOcr = false
        var startedOcr = false
        var receivedScreenshot = false
        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.Main.immediate +
                CoroutineExceptionHandler { _, _ -> dismiss(id) },
        )
    }

    fun show(): Long {
        clear()
        val next = Invocation(++nextId)
        active = next
        invocation.value = next.id
        return next.id
    }

    fun handleAssist(id: Long, extract: suspend () -> AssistCaptureResult) {
        val invocation = active?.takeIf { it.id == id && !it.receivedAssist } ?: return
        invocation.receivedAssist = true
        launch(id) {
            val result = extract()
            if (invocationId != id) return@launch
            capture.value = result
            recognizeScreenshot(id)
        }
    }

    fun handleScreenshot(id: Long, bitmap: Bitmap?) {
        val invocation = active?.takeIf { it.id == id && !it.receivedScreenshot } ?: return
        invocation.receivedScreenshot = true
        screenshot.value = bitmap
        recognizeScreenshot(id)
    }

    fun recognizeScreenshot(id: Long, manual: Boolean = false) {
        val invocation = active?.takeIf { it.id == id && !it.startedOcr } ?: return
        if (manual) invocation.requestedOcr = true
        val result = capture.value ?: return
        val bitmap = screenshot.value ?: return
        if (!invocation.requestedOcr && !result.needsScreenshotOcrFallback) return
        invocation.startedOcr = true
        launch(id) {
            // The engine dispatches tessdata I/O and pixel processing to worker threads.
            val recognized = ocr.recognize(bitmap, cropSystemBars = true)
            if (invocationId == id) capture.value = result.copy(screenshotOcr = recognized)
        }
    }

    fun launch(id: Long, work: suspend CoroutineScope.() -> Unit) =
        active?.takeIf { it.id == id }?.scope?.launch(block = work)

    fun dismiss(id: Long) {
        if (invocationId != id) return
        clear()
        hide()
    }

    fun clear() {
        val previous = active
        active = null
        invocation.value = null
        previous?.scope?.cancel()
        capture.value = null
        // A cancelled native OCR call may still be reading the pixels. Drop ownership
        // instead of recycling the bitmap underneath it.
        screenshot.value = null
    }
}
