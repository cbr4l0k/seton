package com.seton.app.capture.ocr

/**
 * Result of an offline on-device OCR recognition pass.
 *
 * @property text Recognized UTF-8 text (trimmed), or empty string if blank or on error.
 * @property language Tesseract language specification used for recognition (e.g. `"eng"`).
 * @property elapsedMs End-to-end recognition wall time in milliseconds.
 * @property wasInverted `true` if dark-mode auto-inversion was applied during pre-processing.
 * @property error Optional non-null error message when recognition could not complete.
 */
data class OcrResult(
    val text: String,
    val language: String,
    val elapsedMs: Long,
    val wasInverted: Boolean,
    val error: String? = null,
) {
    val isSuccess: Boolean
        get() = error == null
}
