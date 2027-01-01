package com.seton.app.capture.share

import com.seton.app.core.ContextContent

/** Classification of an incoming `ACTION_SEND` or `ACTION_PROCESS_TEXT` payload. */
enum class ShareCaptureKind {
    /** Quoted passage paired with a web URL (including Brave/Chrome `#:~:text=` deep links). */
    WEB_QUOTE,

    /** Quoted passage from a non-URL source such as ReadEra (`More -> Share`) or `ACTION_PROCESS_TEXT`. */
    SOURCE_QUOTE,

    /** Shared web URL with an optional title/display label (e.g. YouTube, Brave page share). */
    URL,

    /** General plain-text snippet without a URL or book-quote source. */
    PLAIN_TEXT,
    IMAGE,
}

/**
 * Typed representation of a parsed `ACTION_SEND` or `ACTION_PROCESS_TEXT` intent.
 *
 * Designed to map directly onto [ContextContent] and prefilled note content for
 * the Quick-Capture UI (#73) while keeping raw metadata available for callers.
 */
data class SharedCapturePayload(
    val kind: ShareCaptureKind,
    val contexts: List<ContextContent>,
    val noteBody: String? = null,
    val quote: String? = null,
    val url: String? = null,
    val displayLabel: String? = null,
    val referrerPackage: String? = null,
    val rawText: String,
    val rawSubject: String? = null,
    val images: List<SharedImage> = emptyList(),
) {
    val primaryContext: ContextContent?
        get() = contexts.firstOrNull()
}

/** State exposed by [ShareCaptureActivity] for Quick-Capture UI (#73). */
sealed interface ShareCaptureState {
    /**
     * [images] is empty until every shared image has been copied and decoded.
     * After that only their text is missing.
     */
    data class ReadingImages(val images: List<SharedImage> = emptyList()) : ShareCaptureState
    data class ImagesReady(val payload: SharedCapturePayload) : ShareCaptureState
    data class TextReady(val payload: SharedCapturePayload) : ShareCaptureState
    data object Unsupported : ShareCaptureState
}
