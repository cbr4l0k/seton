package com.seton.app.ui.editor

import android.content.Context
import android.graphics.ImageDecoder
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Copies [source] to the one directory seton-core accepts images from (`AppPaths::from_root`). */
internal suspend fun Context.importImage(source: Uri): String = withContext(Dispatchers.IO) {
    val directory = File(filesDir, "capture-contexts/images").apply { mkdirs() }
    val extension = MimeTypeMap.getSingleton()
        .getExtensionFromMimeType(contentResolver.getType(source)) ?: "bin"
    val image = File(directory, "${UUID.randomUUID()}.$extension")
    try {
        val input = contentResolver.openInputStream(source) ?: throw IOException("no data: $source")
        input.use { from -> image.outputStream().use(from::copyTo) }
    } catch (e: Exception) {
        image.delete()
        // The picker's permission to read the image can run out.
        throw if (e is SecurityException) IOException(e) else e
    }
    image.path
}

internal sealed interface LoadedImage {
    data object Loading : LoadedImage
    data object Unavailable : LoadedImage
    data class Ready(val bitmap: ImageBitmap) : LoadedImage
}

/** Decodes the image at [path], scaled down until neither side is over [maxEdge] pixels. */
@Composable
internal fun rememberManagedImage(path: String, maxEdge: Int): State<LoadedImage> =
    produceState<LoadedImage>(LoadedImage.Loading, path, maxEdge) {
        value = withContext(Dispatchers.IO) {
            try {
                val source = ImageDecoder.createSource(File(path))
                val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    val edge = maxOf(info.size.width, info.size.height)
                    decoder.setTargetSampleSize((edge + maxEdge - 1) / maxEdge)
                }
                LoadedImage.Ready(bitmap.asImageBitmap())
            } catch (_: IOException) {
                LoadedImage.Unavailable
            }
        }
    }
