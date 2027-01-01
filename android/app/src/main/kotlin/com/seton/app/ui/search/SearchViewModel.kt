package com.seton.app.ui.search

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
import com.seton.app.core.NoteSearchResult
import com.seton.app.core.SetonCoreException
import com.seton.app.ui.TAG
import com.seton.app.ui.container
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn

sealed interface SearchUiState {
    data object Loading : SearchUiState
    data object Failed : SearchUiState

    /** What was found for [query] and [tags], which trail the field and chips while loading. */
    data class Loaded(
        val query: String,
        val tags: List<String>,
        val results: List<NoteSearchResult>,
        /** Tags that would narrow this further, most used first. */
        val offeredTags: List<String>,
    ) : SearchUiState {
        val isIdle: Boolean get() = query.isBlank() && tags.isEmpty()
    }
}

@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
class SearchViewModel(
    private val repository: NoteRepository,
    private val savedState: SavedStateHandle,
) : ViewModel() {
    private data class Request(val query: String, val tags: List<String>, val typing: Boolean = false)

    /** Snapshot state, as a text field needs its value back in the same frame. */
    var query by mutableStateOf(savedState.get<String>(QUERY).orEmpty())
        private set

    val tags: StateFlow<List<String>> =
        savedState.getStateFlow(TAGS, listOfNotNull(savedState[TAG]))

    private val request = MutableStateFlow(Request(query, tags.value))

    val state: StateFlow<SearchUiState> =
        // Only typing waits. Clearing the field or tapping a tag takes effect at once.
        combine(request.debounce { if (it.typing) DEBOUNCE_MS else 0 }, repository.changes) { request, _ -> request }
            .mapLatest(::load)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SearchUiState.Loading)

    fun search(text: String) {
        if (text == query) return
        query = text
        savedState[QUERY] = text
        request.value = Request(text, tags.value, typing = text.isNotEmpty())
    }

    fun toggleTag(label: String) {
        val kept = tags.value.filterNot { it.equals(label, ignoreCase = true) }
        val toggled = if (kept.size < tags.value.size) kept else kept + label
        savedState[TAGS] = toggled
        request.value = Request(query, toggled)
    }

    private suspend fun load(request: Request): SearchUiState =
        try {
            if (request.query.isBlank() && request.tags.isEmpty()) {
                val known = repository.tagVocabulary().tags.associate { it.label to it.useCount }
                SearchUiState.Loaded(request.query, request.tags, emptyList(), known.mostUsed())
            } else {
                val results = repository.searchNotes(request.query, request.tags)
                val found = results.flatMap { it.tags }.groupingBy { it.text }.eachCount()
                SearchUiState.Loaded(request.query, request.tags, results, found.mostUsed())
            }
        } catch (_: SetonCoreException) {
            SearchUiState.Failed
        }

    private fun <N : Comparable<N>> Map<String, N>.mostUsed(): List<String> =
        entries.sortedWith(compareByDescending<Map.Entry<String, N>> { it.value }.thenBy { it.key.lowercase() })
            .take(MAX_OFFERED_TAGS)
            .map { it.key }

    companion object {
        internal const val DEBOUNCE_MS = 120L
        private const val MAX_OFFERED_TAGS = 20
        private const val QUERY = "query"
        private const val TAGS = "tags"

        val Factory = viewModelFactory {
            initializer { SearchViewModel(container.notes, createSavedStateHandle()) }
        }
    }
}
