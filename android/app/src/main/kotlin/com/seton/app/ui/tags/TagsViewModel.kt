package com.seton.app.ui.tags

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.seton.app.core.NoteRepository
import com.seton.app.core.SearchWords
import com.seton.app.core.SetonCoreException
import com.seton.app.core.StoredTag
import com.seton.app.ui.container
import java.text.Collator
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class TagSort { MostUsed, Alphabetical }

sealed interface TagsUiState {
    data object Loading : TagsUiState
    data object Failed : TagsUiState

    /** The tags that match [query], in the order of [sort]. */
    data class Loaded(
        val tags: List<StoredTag>,
        val query: String,
        val sort: TagSort,
        /** Whether there are no tags at all, rather than none that match. */
        val isEmpty: Boolean,
    ) : TagsUiState
}

/** The dialog open over the list. It stays open, with its [problem], until the change is stored. */
data class TagDialog(val kind: Kind, val tag: StoredTag, val problem: Problem? = null) {
    enum class Kind { Rename, Delete }
    enum class Problem { Duplicate, Failed }
}

@OptIn(ExperimentalCoroutinesApi::class)
class TagsViewModel(
    private val repository: NoteRepository,
    private val savedState: SavedStateHandle,
) : ViewModel() {
    /** Snapshot state, as a text field needs its value back in the same frame. */
    var query by mutableStateOf(savedState.get<String>(QUERY).orEmpty())
        private set

    var dialog by mutableStateOf<TagDialog?>(null)
        private set

    val sort: StateFlow<TagSort> = savedState.getStateFlow(SORT, TagSort.MostUsed)

    private var write: Job? = null

    /** Null if the tags couldn't be read. */
    private val stored = repository.changes.mapLatest {
        try {
            repository.listTags()
        } catch (_: SetonCoreException) {
            null
        }
    }

    val state: StateFlow<TagsUiState> =
        combine(stored, savedState.getStateFlow(QUERY, ""), sort) { tags, query, sort ->
            if (tags == null) {
                TagsUiState.Failed
            } else {
                TagsUiState.Loaded(tags.matching(query).sortedWith(sort.order()), query, sort, tags.isEmpty())
            }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TagsUiState.Loading)

    fun filter(text: String) {
        query = text
        savedState[QUERY] = text
    }

    fun sortBy(order: TagSort) {
        savedState[SORT] = order
    }

    fun askToRename(tag: StoredTag) {
        dialog = TagDialog(TagDialog.Kind.Rename, tag)
    }

    fun askToDelete(tag: StoredTag) {
        dialog = TagDialog(TagDialog.Kind.Delete, tag)
    }

    fun closeDialog() {
        dialog = null
    }

    /** The name has changed since it was refused. */
    fun clearProblem() {
        dialog = dialog?.copy(problem = null)
    }

    fun rename(label: String) = finish { repository.renameTag(it.id, label) }

    fun delete() = finish { repository.deleteTag(it.id) }

    private fun finish(change: suspend (StoredTag) -> Unit) {
        val open = dialog ?: return
        if (write?.isActive == true) return
        write = viewModelScope.launch {
            val problem = try {
                // Leaving the screen must not stop the other screens from hearing of the change.
                withContext(NonCancellable) { change(open.tag) }
                null
            } catch (_: SetonCoreException.Invalid) {
                // The dialog doesn't send a blank name, so it is taken.
                TagDialog.Problem.Duplicate
            } catch (_: SetonCoreException) {
                TagDialog.Problem.Failed
            }
            // It may have been closed meanwhile, and another one opened.
            if (dialog?.kind == open.kind && dialog?.tag == open.tag) {
                dialog = problem?.let { open.copy(problem = it) }
            }
        }
    }

    companion object {
        private const val QUERY = "query"
        private const val SORT = "sort"

        val Factory = viewModelFactory {
            initializer { TagsViewModel(container.notes, createSavedStateHandle()) }
        }
    }
}

/** Ignores case and accents, as search does, and a `#` in front. */
private fun List<StoredTag>.matching(query: String): List<StoredTag> {
    val wanted = SearchWords.fold(query.trim().trimStart('#'))
    return filter { wanted in SearchWords.fold(it.label) }
}

private fun TagSort.order(): Comparator<StoredTag> {
    val collator = Collator.getInstance()
    val byLabel = Comparator<StoredTag> { a, b -> collator.compare(a.label, b.label) }
    return when (this) {
        TagSort.MostUsed -> compareByDescending<StoredTag> { it.useCount }.then(byLabel)
        TagSort.Alphabetical -> byLabel
    }
}
