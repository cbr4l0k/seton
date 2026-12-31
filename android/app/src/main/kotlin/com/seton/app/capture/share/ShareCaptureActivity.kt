package com.seton.app.capture.share

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.lifecycleScope
import com.seton.app.capture.ocr.OnDeviceOcrEngine
import com.seton.app.capture.ocr.TesseractOcrEngine
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Holds image shares in private cache only while Quick-Capture is open. */
class ShareCaptureActivity : ComponentActivity() {
    private val _captureState = MutableStateFlow<ShareCaptureState>(ShareCaptureState.Unsupported)

    /** Observable state for Quick-Capture UI (#73). */
    val captureState: StateFlow<ShareCaptureState> = _captureState.asStateFlow()

    internal var engineFactory: () -> OnDeviceOcrEngine = { TesseractOcrEngine(applicationContext) }
    private var imageJob: Job? = null

    val capturedPayload: SharedCapturePayload?
        get() = when (val state = captureState.value) {
            is ShareCaptureState.TextReady -> state.payload
            is ShareCaptureState.ImagesReady -> state.payload
            else -> null
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    cancelAndFinish()
                }
            },
        )
        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    /** Dismisses the share capture host cleanly without leaving a lingering task in recents. */
    fun cancelAndFinish() {
        setResult(RESULT_CANCELED)
        finishAndRemoveTask()
    }

    override fun finish() {
        discardImages()
        super.finish()
    }

    override fun finishAndRemoveTask() {
        discardImages()
        super.finishAndRemoveTask()
    }

    override fun onDestroy() {
        discardImages()
        super.onDestroy()
    }

    private fun discardImages() {
        imageJob?.cancel()
        imageJob = null
        _captureState.value = ShareCaptureState.Unsupported
    }

    private fun handleIncomingIntent(incoming: Intent?) {
        // Never return EXTRA_PROCESS_TEXT or modify source text in calling apps.
        setResult(RESULT_CANCELED)
        discardImages()
        val uris = runCatching { incoming?.imageUris().orEmpty() }.getOrDefault(emptyList())
        if (uris.isNotEmpty()) {
            val source = ShareTextParser.extractReferrerPackage(referrer) ?: callingPackage
            _captureState.value = ShareCaptureState.ReadingImages
            imageJob = lifecycleScope.launch(Dispatchers.IO) {
                val files = mutableListOf<File>()
                try {
                    val payload = try {
                        engineFactory().use { readImages(applicationContext, uris, source, it, files) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    } catch (_: OutOfMemoryError) {
                        null
                    }
                    withContext(Dispatchers.Main.immediate) {
                        if (payload == null) cancelAndFinish()
                        else _captureState.value = ShareCaptureState.ImagesReady(payload)
                    }
                    // Keep ownership across delivery, including cancellation during the main-thread handoff.
                    awaitCancellation()
                } finally {
                    files.forEach { it.delete() }
                }
            }
            return
        }
        val payload = ShareTextParser.parse(
            intent = incoming,
            referrer = referrer,
            callingPackage = callingPackage,
        )
        if (payload == null) {
            _captureState.value = ShareCaptureState.Unsupported
            cancelAndFinish()
            return
        }
        _captureState.value = ShareCaptureState.TextReady(payload)
    }
}
