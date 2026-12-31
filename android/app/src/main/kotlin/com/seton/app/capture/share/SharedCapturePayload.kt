package com.seton.app.capture.share

import com.seton.app.core.ContextContent

/** Classification of an incoming `ACTION_SEND` (`text/plain`) payload. */
enum class ShareCaptureKind {
    /** Quoted passage paired with a web URL (including Brave/Chrome `#:~:text=` deep links). */
    WEB_QUOTE,

    /** Quoted passage from a non-URL source such as ReadEra (`More -> Share`). */
    SOURCE_QUOTE,

    /** Shared web URL with an optional title/display label (e.g. YouTube, Brave page share). */
    URL,

    /** General plain-text snippet without a URL or book-quote source. */
    PLAIN_TEXT,
}

/**
 * Typed representation of a parsed `ACTION_SEND` (`text/plain`) intent.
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
) {
    val primaryContext: ContextContent?
        get() = contexts.firstOrNull()
}

/** State exposed by [ShareCaptureActivity] for Quick-Capture UI (#73) and future share types (#84). */
sealed interface ShareCaptureState {
    data class TextReady(val payload: SharedCapturePayload) : ShareCaptureState
    data object Unsupported : ShareCaptureState
}
