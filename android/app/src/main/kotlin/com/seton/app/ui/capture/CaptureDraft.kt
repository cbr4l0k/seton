package com.seton.app.ui.capture

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import com.seton.app.capture.assist.AssistCaptureResult
import com.seton.app.capture.share.SharedCapturePayload
import com.seton.app.capture.share.ShareCaptureState
import com.seton.app.capture.share.SharedImage
import com.seton.app.core.ContextContent
import java.io.File
import java.io.IOException

/** What Quick-Capture offers to save. Nothing in it is stored until the user saves. */
internal data class CaptureDraft(
    val body: String = "",
    val items: List<CaptureItem> = emptyList(),
    /** Shared images are still being copied in, so saving now would lose them. */
    val importingImages: Boolean = false,
    /** The user asked for the text on the screenshot, and there was none. */
    val foundNoText: Boolean = false,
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
        /** The picture the quote was recognized in, so it may contain mistakes. */
        val readFrom: PictureKind? = null,
        /** What is playing, when the label of [content] runs it all together. */
        val playing: Playing? = null,
    ) : CaptureItem

    /** Text still being recognized. The [Reference] that replaces it has the same [key]. */
    data class Reading(
        override val key: String,
        val from: PictureKind,
        override val keepByDefault: Boolean,
    ) : CaptureItem

    data class Picture(
        override val key: String,
        val image: CapturedImage,
        override val keepByDefault: Boolean,
    ) : CaptureItem
}

internal data class Playing(val title: String, val artist: String?)

internal enum class PictureKind { Screenshot, Shared }

internal val ContextContent.quote: String?
    get() = when (this) {
        is ContextContent.Url -> quote
        is ContextContent.Source -> quote
        is ContextContent.Tag, is ContextContent.Image -> null
    }

/**
 * This item with the user's version of its quote. Null if they cleared the quote
 * and there was nothing else to it.
 */
internal fun CaptureItem.withQuote(edited: String?): CaptureItem? {
    if (edited == null || this !is CaptureItem.Reference) return this
    val quote = edited.trim().ifEmpty { null }
    return when (content) {
        is ContextContent.Url -> copy(content = content.copy(quote = quote))
        // A book title or an app's name says nothing once the quote is gone.
        is ContextContent.Source ->
            if (quote == null && content.uri == null) null else copy(content = content.copy(quote = quote))
        is ContextContent.Tag, is ContextContent.Image -> this
    }
}

/** Pixels that are not stored yet. The functions block. */
internal sealed interface CapturedImage {
    val kind: PictureKind

    fun thumbnail(edge: Int): Bitmap

    /** Writes the image into [directory] under [name] and returns the new file. */
    fun writeTo(directory: File, name: String): File

    data class Screenshot(val bitmap: Bitmap) : CapturedImage {
        override val kind get() = PictureKind.Screenshot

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
        override val kind get() = PictureKind.Shared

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
    is ShareCaptureState.ReadingImages -> CaptureDraft(
        items = images.toPictures() + CaptureItem.Reading(PICTURE_TEXT, PictureKind.Shared, keepByDefault = true),
        importingImages = images.isEmpty(),
    )
    is ShareCaptureState.TextReady -> payload.toDraft()
    is ShareCaptureState.ImagesReady -> payload.toDraft()
}

private fun SharedCapturePayload.toDraft(): CaptureDraft {
    if (images.isEmpty()) {
        return CaptureDraft(
            body = noteBody.orEmpty(),
            items = contexts.mapIndexed { i, content -> CaptureItem.Reference("context-$i", content) },
        )
    }
    // Words read from a picture are quoted from it. They also arrive late, when
    // the user may already be typing, so they never go in the note itself.
    val text = (quote ?: noteBody)?.let {
        CaptureItem.Reference(PICTURE_TEXT, ContextContent.Source(quote = it), readFrom = PictureKind.Shared)
    }
    return CaptureDraft(items = images.toPictures() + listOfNotNull(text))
}

private fun List<SharedImage>.toPictures() = mapIndexed { i, image ->
    CaptureItem.Picture("image-$i", CapturedImage.Shared(image.original), image.keepByDefault)
}

/**
 * Keeps what the user was clearly pointing at: a selection, a page, a document,
 * or media from the app in front. The rest of the screen is offered, not kept.
 *
 * [askedToRead] is set once the user has asked for the text on the screenshot.
 */
internal fun assistDraft(
    capture: AssistCaptureResult?,
    screenshot: Bitmap?,
    appLabel: String? = null,
    askedToRead: Boolean = false,
): CaptureDraft {
    val items = buildList {
        if (capture != null) {
            addAll(capture.references(appLabel))
            // Asked for by the user, rather than read because the app exposed no text.
            val keepText = !capture.needsScreenshotOcrFallback
            val ocr = capture.screenshotOcr
            if (ocr == null) {
                if (screenshot != null && (askedToRead || capture.needsScreenshotOcrFallback)) {
                    add(CaptureItem.Reading(SCREEN_TEXT, PictureKind.Screenshot, keepText))
                }
            } else if (ocr.isSuccess && ocr.text.isNotBlank()) {
                add(
                    CaptureItem.Reference(
                        SCREEN_TEXT,
                        ContextContent.Source(quote = ocr.text.trim(), label = appLabel),
                        keepByDefault = keepText,
                        readFrom = PictureKind.Screenshot,
                    )
                )
            }
        }
        if (screenshot != null) {
            add(CaptureItem.Picture("screenshot", CapturedImage.Screenshot(screenshot), keepByDefault = false))
        }
    }
    val foundNothing = askedToRead && capture?.screenshotOcr != null && items.none { it.key == SCREEN_TEXT }
    return CaptureDraft(items = items, foundNoText = foundNothing)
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
        document != null -> {
            val segment = document.lastPathSegment?.substringAfterLast('/')?.trim()
            val readable = segment?.takeUnless { it.isEmpty() || it.all(Char::isDigit) }
            ContextContent.Source(
                quote = quote,
                label = readable ?: appLabel,
                uri = document.toString(),
            )
        }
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
    val video = media?.takeIf { it.timestampedUrl != null }?.session?.let { session ->
        session.title?.let { Playing(it, session.artist) }
    }
    return listOfNotNull(page?.let { CaptureItem.Reference("page", it, playing = video) }, playing)
}

private const val PICTURE_TEXT = "image-text"
private const val SCREEN_TEXT = "screen-text"
private val WEB_SCHEMES = setOf("http", "https")
