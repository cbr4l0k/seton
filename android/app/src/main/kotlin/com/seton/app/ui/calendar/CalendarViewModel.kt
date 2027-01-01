package com.seton.app.ui.calendar

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.seton.app.core.DayNotes
import com.seton.app.core.NoteRepository
import com.seton.app.core.SetonCoreException
import com.seton.app.ui.container
import java.time.LocalDate
import java.time.YearMonth
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn

sealed interface CalendarUiState {
    data object Loading : CalendarUiState
    data object Failed : CalendarUiState

    /** [countedMonth] and [day] trail the month and day chosen while loading. */
    data class Loaded(
        val countedMonth: YearMonth,
        val counts: Map<LocalDate, Int>,
        val day: DayNotes,
    ) : CalendarUiState
}

@OptIn(ExperimentalCoroutinesApi::class)
class CalendarViewModel(
    private val repository: NoteRepository,
    private val savedState: SavedStateHandle,
    private val today: () -> LocalDate = LocalDate::now,
) : ViewModel() {
    /** The day whose notes are listed. Changing the month leaves it alone. */
    val selected: StateFlow<LocalDate> = savedState.getStateFlow(SELECTED, today())

    val month: StateFlow<YearMonth> = savedState.getStateFlow(MONTH, YearMonth.from(selected.value))

    val state: StateFlow<CalendarUiState> =
        combine(
            month.load { it to repository.countNotesByDay(it.atDay(1), it.atEndOfMonth()) },
            selected.load { repository.listNotesOnDay(it) },
        ) { month, day ->
            if (month == null || day == null) {
                CalendarUiState.Failed
            } else {
                CalendarUiState.Loaded(month.first, month.second, day)
            }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CalendarUiState.Loading)

    fun select(date: LocalDate) {
        savedState[SELECTED] = date
    }

    fun showPreviousMonth() {
        savedState[MONTH] = month.value.minusMonths(1)
    }

    fun showNextMonth() {
        savedState[MONTH] = month.value.plusMonths(1)
    }

    fun showToday() {
        val date = today()
        savedState[SELECTED] = date
        savedState[MONTH] = YearMonth.from(date)
    }

    /** Reads again when this or any note changes. Null if the read fails. */
    private fun <K, T : Any> Flow<K>.load(read: suspend (K) -> T): Flow<T?> =
        combine(repository.changes) { key, _ -> key }.mapLatest { key ->
            try {
                read(key)
            } catch (_: SetonCoreException) {
                null
            }
        }

    companion object {
        private const val SELECTED = "selected"
        private const val MONTH = "month"

        val Factory = viewModelFactory {
            initializer { CalendarViewModel(container.notes, createSavedStateHandle()) }
        }
    }
}
