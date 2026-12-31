package com.seton.app.capture.share

import android.app.Application
import android.content.ClipData
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.seton.app.capture.ocr.OcrResult
import com.seton.app.capture.ocr.OnDeviceOcrEngine
import com.seton.app.core.ContextContent
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29, 36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ShareImagesTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val uri = Uri.parse("content://reader/MJ_quote_1.png")
    private val intent = Intent(Intent.ACTION_SEND).apply {
        type = "image/png"
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        putExtra(Intent.EXTRA_STREAM, uri)
    }
    private val controller by lazy { Robolectric.buildActivity(ShareCaptureActivity::class.java, intent) }
    private val activity get() = controller.get()
    private val files get() = app.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("shared-") }

    @Volatile private var decoded: Bitmap? = null
    @Volatile private var closed = false

    private fun start(recognize: suspend () -> String = { "  Quote  " }) {
        activity.engineFactory = {
            object : OnDeviceOcrEngine {
                override suspend fun recognize(bitmap: Bitmap?, cropSystemBars: Boolean, language: String): OcrResult {
                    assertNotSame(Looper.getMainLooper().thread, Thread.currentThread())
                    decoded = requireNotNull(bitmap)
                    return OcrResult(recognize(), language, 0, false)
                }

                override fun recycle() { closed = true }
            }
        }
        controller.setup()
    }

    private fun register(target: Uri = uri, bytes: ByteArray = png()) {
        shadowOf(app.contentResolver).registerInputStream(target, bytes.inputStream())
    }

    private fun png(): ByteArray {
        val bitmap = Bitmap.createBitmap(4096, 64, Bitmap.Config.ARGB_8888)
        val output = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
        bitmap.recycle()
        return output.toByteArray()
    }

    private fun until(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!condition()) {
            shadowOf(Looper.getMainLooper()).idle()
            check(System.nanoTime() < deadline) { "Timed out in ${activity.captureState.value}" }
            Thread.sleep(5)
        }
    }

    @Test
    fun mjPdfWithoutTextPairsQuoteWithOptionalOriginal() {
        val original = png()
        register(bytes = original)
        intent.putExtra(Intent.EXTRA_REFERRER, Uri.parse("android-app://com.gitlab.mudlej.MjPdfReader"))
        start()
        until { activity.capturedPayload != null }
        val payload = requireNotNull(activity.capturedPayload)
        assertEquals("Quote", payload.quote)
        assertEquals(ContextContent.Source(quote = "Quote"), payload.primaryContext)
        val image = payload.images.single()
        assertFalse(image.keepByDefault)
        assertEquals(payload.quote, image.text)
        assertArrayEquals(original, image.original.readBytes())
        assertTrue(closed)
        activity.cancelAndFinish()
        until { !image.original.exists() }
    }

    @Test
    fun clipFallbackKeepsPhotoWhenOcrIsBlank() {
        intent.removeExtra(Intent.EXTRA_STREAM)
        intent.clipData = ClipData.newRawUri("photo", uri)
        register()
        start { "" }
        until { activity.capturedPayload != null }
        val image = requireNotNull(activity.capturedPayload).images.single()
        assertTrue(image.keepByDefault)
        assertNull(image.text)
        controller.newIntent(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "next"))
        until { !image.original.exists() }
        assertEquals("next", activity.capturedPayload?.noteBody)
    }

    @Test
    fun multipleImagesPreserveOrderAndText() {
        val second = Uri.parse("content://reader/second.png")
        intent.action = Intent.ACTION_SEND_MULTIPLE
        intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(uri, second))
        register()
        register(second)
        var count = 0
        start { "Page ${++count}" }
        until { activity.capturedPayload != null }
        val payload = requireNotNull(activity.capturedPayload)
        assertEquals(listOf("Page 1", "Page 2"), payload.images.map { it.text })
        assertEquals("Page 1\n\nPage 2", payload.noteBody)
        activity.finish()
        until { files.isEmpty() }
    }

    @Test
    fun finishCancelsRecognitionAndDeletesDownsampledInputAndOriginal() {
        register()
        start { awaitCancellation() }
        until { decoded != null }
        assertTrue(requireNotNull(decoded).width <= 2048)
        assertEquals(1, files.size)
        activity.finish()
        until { closed && files.isEmpty() }
        assertTrue(requireNotNull(decoded).isRecycled)
        assertNull(activity.capturedPayload)
    }

    @Test
    fun corruptImageIsDiscarded() {
        register(bytes = byteArrayOf(1, 2, 3))
        start()
        until { activity.isFinishing && files.isEmpty() }
        assertNull(decoded)
    }

    @Test
    fun unreadableStreamFinishesWithoutPayload() {
        shadowOf(app.contentResolver).registerInputStream(uri, object : java.io.InputStream() {
            override fun read(): Int = throw SecurityException()
        })
        start()
        until { activity.isFinishing && files.isEmpty() }
        assertNull(activity.capturedPayload)
    }

    @Test
    fun rejectsFileUrisBeforeOpening() {
        intent.putExtra(Intent.EXTRA_STREAM, Uri.parse("file:///private.png"))
        start()
        assertTrue(activity.isFinishing)
        assertTrue(files.isEmpty())
    }
}
