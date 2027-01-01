package com.seton.app.ui.capture

import android.content.Context
import android.widget.Toast
import com.seton.app.R
import com.seton.app.SetonApplication
import com.seton.app.core.ContextContent
import com.seton.app.core.SaveNoteInput
import com.seton.app.core.SetonCoreException
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Stores the note with the [kept] items, the attached [tags] and any `#tags` in
 * [body], and confirms it with a toast. Returns false if nothing was stored.
 *
 * This is the only place a capture reaches storage. Once the user has tapped
 * Save, closing the sheet doesn't interrupt it.
 */
internal suspend fun saveCapture(
    context: Context,
    noteId: String,
    body: String,
    kept: List<CaptureItem>,
    tags: List<String>,
): Boolean = withContext(NonCancellable + Dispatchers.IO) {
    val app = context.applicationContext as SetonApplication
    val written = mutableListOf<File>()
    try {
        // seton-core only accepts managed images from this directory (AppPaths::from_root).
        val directory = File(app.filesDir, "capture-contexts/images")
        val contexts = mergeDocumentAndOcrSources(kept.mapNotNull { item ->
            when (item) {
                is CaptureItem.Reference -> item.content
                is CaptureItem.Reading -> null
                is CaptureItem.Picture -> {
                    directory.mkdirs()
                    val name = UUID.randomUUID().toString()
                    try {
                        written += item.image.writeTo(directory, name)
                    } catch (e: IOException) {
                        // A full disk can leave half an image behind.
                        directory.listFiles { file -> file.nameWithoutExtension == name }
                            ?.forEach(File::delete)
                        throw e
                    }
                    ContextContent.Image(written.last().path)
                }
            }
        })
        val notes = app.container.notes
        val labels = (tags + notes.inlineTags(body)).distinctBy { it.lowercase() }
        notes.saveNote(SaveNoteInput(noteId, body, contexts + labels.map(ContextContent::Tag)))
        withContext(Dispatchers.Main) {
            Toast.makeText(app, R.string.capture_saved, Toast.LENGTH_SHORT).show()
        }
        true
    } catch (e: Exception) {
        if (e !is SetonCoreException && e !is IOException) throw e
        written.forEach(File::delete)
        false
    }
}

/**
 * When a document source (with a URI and no inline selection) is saved alongside
 * an OCR quote (no URI, no media metadata), combine them into one source context
 * instead of storing two fragmented rows.
 */
internal fun mergeDocumentAndOcrSources(contexts: List<ContextContent>): List<ContextContent> {
    val docIndex = contexts.indexOfFirst {
        it is ContextContent.Source && it.uri != null && it.quote == null && it.mediaPositionMs == null
    }
    val ocrIndex = contexts.indexOfFirst {
        it is ContextContent.Source && it.uri == null && !it.quote.isNullOrBlank() && it.mediaPositionMs == null
    }
    if (docIndex < 0 || ocrIndex < 0 || docIndex == ocrIndex) return contexts
    val doc = contexts[docIndex] as ContextContent.Source
    val ocr = contexts[ocrIndex] as ContextContent.Source
    return contexts.mapIndexedNotNull { index, item ->
        when (index) {
            docIndex -> doc.copy(quote = ocr.quote)
            ocrIndex -> null
            else -> item
        }
    }
}
