package com.seton.app.capture.ocr

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import com.googlecode.tesseract.android.TessBaseAPI
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Offline on-device OCR engine contract.
 */
interface OnDeviceOcrEngine : AutoCloseable {
    suspend fun recognize(
        bitmap: Bitmap?,
        cropSystemBars: Boolean = false,
        language: String = TessdataManager.DEFAULT_LANGUAGE,
    ): OcrResult

    fun recycle()

    override fun close() = recycle()
}

/**
 * Thin adapter over `com.googlecode.tesseract.android.TessBaseAPI` so the coroutine pipeline,
 * synchronization, cancellation, and lifecycle logic can be verified deterministically in JVM
 * unit tests without requiring Android native `.so` binaries on the host.
 */
interface TessApi {
    fun init(dataPath: String, language: String): Boolean
    fun setImage(bitmap: Bitmap)
    fun getUTF8Text(): String?
    fun clear()
    fun stop()
    fun recycle()
}

/**
 * Production [TessApi] backed by FOSS `cz.adaptech.tesseract4android:tesseract4android`.
 */
class AndroidTessApi(
    private val delegate: TessBaseAPI = TessBaseAPI(),
) : TessApi {
    override fun init(dataPath: String, language: String): Boolean =
        delegate.init(dataPath, language)

    override fun setImage(bitmap: Bitmap) {
        delegate.setImage(bitmap)
    }

    override fun getUTF8Text(): String? = delegate.utF8Text

    override fun clear() {
        delegate.clear()
    }

    override fun stop() {
        delegate.stop()
    }

    override fun recycle() {
        delegate.recycle()
    }
}

/**
 * Thread-safe, coroutine-based offline OCR engine powered by Tesseract4Android + `tessdata_fast`.
 *
 * - Runs tessdata file I/O on [TessdataManager]'s IO dispatcher and image pre-processing + native
 *   Tesseract recognition exclusively on [computeDispatcher] (`Dispatchers.Default`).
 * - Serializes access to the non-thread-safe `TessBaseAPI` instance via a coroutine [Mutex].
 * - Supports cooperative coroutine cancellation by invoking `TessBaseAPI.stop()` and always
 *   recycling intermediate bitmaps in `finally` blocks.
 * - Handles null, recycled, zero-dimension, blank, or corrupt bitmaps gracefully without crashing.
 */
class TesseractOcrEngine(
    private val tessdataManager: TessdataManager,
    private val tessApiFactory: () -> TessApi = { AndroidTessApi() },
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
) : OnDeviceOcrEngine {

    constructor(
        context: Context,
        computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(
        tessdataManager = TessdataManager(context, ioDispatcher = ioDispatcher),
        computeDispatcher = computeDispatcher,
    )

    private val mutex = Mutex()
    private val stateLock = Any()

    @Volatile
    private var recycled = false

    private var activeApi: TessApi? = null
    private var initializedLanguage: String? = null

    override suspend fun recognize(
        bitmap: Bitmap?,
        cropSystemBars: Boolean,
        language: String,
    ): OcrResult {
        val startMs = clockMs()
        if (recycled) {
            return failureResult(language, startMs, "OCR engine has been recycled")
        }
        if (bitmap == null) {
            return failureResult(language, startMs, "Input bitmap is null")
        }
        if (bitmap.isRecycled) {
            return failureResult(language, startMs, "Input bitmap is already recycled")
        }
        if (bitmap.width <= 0 || bitmap.height <= 0) {
            return failureResult(
                language,
                startMs,
                "Input bitmap has invalid dimensions: ${bitmap.width}x${bitmap.height}",
            )
        }

        val normalizedLanguage = try {
            TessdataManager.parseLanguageSpec(language).joinToString("+")
        } catch (e: IllegalArgumentException) {
            return failureResult(language, startMs, e.message ?: "Invalid language specification")
        }

        val dataPath = try {
            tessdataManager.ensureLanguagesAvailable(normalizedLanguage)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return failureResult(
                normalizedLanguage,
                startMs,
                e.message ?: "Failed to prepare tessdata for '$normalizedLanguage'",
            )
        }

        return withContext(computeDispatcher) {
            currentCoroutineContext().ensureActive()

            val preprocessed = try {
                OcrImagePreprocessor.preprocess(
                    source = bitmap,
                    options = OcrPreprocessOptions(cropSystemBars = cropSystemBars),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withContext failureResult(
                    normalizedLanguage,
                    startMs,
                    e.message ?: "Failed to preprocess bitmap",
                )
            }

            try {
                if (preprocessed.isBlank) {
                    return@withContext OcrResult(
                        text = "",
                        language = normalizedLanguage,
                        elapsedMs = elapsedSince(startMs),
                        wasInverted = preprocessed.wasInverted,
                    )
                }

                mutex.withLock {
                    currentCoroutineContext().ensureActive()
                    if (recycled) {
                        return@withLock failureResult(
                            normalizedLanguage,
                            startMs,
                            "OCR engine has been recycled",
                            wasInverted = preprocessed.wasInverted,
                        )
                    }

                    val api = ensureInitializedApiLocked(dataPath.absolutePath, normalizedLanguage)
                        ?: return@withLock failureResult(
                            normalizedLanguage,
                            startMs,
                            "Failed to initialize Tesseract for '$normalizedLanguage'",
                            wasInverted = preprocessed.wasInverted,
                        )

                    val finished = AtomicBoolean(false)
                    coroutineScope {
                        val cancellationStopper = launch(start = CoroutineStart.UNDISPATCHED) {
                            try {
                                awaitCancellation()
                            } finally {
                                if (!finished.get()) {
                                    runCatching { api.stop() }
                                }
                            }
                        }

                        try {
                            currentCoroutineContext().ensureActive()
                            api.setImage(preprocessed.bitmap)
                            val text = api.getUTF8Text().orEmpty().trim()
                            finished.set(true)
                            currentCoroutineContext().ensureActive()
                            OcrResult(
                                text = text,
                                language = normalizedLanguage,
                                elapsedMs = elapsedSince(startMs),
                                wasInverted = preprocessed.wasInverted,
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            failureResult(
                                normalizedLanguage,
                                startMs,
                                e.message ?: "Tesseract recognition failed",
                                wasInverted = preprocessed.wasInverted,
                            )
                        } catch (e: UnsatisfiedLinkError) {
                            failureResult(
                                normalizedLanguage,
                                startMs,
                                e.message ?: "Native Tesseract library unavailable",
                                wasInverted = preprocessed.wasInverted,
                            )
                        } finally {
                            finished.set(true)
                            cancellationStopper.cancel()
                            runCatching { api.clear() }
                            if (recycled) {
                                releaseActiveApiLocked()
                            }
                        }
                    }
                }
            } finally {
                if (!preprocessed.bitmap.isRecycled) {
                    preprocessed.bitmap.recycle()
                }
            }
        }
    }

    override fun recycle() {
        val inFlightApi: TessApi?
        synchronized(stateLock) {
            if (recycled) return
            recycled = true
            inFlightApi = activeApi
        }

        if (mutex.tryLock()) {
            try {
                releaseActiveApiLocked()
            } finally {
                mutex.unlock()
            }
        } else {
            // Recognition is currently executing; request stop and let its finally block recycle.
            runCatching { inFlightApi?.stop() }
        }
    }

    private fun ensureInitializedApiLocked(dataPath: String, language: String): TessApi? {
        val existing = synchronized(stateLock) { activeApi }
        if (existing != null && initializedLanguage == language) {
            return existing
        }

        val api = existing ?: try {
            tessApiFactory().also { created ->
                synchronized(stateLock) { activeApi = created }
            }
        } catch (_: Throwable) {
            return null
        }

        val ok = try {
            api.init(dataPath, language)
        } catch (_: Throwable) {
            false
        }

        if (!ok) {
            releaseActiveApiLocked()
            return null
        }
        initializedLanguage = language
        return api
    }

    private fun releaseActiveApiLocked() {
        val api = synchronized(stateLock) {
            val current = activeApi
            activeApi = null
            initializedLanguage = null
            current
        }
        if (api != null) {
            runCatching { api.recycle() }
        }
    }

    private fun elapsedSince(startMs: Long): Long =
        (clockMs() - startMs).coerceAtLeast(0L)

    private fun failureResult(
        language: String,
        startMs: Long,
        message: String,
        wasInverted: Boolean = false,
    ): OcrResult = OcrResult(
        text = "",
        language = language,
        elapsedMs = elapsedSince(startMs),
        wasInverted = wasInverted,
        error = message,
    )
}
