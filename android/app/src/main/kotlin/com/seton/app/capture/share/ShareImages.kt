package com.seton.app.capture.share

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.core.content.IntentCompat
import com.seton.app.capture.ocr.OnDeviceOcrEngine
import com.seton.app.core.ContextContent
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible

/** Import selected originals before dismissing the activity. Cache paths are never managed paths. */
data class SharedImage(val original: File, val text: String?, val keepByDefault: Boolean)

private const val MAX_IMAGES = 8
private const val MAX_BYTES = 32 * 1024 * 1024
private const val MAX_EDGE = 2048

internal fun Intent.imageUris(): List<Uri> {
    if (type?.startsWith("image/", ignoreCase = true) != true) return emptyList()
    val streams = when (action) {
        Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(this, Intent.EXTRA_STREAM, Uri::class.java))
        Intent.ACTION_SEND_MULTIPLE ->
            IntentCompat.getParcelableArrayListExtra(this, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
        else -> return emptyList()
    }
    val uris = if (streams.isEmpty()) {
        clipData?.let { clip ->
            if (clip.itemCount > MAX_IMAGES) return emptyList()
            List(clip.itemCount) { clip.getItemAt(it).uri }
        }.orEmpty()
    } else {
        streams
    }
    if (uris.size !in 1..MAX_IMAGES || uris.any { it !is Uri || it.scheme != "content" || it.authority.isNullOrBlank() }) {
        return emptyList()
    }
    return uris.filterIsInstance<Uri>().distinct()
}

internal suspend fun readImages(
    context: Context,
    uris: List<Uri>,
    referrer: String?,
    engine: OnDeviceOcrEngine,
    temporaryFiles: MutableList<File>,
    /** Called with the images, still without text, before the slow recognition starts. */
    onImported: suspend (List<SharedImage>) -> Unit = {},
): SharedCapturePayload {
    val quoteCard = referrer == "com.gitlab.mudlej.MjPdfReader"
    val files = uris.map { uri ->
        currentCoroutineContext().ensureActive()
        val file = File.createTempFile("shared-", ".img", context.cacheDir)
        temporaryFiles.add(file)
        val jobContext = currentCoroutineContext()
        runInterruptible {
            requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var total = 0
                    while (true) {
                        jobContext.ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        require(total <= MAX_BYTES)
                        output.write(buffer, 0, count)
                    }
                }
            }
        }
        // A broken image must fail here, before the user can save anything.
        decode(file).recycle()
        file
    }
    onImported(files.map { SharedImage(it, text = null, keepByDefault = !quoteCard) })
    val images = files.map { file ->
        val bitmap = decode(file)
        val text = try {
            currentCoroutineContext().ensureActive()
            engine.recognize(bitmap).takeIf { it.isSuccess }?.text?.trim()?.ifEmpty { null }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            bitmap.recycle()
        }
        SharedImage(file, text, keepByDefault = !quoteCard || text == null)
    }
    val text = images.mapNotNull { it.text }.joinToString("\n\n")
    val quote = text.takeIf { quoteCard && it.isNotEmpty() }
    return SharedCapturePayload(
        kind = ShareCaptureKind.IMAGE,
        contexts = listOfNotNull(quote?.let { ContextContent.Source(quote = it) }),
        quote = quote,
        noteBody = text.takeIf { !quoteCard && it.isNotEmpty() },
        rawText = text,
        referrerPackage = referrer,
        images = images,
    )
}

private fun decode(file: File): Bitmap =
    ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val edge = maxOf(info.size.width, info.size.height)
        require(edge in 1..65535)
        decoder.setTargetSampleSize((edge + MAX_EDGE - 1) / MAX_EDGE)
    }
