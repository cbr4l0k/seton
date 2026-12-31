package com.seton.app.ui.feed

import androidx.annotation.StringRes
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.seton.app.R
import com.seton.app.core.NoteRepository
import com.seton.app.core.RecentNote
import com.seton.app.core.SetonCoreException
import com.seton.app.ui.container
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class FeedFilter(@param:StringRes val label: Int) {
    Recent(R.string.filter_recent),
    Unreviewed(R.string.filter_unreviewed),
}

sealed interface FeedUiState {
    data object Loading : FeedUiState
    data object Failed : FeedUiState
    data class Loaded(
        /** The filter [notes] were loaded for. It trails the selected one while loading. */
        val filter: FeedFilter,
        val notes: List<RecentNote>,
        val unreviewedCount: Int,
        val hasMore: Boolean,
    ) : FeedUiState
}

/** What just happened, for the snackbar. */
sealed interface FeedNotice {
    data class Reviewed(val noteId: String) : FeedNotice
    data class Deleted(val noteId: String) : FeedNotice
    data class Failed(@param:StringRes val message: Int) : FeedNotice
}

@OptIn(ExperimentalCoroutinesApi::class)
class FeedViewModel(
    private val repository: NoteRepository,
    private val savedState: SavedStateHandle,
) : ViewModel() {
    private data class Query(val filter: FeedFilter, val limit: Int = PAGE_SIZE)

    /** Follows the tap at once, while [state] waits for the notes. */
    val filter: StateFlow<FeedFilter> = savedState.getStateFlow(FILTER, FeedFilter.Recent)

    private val query = MutableStateFlow(Query(filter.value))

    /**
     * Notes deleted here. The core can't restore a deleted note, so the delete
     * reaches it only once the chance to undo has passed.
     */
    private val hidden = MutableStateFlow(emptySet<String>())

    private val _notice = MutableStateFlow<FeedNotice?>(null)
    val notice = _notice.asStateFlow()

    val state: StateFlow<FeedUiState> =
        combine(query, repository.changes) { query, _ -> query }
            .mapLatest(::load)
            .combine(hidden) { state, hidden -> state.without(hidden) }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), FeedUiState.Loading)

    fun select(filter: FeedFilter) {
        if (filter == this.filter.value) return
        savedState[FILTER] = filter
        query.value = Query(filter)
    }

    fun loadMore() {
        val loaded = state.value as? FeedUiState.Loaded ?: return
        query.update {
            // Ask again only once the previous page has arrived.
            if (loaded.hasMore && loaded.filter == it.filter && loaded.notes.size > it.limit - PAGE_SIZE) {
                it.copy(limit = it.limit + PAGE_SIZE)
            } else {
                it
            }
        }
    }

    fun markReviewed(noteId: String) {
        dismissNotice()
        write(R.string.review_failed) {
            repository.setReviewed(noteId, true)
            _notice.value = FeedNotice.Reviewed(noteId)
        }
    }

    fun delete(noteId: String) {
        dismissNotice()
        hidden.update { it + noteId }
        _notice.value = FeedNotice.Deleted(noteId)
    }

    fun undo() {
        val undone = _notice.value
        _notice.value = null
        when (undone) {
            is FeedNotice.Deleted -> hidden.update { it - undone.noteId }
            is FeedNotice.Reviewed ->
                write(R.string.review_failed) { repository.setReviewed(undone.noteId, false) }
            is FeedNotice.Failed, null -> Unit
        }
    }

    /** Ends the chance to undo, so a pending delete becomes final. */
    fun dismissNotice() {
        val dismissed = _notice.value
        _notice.value = null
        if (dismissed is FeedNotice.Deleted) {
            write(R.string.editor_delete_failed, onFailure = { hidden.update { it - dismissed.noteId } }) {
                repository.deleteNote(dismissed.noteId)
            }
        }
    }

    private suspend fun load(query: Query): FeedUiState =
        try {
            when (query.filter) {
                FeedFilter.Recent -> {
                    val notes = repository.listRecentNotes(query.limit)
                    val unreviewed = repository.listUnreviewedNotes(limit = 0).total
                    FeedUiState.Loaded(query.filter, notes, unreviewed, notes.size >= query.limit)
                }
                FeedFilter.Unreviewed -> {
                    val page = repository.listUnreviewedNotes(query.limit)
                    FeedUiState.Loaded(
                        query.filter, page.notes, page.total, page.notes.size < page.total,
                    )
                }
            }
        } catch (_: SetonCoreException) {
            FeedUiState.Failed
        }

    private fun FeedUiState.without(hidden: Set<String>): FeedUiState {
        if (this !is FeedUiState.Loaded) return this
        val (gone, kept) = notes.partition { it.id in hidden }
        return copy(notes = kept, unreviewedCount = unreviewedCount - gone.count { !it.reviewed })
    }

    /** Closing the screen doesn't interrupt a write. */
    private fun write(
        @StringRes failure: Int,
        onFailure: () -> Unit = {},
        block: suspend () -> Unit,
    ) {
        viewModelScope.launch {
            withContext(NonCancellable) {
                try {
                    block()
                } catch (_: SetonCoreException) {
                    onFailure()
                    _notice.value = FeedNotice.Failed(failure)
                }
            }
        }
    }

    companion object {
        internal const val PAGE_SIZE = 50
        private const val FILTER = "filter"

        val Factory = viewModelFactory {
            initializer { FeedViewModel(container.notes, createSavedStateHandle()) }
        }
    }
}
