package com.seton.app.ui.calendar

import android.icu.text.DateTimePatternGenerator
import android.text.format.DateFormat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.seton.app.R
import com.seton.app.core.DayNotes
import com.seton.app.ui.Message
import com.seton.app.ui.feed.NoteCard
import com.seton.app.ui.feed.currentTime
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Date
import java.util.Locale

@Composable
fun CalendarScreen(
    onOpenNote: (String) -> Unit,
    viewModel: CalendarViewModel = viewModel(factory = CalendarViewModel.Factory),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val month by viewModel.month.collectAsStateWithLifecycle()
    val selected by viewModel.selected.collectAsStateWithLifecycle()
    val now by currentTime(Unit)
    val today = now.atZone(ZoneId.systemDefault()).toLocalDate()

    Scaffold(
        topBar = {
            MonthBar(
                month,
                canShowToday = selected != today || month != YearMonth.from(today),
                onToday = viewModel::showToday,
                onPrevious = viewModel::showPreviousMonth,
                onNext = viewModel::showNextMonth,
            )
        },
    ) { insets ->
        when (val current = state) {
            CalendarUiState.Loading -> Unit
            CalendarUiState.Failed -> Message(stringResource(R.string.notes_failed), insets)
            is CalendarUiState.Loaded -> {
                val direction = LocalLayoutDirection.current
                LazyColumn(
                    Modifier.fillMaxSize().padding(top = insets.calculateTopPadding()),
                    contentPadding = PaddingValues(
                        start = insets.calculateStartPadding(direction) + 16.dp,
                        end = insets.calculateEndPadding(direction) + 16.dp,
                        bottom = insets.calculateBottomPadding() + 16.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    item(key = "month") {
                        // Null while a month that was just opened is still being counted.
                        val counts = current.counts.takeIf { current.countedMonth == month }
                        MonthDensity(month, counts, selected, today, onSelect = viewModel::select)
                    }
                    dayNotes(current.day, onOpenNote)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MonthBar(
    month: YearMonth,
    canShowToday: Boolean,
    onToday: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
) {
    val locale = currentLocale()
    val format = remember(locale) {
        DateTimeFormatter.ofPattern(DateTimePatternGenerator.getInstance(locale).getBestPattern("yLLLL"), locale)
    }
    TopAppBar(
        title = {
            Text(
                format.format(month),
                Modifier.semantics {
                    heading()
                    liveRegion = LiveRegionMode.Polite
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        actions = {
            TextButton(onToday, enabled = canShowToday) { Text(stringResource(R.string.calendar_today)) }
            IconButton(onPrevious) {
                Icon(painterResource(R.drawable.ic_previous), stringResource(R.string.calendar_previous))
            }
            IconButton(onNext) {
                Icon(painterResource(R.drawable.ic_next), stringResource(R.string.calendar_next))
            }
        },
    )
}

/** What was written on [day], under its date. */
private fun LazyListScope.dayNotes(day: DayNotes, onOpenNote: (String) -> Unit) {
    item(key = "day") { DayHeader(day) }
    if (day.notes.isEmpty()) {
        item(key = "empty") {
            Message(
                stringResource(R.string.calendar_empty_body),
                PaddingValues(),
                title = stringResource(R.string.calendar_empty_title),
            )
        }
    }
    items(day.notes, key = { it.id }) { note ->
        // The day is already given, so the time of day says more than "2 days ago".
        val time = DateFormat.getTimeFormat(LocalContext.current).format(Date.from(note.createdAt))
        NoteCard(note, time, onOpen = { onOpenNote(note.id) }, onMarkReviewed = null)
    }
}

@Composable
private fun DayHeader(day: DayNotes) {
    Column(Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 4.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(
                fullDate(day.date),
                Modifier.weight(1f).alignByBaseline().semantics { heading() },
                style = MaterialTheme.typography.titleMedium,
            )
            if (day.total > 0) {
                Text(
                    pluralStringResource(R.plurals.note_count, day.total, day.total),
                    Modifier.alignByBaseline(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (day.total > day.notes.size) {
            Text(
                stringResource(R.string.calendar_cut, day.notes.size, day.total),
                Modifier.padding(top = 4.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** "Friday, January 1, 2027" */
@Composable
internal fun fullDate(date: LocalDate): String {
    val locale = currentLocale()
    return remember(locale) { DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL).withLocale(locale) }.format(date)
}

@Composable
internal fun currentLocale(): Locale = LocalConfiguration.current.locales[0]
