package com.seton.app.capture.ocr

import android.graphics.Bitmap

/**
 * Configuration for lightweight mobile screenshot pre-processing prior to Tesseract OCR.
 */
data class OcrPreprocessOptions(
    val cropSystemBars: Boolean = false,
    val topCropFraction: Float = DEFAULT_TOP_CROP_FRACTION,
    val bottomCropFraction: Float = DEFAULT_BOTTOM_CROP_FRACTION,
    val autoInvertDarkMode: Boolean = true,
    val contrastNormalize: Boolean = true,
) {
    init {
        require(topCropFraction in 0f..0.4f) {
            "topCropFraction must be in [0.0, 0.4], got $topCropFraction"
        }
        require(bottomCropFraction in 0f..0.4f) {
            "bottomCropFraction must be in [0.0, 0.4], got $bottomCropFraction"
        }
        require(topCropFraction + bottomCropFraction < 0.8f) {
            "Combined crop fractions must be < 0.8"
        }
    }

    companion object {
        const val DEFAULT_TOP_CROP_FRACTION = 0.045f
        const val DEFAULT_BOTTOM_CROP_FRACTION = 0.06f
    }
}

/**
 * Result of [OcrImagePreprocessor.preprocess].
 *
 * The returned [bitmap] is always a freshly allocated `ARGB_8888` bitmap owned by the caller so it
 * can be safely recycled after OCR without affecting the original source bitmap.
 */
data class PreprocessedImage(
    val bitmap: Bitmap,
    val wasInverted: Boolean,
    val wasCropped: Boolean,
    val isBlank: Boolean,
)

/**
 * Lightweight, allocation-conscious screenshot pre-processor tailored for Tesseract OCR:
 * - Optional top status-bar / bottom navigation-bar crop
 * - Grayscale luminance conversion (with alpha composited over white)
 * - Automatic dark-mode detection and inversion (Tesseract reads dark-on-light far more accurately)
 * - Linear contrast normalization (min-max stretch)
 */
object OcrImagePreprocessor {
    private const val DARK_MODE_MEAN_LUMINANCE_THRESHOLD = 128
    private const val MIN_CROPPED_HEIGHT_PX = 16

    fun preprocess(
        source: Bitmap,
        options: OcrPreprocessOptions = OcrPreprocessOptions(),
    ): PreprocessedImage {
        require(!source.isRecycled) { "Source bitmap is already recycled" }
        val srcWidth = source.width
        val srcHeight = source.height
        require(srcWidth > 0 && srcHeight > 0) {
            "Source bitmap has invalid dimensions: ${srcWidth}x${srcHeight}"
        }

        val topCrop: Int
        val outHeight: Int
        val wasCropped: Boolean
        if (options.cropSystemBars) {
            val candidateTop = (srcHeight * options.topCropFraction).toInt()
            val candidateBottom = (srcHeight * options.bottomCropFraction).toInt()
            val remaining = srcHeight - candidateTop - candidateBottom
            if (remaining >= MIN_CROPPED_HEIGHT_PX && (candidateTop > 0 || candidateBottom > 0)) {
                topCrop = candidateTop
                outHeight = remaining
                wasCropped = true
            } else {
                topCrop = 0
                outHeight = srcHeight
                wasCropped = false
            }
        } else {
            topCrop = 0
            outHeight = srcHeight
            wasCropped = false
        }

        val pixelCount = srcWidth * outHeight
        val pixels = IntArray(pixelCount)
        val softwareCopy = if (source.config == Bitmap.Config.HARDWARE) {
            source.copy(Bitmap.Config.ARGB_8888, false)
                ?: throw IllegalStateException("Failed to copy hardware bitmap to software ARGB_8888")
        } else {
            null
        }
        try {
            (softwareCopy ?: source).getPixels(pixels, 0, srcWidth, 0, topCrop, srcWidth, outHeight)
        } finally {
            softwareCopy?.recycle()
        }

        // Pass 1: convert to luminance (compositing alpha over white) and gather stats.
        val luminance = IntArray(pixelCount)
        var sum = 0L
        var minLum = 255
        var maxLum = 0
        for (i in 0 until pixelCount) {
            val argb = pixels[i]
            val a = (argb ushr 24) and 0xFF
            val r = (argb ushr 16) and 0xFF
            val g = (argb ushr 8) and 0xFF
            val b = argb and 0xFF
            val rawLum = (77 * r + 150 * g + 29 * b) ushr 8
            val lum = if (a == 255) {
                rawLum
            } else {
                (rawLum * a + 255 * (255 - a)) / 255
            }
            luminance[i] = lum
            sum += lum
            if (lum < minLum) minLum = lum
            if (lum > maxLum) maxLum = lum
        }

        val meanLum = (sum / pixelCount).toInt()
        val wasInverted = options.autoInvertDarkMode && meanLum < DARK_MODE_MEAN_LUMINANCE_THRESHOLD
        val isBlank = minLum == maxLum

        val effectiveMin = if (wasInverted) 255 - maxLum else minLum
        val effectiveMax = if (wasInverted) 255 - minLum else maxLum
        val range = effectiveMax - effectiveMin
        val shouldStretch = options.contrastNormalize && range in 1..254

        // Pass 2: apply optional inversion + contrast stretch and pack opaque grayscale ARGB.
        for (i in 0 until pixelCount) {
            var v = luminance[i]
            if (wasInverted) {
                v = 255 - v
            }
            if (shouldStretch) {
                v = ((v - effectiveMin) * 255) / range
            }
            pixels[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }

        val output = Bitmap.createBitmap(srcWidth, outHeight, Bitmap.Config.ARGB_8888)
        output.setPixels(pixels, 0, srcWidth, 0, 0, srcWidth, outHeight)

        return PreprocessedImage(
            bitmap = output,
            wasInverted = wasInverted,
            wasCropped = wasCropped,
            isBlank = isBlank,
        )
    }
}
