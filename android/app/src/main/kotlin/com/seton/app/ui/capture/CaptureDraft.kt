package com.seton.app.ui.capture

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import com.seton.app.capture.assist.AssistCaptureResult
import com.seton.app.capture.share.SharedCapturePayload
import com.seton.app.capture.share.ShareCaptureState
import com.seton.app.core.ContextContent
import java.io.File
import java.io.IOException

/** What Quick-Capture offers to save. Nothing in it is stored until the user saves. */
internal data class CaptureDraft(
    val body: String = "",
    val items: List<CaptureItem> = emptyList(),
    /** Shared images are still being read, so saving now would lose them. */
    val readingImages: Boolean = false,
)

/** Something captured with the note. The user picks which ones to keep. */
internal sealed interface CaptureItem {
    /** Stable while the capture is open, so a choice survives late results. */
    val key: String
    val keepByDefault: Boolean

    data class Reference(
        override val key: String,
        val content: ContextContent,
        override val keepByDefault: Boolean = true,
    ) : CaptureItem

    data class Picture(
        override val key: String,
        val image: CapturedImage,
        override val keepByDefault: Boolean,
    ) : CaptureItem
}

/** Pixels that are not stored yet. The functions block. */
internal sealed interface CapturedImage {
    fun thumbnail(edge: Int): Bitmap

    /** Writes the image into [directory] under [name] and returns the new file. */
    fun writeTo(directory: File, name: String): File

    data class Screenshot(val bitmap: Bitmap) : CapturedImage {
        override fun thumbnail(edge: Int) = bitmap

        override fun writeTo(directory: File, name: String) = File(directory, "$name.png").also { file ->
            file.outputStream().use {
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) {
                    throw IOException("Screenshot could not be encoded")
                }
            }
        }
    }

    data class Shared(val original: File) : CapturedImage {
        override fun thumbnail(edge: Int): Bitmap =
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(original)) { decoder, info, _ ->
                decoder.setTargetSampleSize((minOf(info.size.width, info.size.height) / edge).coerceAtLeast(1))
            }

        override fun writeTo(directory: File, name: String): File {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(original.path, bounds)
            val extension = when (val type = bounds.outMimeType) {
                null -> "bin"
                "image/jpeg" -> "jpg"
                else -> type.substringAfter('/').filter(Char::isLetterOrDigit).ifEmpty { "bin" }
            }
            return original.copyTo(File(directory, "$name.$extension"))
        }
    }
}

/** Null when there is nothing to capture and the activity is closing. */
internal fun ShareCaptureState.toDraft(): CaptureDraft? = when (this) {
    ShareCaptureState.Unsupported -> null
    ShareCaptureState.ReadingImages -> CaptureDraft(readingImages = true)
    is ShareCaptureState.TextReady -> payload.toDraft()
    is ShareCaptureState.ImagesReady -> payload.toDraft()
}

private fun SharedCapturePayload.toDraft(): CaptureDraft {
    val references = contexts.mapIndexed { i, content -> CaptureItem.Reference("context-$i", content) }
    val pictures = images.mapIndexed { i, image ->
        CaptureItem.Picture("image-$i", CapturedImage.Shared(image.original), image.keepByDefault)
    }
    // Words read from a picture are quoted from it. They also arrive late, when
    // the user may already be typing, so they never go in the note itself.
    val pictureText = noteBody?.takeIf { images.isNotEmpty() }?.let {
        CaptureItem.Reference("image-text", ContextContent.Source(quote = it))
    }
    return CaptureDraft(
        body = noteBody.orEmpty().takeIf { images.isEmpty() }.orEmpty(),
        items = references + pictures + listOfNotNull(pictureText),
    )
}

/**
 * Keeps what the user was clearly pointing at: a selection, a page, a document,
 * or media from the app in front. The rest of the screen is offered, not kept.
 */
internal fun assistDraft(
    capture: AssistCaptureResult?,
    screenshot: Bitmap?,
    appLabel: String? = null,
): CaptureDraft {
    val items = buildList {
        if (capture != null) {
            addAll(capture.references(appLabel))
            capture.screenshotOcr?.takeIf { it.isSuccess && it.text.isNotBlank() }?.let {
                add(
                    CaptureItem.Reference(
                        "screen-text",
                        ContextContent.Source(quote = it.text.trim(), label = appLabel),
                        // Asked for by the user, rather than read because the app exposed no text.
                        keepByDefault = !capture.needsScreenshotOcrFallback,
                    )
                )
            }
        }
        if (screenshot != null) {
            add(CaptureItem.Picture("screenshot", CapturedImage.Screenshot(screenshot), keepByDefault = false))
        }
    }
    return CaptureDraft(items = items)
}

private fun AssistCaptureResult.references(appLabel: String?): List<CaptureItem.Reference> {
    val quote = selectedSubstring?.trim()?.ifEmpty { null }
    val media = mediaContext
    val url = (media?.timestampedUrl ?: webUri)?.takeIf { Uri.parse(it).scheme?.lowercase() in WEB_SCHEMES }
    val document = intentData?.let(Uri::parse)?.takeIf { it.scheme == "content" || it.scheme == "file" }

    val page = when {
        url != null -> ContextContent.Url(
            url = url,
            displayLabel = media?.takeIf { it.timestampedUrl != null }?.displayLabel,
            quote = quote,
        )
        document != null -> ContextContent.Source(
            quote = quote,
            label = document.lastPathSegment?.substringAfterLast('/') ?: appLabel,
            uri = document.toString(),
        )
        quote != null -> ContextContent.Source(quote = quote, label = appLabel)
        else -> null
    }
    // A timestamped URL already says what was playing, and where.
    val playing = media?.takeIf { it.timestampedUrl == null }?.session?.let {
        CaptureItem.Reference(
            "media",
            ContextContent.Source(
                label = it.title ?: media.displayLabel,
                uri = it.mediaUri,
                mediaArtist = it.artist,
                mediaPositionMs = it.adjustedPositionMs,
            ),
            // Music behind the app the user is looking at is usually unrelated.
            keepByDefault = it.packageName == packageName,
        )
    }
    return listOfNotNull(page?.let { CaptureItem.Reference("page", it) }, playing)
}

private val WEB_SCHEMES = setOf("http", "https")
