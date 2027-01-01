package com.seton.app.ui.calendar

import androidx.lifecycle.SavedStateHandle
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.seton.app.core.DayNotes
import com.seton.app.core.LocalCoreBridge
import com.seton.app.core.NoteRepository
import com.seton.app.core.SaveNoteInput
import com.seton.app.core.SetonCoreBridge
import com.seton.app.core.SetonCoreClient
import com.seton.app.core.SetonCoreException
import java.time.LocalDate
import java.time.YearMonth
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
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class CalendarViewModelTest {
    @get:Rule val filesDir = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()
    private val counted = mutableListOf<Pair<LocalDate, LocalDate>>()
    private var broken: LocalDate? = null
    private var today = LocalDate.of(2024, 1, 31)

    private val core = SetonCoreClient(
        factory = {
            val local = LocalCoreBridge.open(it)
            object : SetonCoreBridge by local {
                override suspend fun countNotesByDay(from: LocalDate, to: LocalDate): Map<LocalDate, Int> {
                    counted += from to to
                    return local.countNotesByDay(from, to)
                }

                override suspend fun listNotesOnDay(date: LocalDate): DayNotes {
                    if (date == broken) throw SetonCoreException.Internal("broken")
                    return local.listNotesOnDay(date)
                }
            }
        },
        dispatcher = dispatcher,
    ) { filesDir.root }
    private val notes = NoteRepository(core)

    @Before fun setUp() = Dispatchers.setMain(dispatcher)

    @After fun tearDown() = Dispatchers.resetMain()

    private fun TestScope.open(saved: SavedStateHandle = SavedStateHandle()): CalendarViewModel {
        val model = CalendarViewModel(notes, saved) { today }
        backgroundScope.launch { model.state.collect {} }
        runCurrent()
        return model
    }

    private val CalendarViewModel.loaded get() = state.value as CalendarUiState.Loaded

    @Test
    fun monthsChangeAroundLeapDaysAndYearsWithoutMovingTheSelection() = runTest(dispatcher) {
        val model = open()
        assertEquals(today, model.selected.value)
        model.showNextMonth()
        runCurrent()
        assertEquals(YearMonth.of(2024, 2), model.loaded.countedMonth)
        assertEquals(LocalDate.of(2024, 2, 1) to LocalDate.of(2024, 2, 29), counted.last())

        model.showPreviousMonth()
        model.showPreviousMonth()
        runCurrent()
        assertEquals(LocalDate.of(2023, 12, 1) to LocalDate.of(2023, 12, 31), counted.last())
        assertEquals(today, model.loaded.day.date)
    }

    @Test
    fun todayIsReadWhenAskedFor() = runTest(dispatcher) {
        val model = open()
        model.showPreviousMonth()
        model.select(LocalDate.of(2023, 12, 5))
        today = LocalDate.of(2024, 2, 1) // Midnight passes.
        model.showToday()
        runCurrent()
        assertEquals(YearMonth.of(2024, 2), model.loaded.countedMonth)
        assertEquals(today, model.loaded.day.date)
    }

    @Test
    fun countsAndNotesFollowChanges() = runTest(dispatcher) {
        today = LocalDate.now()
        val model = open()
        assertEquals(emptyMap<LocalDate, Int>(), model.loaded.counts)
        val note = notes.saveNote(SaveNoteInput(body = "New"))
        runCurrent()
        assertEquals(mapOf(today to 1), model.loaded.counts)
        assertEquals(listOf(note.id), model.loaded.day.notes.map { it.id })
        notes.deleteNote(note.id)
        runCurrent()
        assertEquals(emptyMap<LocalDate, Int>(), model.loaded.counts)
        assertEquals(0, model.loaded.day.total)
    }

    @Test
    fun aFailureIsShownAndAnotherDayRecovers() = runTest(dispatcher) {
        broken = LocalDate.of(2024, 1, 2)
        val model = open()
        model.select(broken!!)
        runCurrent()
        assertEquals(CalendarUiState.Failed, model.state.value)
        model.showToday()
        runCurrent()
        assertEquals(today, model.loaded.day.date)
    }

    @Test
    fun theMonthAndDaySurviveTheProcess() = runTest(dispatcher) {
        val saved = SavedStateHandle()
        open(saved).run {
            select(LocalDate.of(2024, 1, 5))
            showNextMonth()
        }
        val restored = open(SavedStateHandle(saved.keys().associateWith { saved.get<Any>(it) }))
        assertEquals(LocalDate.of(2024, 1, 5), restored.selected.value)
        assertEquals(YearMonth.of(2024, 2), restored.month.value)
    }
}
