package com.seton.app.ui.tags

import androidx.lifecycle.SavedStateHandle
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.seton.app.core.ContextContent
import com.seton.app.core.LocalCoreBridge
import com.seton.app.core.NoteRepository
import com.seton.app.core.SaveNoteInput
import com.seton.app.core.SetonCoreBridge
import com.seton.app.core.SetonCoreClient
import com.seton.app.core.SetonCoreException
import com.seton.app.core.StoredTag
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class TagsViewModelTest {
    @get:Rule val filesDir = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()
    private var broken = false
    private var hold: CompletableDeferred<Unit>? = null

    private val core = SetonCoreClient(
        factory = {
            val local = LocalCoreBridge.open(it)
            object : SetonCoreBridge by local {
                override suspend fun listTags(): List<StoredTag> {
                    failIfBroken()
                    return local.listTags()
                }

                override suspend fun renameTag(id: String, label: String) {
                    hold?.await()
                    failIfBroken()
                    local.renameTag(id, label)
                }

                override suspend fun deleteTag(id: String) {
                    failIfBroken()
                    local.deleteTag(id)
                }
            }
        },
        dispatcher = dispatcher,
    ) { filesDir.root }
    private val notes = NoteRepository(core)

    private fun failIfBroken() {
        if (broken) throw SetonCoreException.Internal("broken")
    }

    @Before fun setUp() = Dispatchers.setMain(dispatcher)

    @After fun tearDown() = Dispatchers.resetMain()

    private fun TestScope.open(saved: SavedStateHandle = SavedStateHandle()): TagsViewModel {
        val model = TagsViewModel(notes, saved)
        backgroundScope.launch { model.state.collect {} }
        runCurrent()
        return model
    }

    private suspend fun add(vararg tags: String) =
        notes.saveNote(SaveNoteInput(body = "body", contexts = tags.map(ContextContent::Tag)))

    private val TagsViewModel.loaded get() = state.value as TagsUiState.Loaded
    private val TagsViewModel.labels get() = loaded.tags.map { it.label }
    private fun TagsViewModel.tag(label: String) = loaded.tags.single { it.label == label }

    @Test
    fun sortsByUseThenNameAndByNameAlone() = runTest(dispatcher) {
        add("Zoo", "books", "água")
        add("Zoo", "apples")
        add("Zoo", "books")
        val model = open()
        assertEquals(listOf("Zoo", "books", "água", "apples"), model.labels)
        assertEquals(listOf(3L, 2L, 1L, 1L), model.loaded.tags.map { it.useCount })
        assertEquals("books", model.tag("Zoo").related.first())

        model.sortBy(TagSort.Alphabetical)
        runCurrent()
        // Accents and capitals don't send a tag to the end.
        assertEquals(listOf("água", "apples", "books", "Zoo"), model.labels)
    }

    @Test
    fun filtersIgnoringCaseAccentsAndTheHash() = runTest(dispatcher) {
        add("Cafés", "field notes", "decaf")
        val model = open()
        model.filter("#CAFE")
        runCurrent()
        assertEquals(listOf("Cafés"), model.labels)
        model.filter("caf")
        runCurrent()
        assertEquals(listOf("Cafés", "decaf"), model.labels)
        model.filter("zebra")
        runCurrent()
        assertEquals(emptyList<String>(), model.labels)
        assertEquals(false, model.loaded.isEmpty)
        model.filter(" ")
        runCurrent()
        assertEquals(3, model.labels.size)
    }

    @Test
    fun listsFollowChangesMadeElsewhere() = runTest(dispatcher) {
        val model = open()
        assertEquals(true, model.loaded.isEmpty)
        val note = add("new")
        runCurrent()
        assertEquals(1L, model.tag("new").useCount)
        notes.deleteNote(note.id)
        runCurrent()
        assertEquals(0L, model.tag("new").useCount)
    }

    @Test
    fun aTakenNameKeepsTheDialogOpenUntilItIsChanged() = runTest(dispatcher) {
        add("one", "two")
        val model = open()
        model.askToRename(model.tag("one"))
        model.rename("TWO")
        runCurrent()
        assertEquals(TagDialog.Problem.Duplicate, model.dialog?.problem)
        assertEquals(listOf("one", "two"), model.labels)

        model.clearProblem()
        assertNull(model.dialog!!.problem)
        model.rename("three")
        runCurrent()
        assertNull(model.dialog)
        assertEquals(listOf("three", "two"), model.labels)
        assertEquals(listOf("three"), model.tag("two").related)
    }

    @Test
    fun aFailedWriteCanBeTriedAgain() = runTest(dispatcher) {
        add("one")
        val model = open()
        broken = true
        model.askToRename(model.tag("one"))
        model.rename("two")
        runCurrent()
        assertEquals(TagDialog.Problem.Failed, model.dialog?.problem)
        model.askToDelete(model.tag("one"))
        model.delete()
        runCurrent()
        assertEquals(TagDialog.Problem.Failed, model.dialog?.problem)

        broken = false
        model.delete()
        runCurrent()
        assertNull(model.dialog)
        assertEquals(true, model.loaded.isEmpty)
    }

    @Test
    fun aLateFailureDoesNotReopenAClosedDialog() = runTest(dispatcher) {
        add("one", "two")
        val model = open()
        hold = CompletableDeferred()
        model.askToRename(model.tag("one"))
        model.rename("two")
        runCurrent()
        model.askToDelete(model.tag("two"))
        hold!!.complete(Unit)
        runCurrent()
        assertEquals(TagDialog(TagDialog.Kind.Delete, model.tag("two")), model.dialog)
    }

    @Test
    fun aFailedReadIsShown() = runTest(dispatcher) {
        broken = true
        assertEquals(TagsUiState.Failed, open().state.value)
    }

    @Test
    fun theFilterAndOrderSurviveTheProcess() = runTest(dispatcher) {
        add("books", "zoo", "apples")
        val saved = SavedStateHandle()
        open(saved).run {
            filter("oo")
            sortBy(TagSort.Alphabetical)
        }
        val restored = open(SavedStateHandle(saved.keys().associateWith { saved.get<Any>(it) }))
        assertEquals("oo", restored.query)
        assertEquals(TagSort.Alphabetical, restored.loaded.sort)
        assertEquals(listOf("books", "zoo"), restored.labels)
    }
}
