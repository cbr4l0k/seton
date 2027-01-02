package com.seton.app.ui.sync

import android.util.Log
import android.util.Size
import androidx.camera.compose.CameraXViewfinder
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceRequest
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation

/**
 * What the back camera sees, and the text of any QR code in it. Frames are read in memory
 * and dropped. Needs the camera permission. [onUnavailable] is for a camera that won't open.
 */
@Composable
internal fun Viewfinder(onCode: (String) -> Unit, onUnavailable: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val currentOnCode by rememberUpdatedState(onCode)
    val currentOnUnavailable by rememberUpdatedState(onUnavailable)
    var surface by remember { mutableStateOf<SurfaceRequest?>(null) }
    val worker = remember { Executors.newSingleThreadExecutor() }
    DisposableEffect(Unit) { onDispose { worker.shutdown() } }

    LaunchedEffect(owner) {
        val main = context.mainExecutor
        val preview = Preview.Builder().build().apply { setSurfaceProvider { surface = it } }
        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(SCAN_RESOLUTION)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
        val decoder = QrDecoder()
        analysis.setAnalyzer(worker) { frame ->
            frame.use { it.readCode(decoder) }?.let { code -> main.execute { currentOnCode(code) } }
        }
        var provider: ProcessCameraProvider? = null
        try {
            provider = ProcessCameraProvider.awaitInstance(context)
            provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            awaitCancellation()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // CameraX wraps whatever the phone's camera service throws.
            Log.w("Viewfinder", "could not open the camera", e)
            currentOnUnavailable()
        } finally {
            analysis.clearAnalyzer()
            provider?.unbind(preview, analysis)
        }
    }

    surface?.let { CameraXViewfinder(it, modifier.fillMaxSize()) }
}

/** A pairing code is a dense QR code, too small to read at CameraX's default of 640 × 480. */
private val SCAN_RESOLUTION = ResolutionSelector.Builder()
    .setResolutionStrategy(
        ResolutionStrategy(Size(1280, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER),
    )
    .build()

private fun ImageProxy.readCode(decoder: QrDecoder): String? {
    // The first plane of YUV_420_888, the analyzer's default, is brightness.
    val plane = planes[0]
    val luminance = ByteArray(plane.buffer.remaining()).also(plane.buffer::get)
    return decoder.decode(luminance, plane.rowStride, width, height)
}
