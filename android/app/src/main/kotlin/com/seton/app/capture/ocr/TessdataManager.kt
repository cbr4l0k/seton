package com.seton.app.capture.ocr

import android.content.ContentResolver
import android.content.Context
import android.content.res.AssetManager
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Manages offline Tesseract `.traineddata` files in app-private storage (`filesDir/tessdata/`).
 *
 * Bundled language models (such as `eng.traineddata` from `tessdata_fast`) are copied lazily from
 * APK assets on first use. Users can also import additional `.traineddata` files offline via
 * Android's Storage Access Framework (SAF) with zero network access.
 */
class TessdataManager(
    private val filesDir: File,
    private val assetOpener: (assetPath: String) -> InputStream,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    constructor(
        context: Context,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(
        filesDir = context.filesDir,
        assetOpener = { path -> context.assets.open(path) },
        ioDispatcher = ioDispatcher,
    )

    constructor(
        filesDir: File,
        assets: AssetManager,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(
        filesDir = filesDir,
        assetOpener = { path -> assets.open(path) },
        ioDispatcher = ioDispatcher,
    )

    private val writeMutex = Mutex()

    /**
     * Root directory passed to `TessBaseAPI.init(dataPath, language)`.
     * Tesseract expects `<dataPath>/tessdata/<lang>.traineddata`.
     */
    val dataPath: File
        get() = filesDir

    /** Directory holding extracted and user-imported `*.traineddata` files. */
    val tessdataDir: File
        get() = File(filesDir, TESSDATA_DIR_NAME)

    /**
     * Ensures every language in [languageSpec] (e.g. `"eng"` or `"eng+deu"`) is present in
     * [tessdataDir]. Missing bundled languages are lazily copied from `assets/tessdata/`.
     *
     * @throws IllegalArgumentException if [languageSpec] contains an invalid language code.
     * @throws FileNotFoundException if a requested language is neither installed nor bundled.
     */
    suspend fun ensureLanguagesAvailable(languageSpec: String = DEFAULT_LANGUAGE): File =
        withContext(ioDispatcher) {
            val languages = parseLanguageSpec(languageSpec)
            writeMutex.withLock {
                if (!tessdataDir.exists() && !tessdataDir.mkdirs()) {
                    throw IOException("Failed to create tessdata directory: ${tessdataDir.absolutePath}")
                }
                for (lang in languages) {
                    val target = traineddataFile(lang)
                    if (target.isFile && target.length() > 0L) continue
                    copyFromAssetsLocked(lang, target)
                }
            }
            dataPath
        }

    /**
     * Returns all language codes currently installed in [tessdataDir] (non-empty `.traineddata`
     * files), sorted alphabetically.
     */
    suspend fun installedLanguages(): List<String> = withContext(ioDispatcher) {
        val dir = tessdataDir
        if (!dir.isDirectory) return@withContext emptyList()
        dir.listFiles()
            .orEmpty()
            .asSequence()
            .filter { it.isFile && it.length() > 0L && it.name.endsWith(TRAINEDDATA_SUFFIX) }
            .map { it.name.removeSuffix(TRAINEDDATA_SUFFIX) }
            .filter { isValidLanguageCode(it) }
            .sorted()
            .toList()
    }

    /**
     * Offline SAF import hook: copies a user-selected `.traineddata` document [uri] into
     * app-private [tessdataDir].
     *
     * If [language] is omitted, the language code is inferred from the document's display name
     * (e.g. `deu.traineddata` -> `"deu"`).
     *
     * @return the imported language code.
     */
    suspend fun importLanguageFromUri(
        contentResolver: ContentResolver,
        uri: Uri,
        language: String? = null,
    ): String {
        val resolvedLanguage = language?.trim()
            ?: inferLanguageFromUri(contentResolver, uri)
            ?: throw IllegalArgumentException(
                "Could not infer language code from URI; provide an explicit language code."
            )
        importLanguage(resolvedLanguage) {
            contentResolver.openInputStream(uri)
        }
        return resolvedLanguage
    }

    /**
     * Imports a `.traineddata` stream into [tessdataDir] under [language] using an atomic
     * temp-file rename so partial writes never corrupt existing language data.
     */
    suspend fun importLanguage(
        language: String,
        openInputStream: () -> InputStream?,
    ): File = withContext(ioDispatcher) {
        require(isValidLanguageCode(language)) { "Invalid Tesseract language code: '$language'" }
        writeMutex.withLock {
            if (!tessdataDir.exists() && !tessdataDir.mkdirs()) {
                throw IOException("Failed to create tessdata directory: ${tessdataDir.absolutePath}")
            }
            val target = traineddataFile(language)
            val stream = openInputStream()
                ?: throw IOException("Unable to open input stream for language '$language'")
            stream.use { input ->
                writeAtomically(input, target)
            }
            target
        }
    }

    fun traineddataFile(language: String): File {
        require(isValidLanguageCode(language)) { "Invalid Tesseract language code: '$language'" }
        return File(tessdataDir, "$language$TRAINEDDATA_SUFFIX")
    }

    private fun copyFromAssetsLocked(language: String, target: File) {
        val assetPath = "$TESSDATA_DIR_NAME/$language$TRAINEDDATA_SUFFIX"
        val stream = try {
            assetOpener(assetPath)
        } catch (e: IOException) {
            throw FileNotFoundException(
                "Language '$language' is not installed in ${tessdataDir.absolutePath} " +
                    "and was not found in bundled assets ($assetPath)."
            ).apply { initCause(e) }
        }
        stream.use { input ->
            writeAtomically(input, target)
        }
    }

    private fun writeAtomically(input: InputStream, target: File) {
        val tempFile = File(target.parentFile, "${target.name}.tmp")
        try {
            var totalBytes = 0L
            tempFile.outputStream().use { output ->
                val buffer = ByteArray(COPY_BUFFER_BYTES)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read > 0) {
                        output.write(buffer, 0, read)
                        totalBytes += read
                    }
                }
                output.flush()
            }
            if (totalBytes == 0L) {
                throw IOException("Refusing to install empty traineddata file for ${target.name}")
            }
            if (target.exists() && !target.delete()) {
                throw IOException("Failed to replace existing file: ${target.absolutePath}")
            }
            if (!tempFile.renameTo(target)) {
                throw IOException(
                    "Failed to move ${tempFile.absolutePath} to ${target.absolutePath}"
                )
            }
        } catch (t: Throwable) {
            tempFile.delete()
            throw t
        }
    }

    private fun inferLanguageFromUri(contentResolver: ContentResolver, uri: Uri): String? {
        val displayName = try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    val col = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (col >= 0 && cursor.moveToFirst()) cursor.getString(col) else null
                }
        } catch (_: Exception) {
            null
        }
        val fileName = displayName?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')
            ?: return null
        if (!fileName.endsWith(TRAINEDDATA_SUFFIX)) return null
        val candidate = fileName.removeSuffix(TRAINEDDATA_SUFFIX)
        return candidate.takeIf { isValidLanguageCode(it) }
    }

    companion object {
        const val DEFAULT_LANGUAGE = "eng"
        const val TESSDATA_DIR_NAME = "tessdata"
        const val TRAINEDDATA_SUFFIX = ".traineddata"
        private const val COPY_BUFFER_BYTES = 16 * 1024

        private val LANGUAGE_CODE_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9_-]{0,31}$")

        fun isValidLanguageCode(language: String): Boolean =
            LANGUAGE_CODE_REGEX.matches(language)

        fun parseLanguageSpec(languageSpec: String): List<String> {
            val parts = languageSpec.split('+').map { it.trim() }
            require(parts.isNotEmpty() && parts.all { isValidLanguageCode(it) }) {
                "Invalid Tesseract language specification: '$languageSpec'"
            }
            return parts.distinct()
        }
    }
}
