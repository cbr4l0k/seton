package com.seton.app.ui.editor

import android.net.Uri
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.seton.app.R
import com.seton.app.core.ContextContent
import com.seton.app.core.NoteDetail
import com.seton.app.core.NoteRepository
import com.seton.app.core.SaveNoteInput
import com.seton.app.core.SetonCoreException
import com.seton.app.ui.NOTE_ID
import com.seton.app.ui.container
import java.io.IOException
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Reads and edits one note. It saves on request, on leaving, and when the app
 * is hidden. [importImage] copies a picked image into managed storage and
 * returns its path.
 */
class EditorViewModel(
    private val repository: NoteRepository,
    private val savedState: SavedStateHandle,
    private val importImage: suspend (Uri) -> String,
) : ViewModel() {
    enum class Phase { Loading, LoadFailed, Open, Closed }

    private val openedId: String? = savedState[NOTE_ID]

    // A new note's ID is fixed up front and outlives process death, so saving
    // twice can never create two notes.
    private val noteId: String = openedId
        ?: savedState["newNoteId"]
        ?: UUID.randomUUID().toString().also { savedState["newNoteId"] = it }

    private var saved by mutableStateOf<NoteDetail?>(null)
    private val writes = Mutex()

    var phase by mutableStateOf(Phase.Loading)
        private set

    /** Notes open for reading; new ones open for writing. */
    var reading by mutableStateOf(savedState[READING] ?: (openedId != null))
        private set
    var body by mutableStateOf("")
    var contexts by mutableStateOf(emptyList<ContextContent>())
        private set
    @get:StringRes
    var error by mutableStateOf<Int?>(null)
        private set

    val exists: Boolean get() = saved != null
    val reviewed: Boolean get() = saved?.reviewedAt != null
    val updatedAt: Instant? get() = saved?.updatedAt

    /**
     * The core refuses a note with neither text nor a source. Clearing one out
     * is therefore not a save: the stored note stays until it is deleted.
     */
    val hasUnsavedChanges: Boolean
        get() = phase == Phase.Open &&
            (body.isNotBlank() || contexts.any { it !is ContextContent.Tag }) &&
            (body.trim() != saved?.body.orEmpty() || contexts != saved?.contents.orEmpty())

    private val loading = viewModelScope.launch {
        try {
            val note = repository.getNote(noteId)
            saved = note
            body = note.body
            contexts = note.contents
            phase = Phase.Open
        } catch (e: SetonCoreException) {
            val isNew = openedId == null && e is SetonCoreException.NotFound
            phase = if (isNew) Phase.Open else Phase.LoadFailed
        }
    }

    fun toggleReading() {
        reading = !reading
        savedState[READING] = reading
    }

    fun addTag(label: String) {
        val isNew = contexts.none { it is ContextContent.Tag && it.label.equals(label, ignoreCase = true) }
        if (isNew) contexts += ContextContent.Tag(label)
    }

    fun addLink(url: String) {
        contexts += ContextContent.Url(url)
    }

    fun addImages(images: List<Uri>) {
        viewModelScope.launch {
            // The picker can return to a process that is still reopening the note.
            loading.join()
            // As a write, so that closing the screen waits for the copy.
            val added = write(R.string.editor_image_failed) {
                images.forEach { contexts += ContextContent.Image(importImage(it)) }
            }
            if (added) persist()
        }
    }

    fun removeContext(index: Int) {
        contexts = contexts.filterIndexed { i, _ -> i != index }
    }

    fun restoreContext(index: Int, content: ContextContent) {
        contexts = contexts.toMutableList().apply { add(index.coerceAtMost(size), content) }
    }

    fun save() {
        viewModelScope.launch { persist() }
    }

    fun saveAndClose() {
        viewModelScope.launch { if (persist()) phase = Phase.Closed }
    }

    fun toggleReviewed() {
        val target = !reviewed
        viewModelScope.launch {
            // Saving an edit clears the review, so it has to come first.
            if (persist()) {
                write(R.string.review_failed) { saved = repository.setReviewed(noteId, target) }
            }
        }
    }

    fun delete() {
        viewModelScope.launch {
            write(R.string.editor_delete_failed) {
                repository.deleteNote(noteId)
                phase = Phase.Closed
            }
        }
    }

    private suspend fun persist() = write(R.string.editor_save_failed) {
        if (hasUnsavedChanges) {
            val sent = contexts
            val note = repository.saveNote(SaveNoteInput(noteId, body, sent))
            saved = note
            // Take the core's version, unless there have been changes meanwhile.
            if (contexts == sent) contexts = note.contents
        }
    }

    /** One write at a time, and closing the screen doesn't interrupt it. */
    private suspend fun write(@StringRes failure: Int, block: suspend () -> Unit): Boolean =
        withContext(NonCancellable) {
            writes.withLock {
                try {
                    block()
                    error = null
                    true
                } catch (e: Exception) {
                    if (e !is SetonCoreException && e !is IOException) throw e
                    error = failure
                    false
                }
            }
        }

    companion object {
        private const val READING = "reading"

        val Factory = viewModelFactory {
            initializer {
                val app = checkNotNull(this[APPLICATION_KEY])
                EditorViewModel(container.notes, createSavedStateHandle()) { app.importImage(it) }
            }
        }
    }
}

private val NoteDetail.contents: List<ContextContent> get() = contexts.map { it.content }
