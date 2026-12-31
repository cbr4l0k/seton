package com.seton.app.capture.ocr

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayInputStream
import java.io.FileNotFoundException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class TesseractOcrEngineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun recognizeReturnsTextAndRecyclesIntermediateBitmap() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val fakeApi = RecordingTessApi(resultText = "  Hello Offline OCR \n ")
        var now = 100L
        val engine = TesseractOcrEngine(
            tessdataManager = testTessdataManager(dispatcher),
            tessApiFactory = { fakeApi },
            computeDispatcher = dispatcher,
            clockMs = { now.also { now += 25L } },
        )

        val darkBitmap = createTextBitmap(bg = Color.rgb(15, 15, 15), fg = Color.rgb(240, 240, 240))
        try {
            val result = engine.recognize(darkBitmap, cropSystemBars = false)
            assertTrue(result.isSuccess)
            assertNull(result.error)
            assertEquals("Hello Offline OCR", result.text)
            assertEquals("eng", result.language)
            assertTrue(result.wasInverted)
            assertTrue(result.elapsedMs >= 0L)
            assertEquals(1, fakeApi.initCount.get())
            assertEquals(1, fakeApi.clearCount.get())
            assertNotNull(fakeApi.lastBitmap)
            assertTrue("Intermediate preprocessed bitmap must be recycled", fakeApi.lastBitmap!!.isRecycled)
            assertFalse("Caller bitmap must remain usable", darkBitmap.isRecycled)
        } finally {
            engine.recycle()
            darkBitmap.recycle()
        }
        assertEquals(1, fakeApi.recycleCount.get())
    }

    @Test
    fun blankBitmapShortCircuitsWithoutInvokingTesseract() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val fakeApi = RecordingTessApi(resultText = "should not be called")
        val engine = TesseractOcrEngine(
            tessdataManager = testTessdataManager(dispatcher),
            tessApiFactory = { fakeApi },
            computeDispatcher = dispatcher,
        )

        val blank = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
        }
        try {
            val result = engine.recognize(blank)
            assertTrue(result.isSuccess)
            assertEquals("", result.text)
            assertEquals(0, fakeApi.initCount.get())
            assertEquals(0, fakeApi.recognizeCount.get())
        } finally {
            engine.recycle()
            blank.recycle()
        }
    }

    @Test
    fun handlesNullRecycledInvalidLanguageInitFailureAndRuntimeErrorsGracefully() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val manager = testTessdataManager(dispatcher)

        // Null and recycled bitmaps
        val engine = TesseractOcrEngine(
            tessdataManager = manager,
            tessApiFactory = { RecordingTessApi() },
            computeDispatcher = dispatcher,
        )
        val nullResult = engine.recognize(null)
        assertFalse(nullResult.isSuccess)
        assertEquals("", nullResult.text)

        val recycledBitmap = createTextBitmap(Color.WHITE, Color.BLACK).apply { recycle() }
        val recycledResult = engine.recognize(recycledBitmap)
        assertFalse(recycledResult.isSuccess)

        val validBitmap = createTextBitmap(Color.WHITE, Color.BLACK)
        try {
            val badLangResult = engine.recognize(validBitmap, language = "../bad")
            assertFalse(badLangResult.isSuccess)

            val missingLangResult = engine.recognize(validBitmap, language = "jpn")
            assertFalse(missingLangResult.isSuccess)

            // Engine recycle prevents further use cleanly.
            engine.recycle()
            val afterRecycle = engine.recognize(validBitmap)
            assertFalse(afterRecycle.isSuccess)
            assertTrue(afterRecycle.error.orEmpty().contains("recycled", ignoreCase = true))

            // TessApi.init returning false
            val failedInitApi = RecordingTessApi(initSucceeds = false)
            val initFailEngine = TesseractOcrEngine(
                tessdataManager = manager,
                tessApiFactory = { failedInitApi },
                computeDispatcher = dispatcher,
            )
            val initFailResult = initFailEngine.recognize(validBitmap)
            assertFalse(initFailResult.isSuccess)
            assertEquals(1, failedInitApi.recycleCount.get())
            initFailEngine.recycle()

            // TessApi.getUTF8Text throwing exception
            val throwingApi = RecordingTessApi(throwOnRecognize = IllegalStateException("native failure"))
            val throwEngine = TesseractOcrEngine(
                tessdataManager = manager,
                tessApiFactory = { throwingApi },
                computeDispatcher = dispatcher,
            )
            val throwResult = throwEngine.recognize(validBitmap)
            assertFalse(throwResult.isSuccess)
            assertEquals("native failure", throwResult.error)
            assertEquals(1, throwingApi.clearCount.get())
            throwEngine.recycle()
        } finally {
            validBitmap.recycle()
        }
    }

    @Test
    fun reusesInitializedApiForSameLanguageAndReinitializesOnLanguageSwitch() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val manager = testTessdataManager(dispatcher, languages = setOf("eng", "deu"))
        val fakeApi = RecordingTessApi(resultText = "ok")
        val engine = TesseractOcrEngine(
            tessdataManager = manager,
            tessApiFactory = { fakeApi },
            computeDispatcher = dispatcher,
        )

        val bitmap = createTextBitmap(Color.WHITE, Color.BLACK)
        try {
            assertTrue(engine.recognize(bitmap, language = "eng").isSuccess)
            assertTrue(engine.recognize(bitmap, language = "eng").isSuccess)
            assertEquals("Same language should reuse initialized TessBaseAPI", 1, fakeApi.initCount.get())

            assertTrue(engine.recognize(bitmap, language = "deu").isSuccess)
            assertEquals("Switching language should re-initialize TessBaseAPI", 2, fakeApi.initCount.get())
            assertEquals("deu", fakeApi.lastLanguage)
        } finally {
            engine.recycle()
            bitmap.recycle()
        }
    }

    @Test
    fun concurrentRecognizeCallsAreStrictlySerialized() = runBlocking {
        val inFlight = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val fakeApi = RecordingTessApi(
            resultText = "serial",
            onGetText = {
                val active = inFlight.incrementAndGet()
                maxConcurrent.accumulateAndGet(active, ::maxOf)
                Thread.sleep(15)
                inFlight.decrementAndGet()
            },
        )
        val engine = TesseractOcrEngine(
            tessdataManager = testTessdataManager(Dispatchers.IO),
            tessApiFactory = { fakeApi },
            computeDispatcher = Dispatchers.Default,
        )

        val bitmaps = List(6) { createTextBitmap(Color.WHITE, Color.BLACK) }
        try {
            val results = bitmaps.map { bmp ->
                async(Dispatchers.Default) { engine.recognize(bmp) }
            }.awaitAll()
            assertTrue(results.all { it.isSuccess && it.text == "serial" })
            assertEquals("TessBaseAPI must never be accessed concurrently", 1, maxConcurrent.get())
        } finally {
            engine.recycle()
            bitmaps.forEach { it.recycle() }
        }
    }

    @Test
    fun cancellingRecognizeStopsTesseractAndRecyclesIntermediateBitmap() = runBlocking {
        val enteredRecognize = CountDownLatch(1)
        val stopCalled = CountDownLatch(1)
        val sawCancellation = AtomicBoolean(false)

        val fakeApi = RecordingTessApi(
            resultText = "partial",
            onGetText = {
                enteredRecognize.countDown()
                stopCalled.await(3, TimeUnit.SECONDS)
            },
            onStop = {
                stopCalled.countDown()
            },
        )
        val engine = TesseractOcrEngine(
            tessdataManager = testTessdataManager(Dispatchers.IO),
            tessApiFactory = { fakeApi },
            computeDispatcher = Dispatchers.Default,
        )

        val bitmap = createTextBitmap(Color.WHITE, Color.BLACK)
        try {
            val job = launch(Dispatchers.Default) {
                try {
                    engine.recognize(bitmap)
                } catch (e: CancellationException) {
                    sawCancellation.set(true)
                    throw e
                }
            }

            assertTrue("Expected OCR call to enter TessApi.getUTF8Text", enteredRecognize.await(3, TimeUnit.SECONDS))
            job.cancel()
            job.join()

            assertTrue("Cancellation must call TessBaseAPI.stop()", fakeApi.stopCount.get() >= 1)
            assertTrue("CancellationException must propagate", sawCancellation.get())
            assertNotNull(fakeApi.lastBitmap)
            assertTrue("Intermediate bitmap must be recycled on cancellation", fakeApi.lastBitmap!!.isRecycled)
            assertFalse("Caller bitmap must not be recycled on cancellation", bitmap.isRecycled)
        } finally {
            engine.recycle()
            bitmap.recycle()
        }
    }

    private fun testTessdataManager(
        ioDispatcher: kotlinx.coroutines.CoroutineDispatcher,
        languages: Set<String> = setOf("eng"),
    ): TessdataManager {
        val dir = tempFolder.newFolder("ocr-${System.nanoTime()}")
        return TessdataManager(
            filesDir = dir,
            assetOpener = { assetPath ->
                val lang = assetPath.substringAfterLast('/').removeSuffix(".traineddata")
                if (lang in languages) {
                    ByteArrayInputStream("fake-traineddata-$lang".encodeToByteArray())
                } else {
                    throw FileNotFoundException(assetPath)
                }
            },
            ioDispatcher = ioDispatcher,
        )
    }

    private fun createTextBitmap(bg: Int, fg: Int): Bitmap =
        Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply {
            eraseColor(bg)
            for (x in 6 until 26) {
                setPixel(x, 16, fg)
            }
        }

    private class RecordingTessApi(
        private val resultText: String = "",
        private val initSucceeds: Boolean = true,
        private val throwOnRecognize: Throwable? = null,
        private val onGetText: (() -> Unit)? = null,
        private val onStop: (() -> Unit)? = null,
    ) : TessApi {
        val initCount = AtomicInteger(0)
        val recognizeCount = AtomicInteger(0)
        val clearCount = AtomicInteger(0)
        val stopCount = AtomicInteger(0)
        val recycleCount = AtomicInteger(0)

        @Volatile
        var lastLanguage: String? = null

        @Volatile
        var lastBitmap: Bitmap? = null

        override fun init(dataPath: String, language: String): Boolean {
            initCount.incrementAndGet()
            lastLanguage = language
            return initSucceeds
        }

        override fun setImage(bitmap: Bitmap) {
            lastBitmap = bitmap
        }

        override fun getUTF8Text(): String? {
            recognizeCount.incrementAndGet()
            onGetText?.invoke()
            throwOnRecognize?.let { throw it }
            return resultText
        }

        override fun clear() {
            clearCount.incrementAndGet()
        }

        override fun stop() {
            stopCount.incrementAndGet()
            onStop?.invoke()
        }

        override fun recycle() {
            recycleCount.incrementAndGet()
        }
    }
}
