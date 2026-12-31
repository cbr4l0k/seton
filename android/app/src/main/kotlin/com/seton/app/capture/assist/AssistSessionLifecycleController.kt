package com.seton.app.capture.assist

import android.graphics.Bitmap
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Main-thread owner of one show. UI and OCR callbacks must retain the ID from registration. */
internal class AssistSessionLifecycleController(private val hide: () -> Unit) {
    private var nextId = 0L
    private var active: Invocation? = null
    val invocationId get() = active?.id

    private val capture = MutableStateFlow<AssistCaptureResult?>(null)
    val currentCapture = capture.asStateFlow()
    private val screenshot = MutableStateFlow<Bitmap?>(null)
    val currentScreenshot = screenshot.asStateFlow()

    private inner class Invocation(val id: Long) {
        var receivedAssist = false
        var receivedScreenshot = false
        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.Main.immediate +
                CoroutineExceptionHandler { _, _ -> dismiss(id) },
        )
    }

    fun show(): Long {
        clear()
        val invocation = Invocation(++nextId)
        active = invocation
        return invocation.id
    }

    fun handleAssist(id: Long, extract: suspend () -> AssistCaptureResult) {
        val invocation = active?.takeIf { it.id == id && !it.receivedAssist } ?: return
        invocation.receivedAssist = true
        launch(id) {
            val result = extract()
            if (invocationId == id) capture.value = result
        }
    }

    fun handleScreenshot(id: Long, bitmap: Bitmap?) {
        val invocation = active?.takeIf { it.id == id && !it.receivedScreenshot } ?: return
        invocation.receivedScreenshot = true
        screenshot.value = bitmap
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
        previous?.scope?.cancel()
        capture.value = null
        // A cancelled native OCR call may still be reading the pixels. Drop ownership
        // instead of recycling the bitmap underneath it.
        screenshot.value = null
    }
}
