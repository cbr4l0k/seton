package com.seton.app.capture.ocr

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OcrImagePreprocessorTest {

    @Test
    fun lightModeBitmapIsNotInvertedAndPreservesDarkTextOnLightBackground() {
        val source = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888)
        source.eraseColor(Color.rgb(240, 240, 240))
        // Draw dark text pixels in the center.
        for (x in 10 until 30) {
            source.setPixel(x, 20, Color.rgb(20, 20, 20))
        }

        val result = OcrImagePreprocessor.preprocess(source)
        try {
            assertFalse(result.wasInverted)
            assertFalse(result.wasCropped)
            assertFalse(result.isBlank)
            assertEquals(40, result.bitmap.width)
            assertEquals(40, result.bitmap.height)

            val bgPixel = result.bitmap.getPixel(0, 0)
            val textPixel = result.bitmap.getPixel(15, 20)
            assertGrayscaleOpaque(bgPixel)
            assertGrayscaleOpaque(textPixel)
            assertTrue("Background should remain bright", Color.red(bgPixel) >= 240)
            assertTrue("Text should remain dark", Color.red(textPixel) <= 15)
            assertFalse("Source bitmap must not be recycled", source.isRecycled)
        } finally {
            result.bitmap.recycle()
            source.recycle()
        }
    }

    @Test
    fun darkModeBitmapIsAutomaticallyInvertedToDarkTextOnLightBackground() {
        val source = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888)
        source.eraseColor(Color.rgb(18, 18, 22))
        // Draw light-colored text on dark background.
        for (x in 10 until 30) {
            source.setPixel(x, 20, Color.rgb(235, 235, 235))
        }

        val result = OcrImagePreprocessor.preprocess(source)
        try {
            assertTrue("Dark-mode screenshot should be inverted", result.wasInverted)
            assertFalse(result.isBlank)

            val bgPixel = result.bitmap.getPixel(0, 0)
            val textPixel = result.bitmap.getPixel(15, 20)
            assertGrayscaleOpaque(bgPixel)
            assertGrayscaleOpaque(textPixel)
            assertTrue("Inverted background should be light", Color.red(bgPixel) >= 240)
            assertTrue("Inverted text should be dark", Color.red(textPixel) <= 15)
        } finally {
            result.bitmap.recycle()
            source.recycle()
        }
    }

    @Test
    fun contrastNormalizationStretchesLowContrastScreenshot() {
        val source = Bitmap.createBitmap(20, 20, Bitmap.Config.ARGB_8888)
        source.eraseColor(Color.rgb(200, 200, 200))
        source.setPixel(10, 10, Color.rgb(140, 140, 140))

        val result = OcrImagePreprocessor.preprocess(source)
        try {
            assertFalse(result.wasInverted)
            assertEquals(255, Color.red(result.bitmap.getPixel(0, 0)))
            assertEquals(0, Color.red(result.bitmap.getPixel(10, 10)))
        } finally {
            result.bitmap.recycle()
            source.recycle()
        }
    }

    @Test
    fun systemBarCropRemovesTopAndBottomStrips() {
        val source = Bitmap.createBitmap(50, 200, Bitmap.Config.ARGB_8888)
        // Paint top status bar dark, middle light, bottom nav bar dark.
        source.eraseColor(Color.WHITE)
        for (y in 0 until 9) {
            for (x in 0 until 50) source.setPixel(x, y, Color.BLACK)
        }
        for (y in 188 until 200) {
            for (x in 0 until 50) source.setPixel(x, y, Color.BLACK)
        }
        // Single dark dot in content area so it's not blank.
        source.setPixel(25, 100, Color.BLACK)

        val options = OcrPreprocessOptions(
            cropSystemBars = true,
            topCropFraction = 0.045f,    // 9px
            bottomCropFraction = 0.06f,  // 12px
        )
        val result = OcrImagePreprocessor.preprocess(source, options)
        try {
            assertTrue(result.wasCropped)
            assertEquals(50, result.bitmap.width)
            assertEquals(200 - 9 - 12, result.bitmap.height)
            // First row of cropped bitmap should be white content, not top status bar.
            assertEquals(255, Color.red(result.bitmap.getPixel(0, 0)))
            assertEquals(255, Color.red(result.bitmap.getPixel(0, result.bitmap.height - 1)))
        } finally {
            result.bitmap.recycle()
            source.recycle()
        }
    }

    @Test
    fun tinyBitmapSkipsSystemBarCropAndHandlesSinglePixelCleanly() {
        val tiny = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        tiny.eraseColor(Color.WHITE)
        tiny.setPixel(1, 1, Color.BLACK)

        val result = OcrImagePreprocessor.preprocess(
            tiny,
            OcrPreprocessOptions(cropSystemBars = true),
        )
        try {
            assertFalse("Tiny bitmap should not be cropped below minimum height", result.wasCropped)
            assertEquals(4, result.bitmap.width)
            assertEquals(4, result.bitmap.height)
            assertFalse(result.isBlank)
        } finally {
            result.bitmap.recycle()
            tiny.recycle()
        }

        val oneByOne = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        oneByOne.eraseColor(Color.GRAY)
        val singleResult = OcrImagePreprocessor.preprocess(oneByOne)
        try {
            assertTrue("Uniform 1x1 bitmap should be marked blank", singleResult.isBlank)
            assertEquals(1, singleResult.bitmap.width)
            assertEquals(1, singleResult.bitmap.height)
        } finally {
            singleResult.bitmap.recycle()
            oneByOne.recycle()
        }
    }

    @Test
    fun transparentBackgroundCompositesOverWhiteInsteadOfBlack() {
        val source = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        source.eraseColor(Color.TRANSPARENT)
        source.setPixel(8, 8, Color.BLACK)

        val result = OcrImagePreprocessor.preprocess(source)
        try {
            assertFalse("Transparent background should be treated as light, not dark mode", result.wasInverted)
            assertEquals(255, Color.red(result.bitmap.getPixel(0, 0)))
            assertEquals(0, Color.red(result.bitmap.getPixel(8, 8)))
        } finally {
            result.bitmap.recycle()
            source.recycle()
        }
    }

    @Test
    fun recycledBitmapThrowsIllegalArgumentException() {
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        bitmap.recycle()
        assertThrows(IllegalArgumentException::class.java) {
            OcrImagePreprocessor.preprocess(bitmap)
        }
    }

    private fun assertGrayscaleOpaque(pixel: Int) {
        assertEquals(0xFF, Color.alpha(pixel))
        assertEquals(Color.red(pixel), Color.green(pixel))
        assertEquals(Color.green(pixel), Color.blue(pixel))
    }
}
