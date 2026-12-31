package com.seton.app.capture.assist

import android.app.Application
import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import com.seton.app.capture.ocr.OcrResult
import com.seton.app.capture.ocr.OnDeviceOcrEngine
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29, 36])
class AssistScreenshotOcrTest {
    private val image = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
    private val empty = AssistContextExtractor.extract(null, null)
    private val page = OcrResult("Page text", "eng", 42, true)
    private var calls = 0
    private var recognizePage: suspend () -> OcrResult = { page }
    private val engine = object : OnDeviceOcrEngine {
        override suspend fun recognize(
            bitmap: Bitmap?,
            cropSystemBars: Boolean,
            language: String,
        ): OcrResult {
            calls++
            assertSame(image, bitmap)
            assertTrue(cropSystemBars)
            return recognizePage()
        }

        override fun recycle() = Unit
    }
    private val session = SetonVoiceInteractionSession(ApplicationProvider.getApplicationContext(), engine)
    private val controller = session.lifecycle
    private val id = controller.show()

    @Test
    fun assistFirstPreservesPdfMetadataAndRecognizesOnce() {
        val pdf = empty.copy(
            packageName = "com.gitlab.mudlej.MjPdfReader",
            activityClass = "ReaderActivity",
            intentData = "content://documents/report.pdf",
            nodes = listOf(AssistNodeSummary("report (1)", null)),
        )
        controller.handleAssist(id) { pdf }
        assertSame(pdf, session.currentCapture.value)
        assertEquals(0, calls)
        session.onHandleScreenshot(image)
        session.onHandleScreenshot(image)
        session.requestScreenshotOcr(id)
        assertEquals(1, calls)
        assertEquals(pdf.copy(screenshotOcr = page), session.currentCapture.value)
        assertSame(image, session.currentScreenshot.value)
    }

    @Test
    fun screenshotFirstWaitsForEmptyAssist() {
        session.onHandleScreenshot(image)
        assertEquals(0, calls)
        controller.handleAssist(id) { empty }
        assertEquals(empty.copy(screenshotOcr = page), session.currentCapture.value)
    }

    @Test
    fun braveKeepsScreenshotButOnlyRecognizesOnRequest() {
        val brave = empty.copy(
            packageName = "com.brave.browser",
            nodes = listOf(AssistNodeSummary("Selected DOM text", "DOM")),
            needsScreenshotOcrFallback = false,
        )
        session.onHandleScreenshot(image)
        controller.handleAssist(id) { brave }
        assertEquals(0, calls)
        assertSame(brave, session.currentCapture.value)
        assertSame(image, session.currentScreenshot.value)
        session.requestScreenshotOcr(id)
        assertEquals(brave.copy(screenshotOcr = page), session.currentCapture.value)
    }

    @Test
    fun manualRequestWaitsForExtractionAndDoesNotCarryOver() {
        val dom = empty.copy(needsScreenshotOcrFallback = false)
        session.onHandleScreenshot(image)
        session.requestScreenshotOcr(id)
        controller.handleAssist(id) { dom }
        assertEquals(page, session.currentCapture.value?.screenshotOcr)
        val next = controller.show()
        controller.handleAssist(next) { dom }
        session.onHandleScreenshot(image)
        assertSame(dom, session.currentCapture.value)
        assertEquals(1, calls)
    }

    @Test
    fun missingScreenshotLeavesMetadataAvailable() {
        controller.handleAssist(id) { empty }
        session.onHandleScreenshot(null)
        assertEquals(0, calls)
        assertSame(empty, session.currentCapture.value)
    }

    @Test
    fun hideCancelsRecognitionAndDropsPixels() {
        var cancelled = false
        recognizePage = {
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        }
        session.onHandleScreenshot(image)
        controller.handleAssist(id) { empty }
        session.onHide()
        assertTrue(cancelled)
        assertNull(session.currentScreenshot.value)
        assertNull(session.currentCapture.value)
    }

    @Test
    fun replacementRejectsLateRecognitionAndStaleCallbacks() {
        lateinit var pending: Continuation<OcrResult>
        recognizePage = {
            withContext(NonCancellable) {
                suspendCancellableCoroutine { pending = it }
            }
        }
        controller.handleAssist(id) { empty }
        session.onHandleScreenshot(image)
        val next = controller.show()
        val replacement = empty.copy(packageName = "next")
        controller.handleAssist(next) { replacement }
        controller.handleScreenshot(id, image)
        session.requestScreenshotOcr(id)
        pending.resume(page)
        assertSame(replacement, session.currentCapture.value)
        assertNull(session.currentScreenshot.value)
        assertEquals(1, calls)
    }
}
