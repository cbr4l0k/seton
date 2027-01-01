package com.seton.app.ui.search

import androidx.lifecycle.SavedStateHandle
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.seton.app.core.LocalCoreBridge
import com.seton.app.core.NoteRepository
import com.seton.app.core.NoteSearchResult
import com.seton.app.core.SaveNoteInput
import com.seton.app.core.SetonCoreBridge
import com.seton.app.core.SetonCoreClient
import com.seton.app.core.SetonCoreException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class SearchViewModelTest {
    @get:Rule val filesDir = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()
    private val searches = mutableListOf<Pair<String, List<String>>>()
    private val cancelled = mutableListOf<String>()

    /** "slow" never comes back and "broken" fails. */
    private val core = SetonCoreClient(
        factory = {
            val local = LocalCoreBridge.open(it)
            object : SetonCoreBridge by local {
                override suspend fun searchNotes(query: String, tags: List<String>): List<NoteSearchResult> {
                    searches += query to tags
                    if (query == "broken") throw SetonCoreException.Internal("broken")
                    if (query == "slow") try { awaitCancellation() } finally { cancelled += query }
                    return local.searchNotes(query, tags)
                }
            }
        },
        dispatcher = dispatcher,
    ) { filesDir.root }
    private val notes = NoteRepository(core)

    @Before fun setUp() = Dispatchers.setMain(dispatcher)

    @After fun tearDown() = Dispatchers.resetMain()

    private fun TestScope.open(saved: SavedStateHandle = SavedStateHandle()): SearchViewModel {
        val model = SearchViewModel(notes, saved)
        backgroundScope.launch { model.state.collect {} }
        runCurrent()
        return model
    }

    private val SearchViewModel.found get() =
        (state.value as SearchUiState.Loaded).results.map { it.preview.text }

    @Test
    fun onlyTheLastOfAFewQuickKeysIsSearched() = runTest(dispatcher) {
        notes.saveNote(SaveNoteInput(body = "Café 🚀"))
        val model = open()
        for (typed in listOf("c", "ca", "caf")) {
            model.search(typed)
            assertEquals(typed, model.query)
            advanceTimeBy(SearchViewModel.DEBOUNCE_MS / 2)
        }
        assertEquals(emptyList<Any>(), searches)
        advanceTimeBy(SearchViewModel.DEBOUNCE_MS)
        runCurrent()
        assertEquals(listOf("caf" to emptyList<String>()), searches)
        assertEquals(listOf("Café 🚀"), model.found)
    }

    @Test
    fun aNewSearchCancelsTheOneRunning() = runTest(dispatcher) {
        notes.saveNote(SaveNoteInput(body = "fast"))
        val model = open()
        model.search("slow")
        advanceTimeBy(SearchViewModel.DEBOUNCE_MS + 1)
        assertEquals(emptyList<String>(), cancelled)
        model.search("fast")
        advanceTimeBy(SearchViewModel.DEBOUNCE_MS + 1)
        assertEquals(listOf("slow"), cancelled)
        assertEquals(listOf("fast"), model.found)
    }

    @Test
    fun clearingAndTagsDoNotWait() = runTest(dispatcher) {
        val model = open()
        model.search("a")
        model.toggleTag("One")
        runCurrent()
        assertEquals(listOf("a" to listOf("One")), searches)
        model.toggleTag("one")
        runCurrent()
        assertEquals("a" to emptyList<String>(), searches.last())
        model.search("")
        runCurrent()
        assertEquals(true, (model.state.value as SearchUiState.Loaded).isIdle)
        assertEquals(2, searches.size)
    }

    @Test
    fun resultsFollowChangesToNotes() = runTest(dispatcher) {
        val model = open()
        model.search("later")
        advanceTimeBy(SearchViewModel.DEBOUNCE_MS + 1)
        assertEquals(emptyList<String>(), model.found)
        val note = notes.saveNote(SaveNoteInput(body = "later"))
        runCurrent()
        assertEquals(listOf("later"), model.found)
        notes.deleteNote(note.id)
        runCurrent()
        assertEquals(emptyList<String>(), model.found)
    }

    @Test
    fun aFailureIsShownAndTheNextSearchRecovers() = runTest(dispatcher) {
        val model = open()
        model.search("broken")
        advanceTimeBy(SearchViewModel.DEBOUNCE_MS + 1)
        assertEquals(SearchUiState.Failed, model.state.value)
        model.search("fine")
        advanceTimeBy(SearchViewModel.DEBOUNCE_MS + 1)
        assertEquals(emptyList<String>(), model.found)
    }

    @Test
    fun theSearchSurvivesTheProcess() = runTest(dispatcher) {
        val saved = SavedStateHandle()
        open(saved).run {
            search("word")
            toggleTag("tag")
        }
        val restored = open(SavedStateHandle(saved.keys().associateWith { saved.get<Any>(it) }))
        assertEquals("word", restored.query)
        assertEquals(listOf("tag"), restored.tags.value)
        assertEquals("word" to listOf("tag"), searches.last())
    }
}
