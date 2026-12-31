package com.seton.app.ui

import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.seton.app.R
import com.seton.app.core.NoteDetail
import com.seton.app.core.NoteRepository
import com.seton.app.core.SaveNoteInput
import com.seton.app.core.SetonCoreException
import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Edits one note. There is no save button: it saves on leaving and when the app is hidden. */
class EditorViewModel(
    private val repository: NoteRepository,
    savedState: SavedStateHandle,
) : ViewModel() {
    enum class Phase { Loading, LoadFailed, Editing, Closed }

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
    var body by mutableStateOf("")
    @get:StringRes
    var error by mutableStateOf<Int?>(null)
        private set

    val exists: Boolean get() = saved != null

    /** Clearing all the text is not a save: the stored note stays until it is deleted. */
    val hasUnsavedText: Boolean
        get() = phase == Phase.Editing && body.isNotBlank() && body.trim() != saved?.body

    init {
        viewModelScope.launch {
            try {
                val note = repository.getNote(noteId)
                saved = note
                body = note.body
                phase = Phase.Editing
            } catch (e: SetonCoreException) {
                val isNew = openedId == null && e is SetonCoreException.NotFound
                phase = if (isNew) Phase.Editing else Phase.LoadFailed
            }
        }
    }

    fun save() {
        viewModelScope.launch { persist() }
    }

    fun saveAndClose() {
        viewModelScope.launch { if (persist()) phase = Phase.Closed }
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
        if (hasUnsavedText) {
            val contexts = saved?.contexts.orEmpty().map { it.content }
            saved = repository.saveNote(SaveNoteInput(noteId, body, contexts))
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
                } catch (_: SetonCoreException) {
                    error = failure
                    false
                }
            }
        }

    companion object {
        val Factory = viewModelFactory {
            initializer { EditorViewModel(container.notes, createSavedStateHandle()) }
        }
    }
}
