package com.seton.app.capture.share

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Lightweight translucent host activity for `ACTION_SEND` share intents (`text/plain` now,
 * extensible to image OCR shares in #84).
 *
 * Parses the incoming intent via [ShareTextParser], exposes [captureState] / [capturedPayload]
 * for the Quick-Capture UI (#73), and exits cleanly without leaving Seton in the recents stack
 * on cancel, back navigation, or empty/malformed intents.
 */
class ShareCaptureActivity : ComponentActivity() {
    private val _captureState = MutableStateFlow<ShareCaptureState>(ShareCaptureState.Unsupported)

    /** Observable state for Quick-Capture UI (#73) and future share handlers (#84). */
    val captureState: StateFlow<ShareCaptureState> = _captureState.asStateFlow()

    /** Convenience accessor for the parsed text payload when [captureState] is [ShareCaptureState.TextReady]. */
    val capturedPayload: SharedCapturePayload?
        get() = (_captureState.value as? ShareCaptureState.TextReady)?.payload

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

    private fun handleIncomingIntent(incoming: Intent?) {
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
