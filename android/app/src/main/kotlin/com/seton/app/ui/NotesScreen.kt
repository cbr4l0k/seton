package com.seton.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.seton.app.R
import com.seton.app.core.NoteRepository
import com.seton.app.core.RecentNote
import com.seton.app.core.SetonCoreException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

sealed interface NotesUiState {
    data object Loading : NotesUiState
    data object Failed : NotesUiState
    data class Loaded(val notes: List<RecentNote>) : NotesUiState
}

class NotesViewModel(repository: NoteRepository) : ViewModel() {
    val state: StateFlow<NotesUiState> = repository.recentNotes
        .map<_, NotesUiState> { NotesUiState.Loaded(it) }
        .catch { if (it is SetonCoreException) emit(NotesUiState.Failed) else throw it }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), NotesUiState.Loading)

    companion object {
        val Factory = viewModelFactory { initializer { NotesViewModel(container.notes) } }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NotesScreen(
    onNewNote: () -> Unit,
    onOpenNote: (String) -> Unit,
    viewModel: NotesViewModel = viewModel(factory = NotesViewModel.Factory),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    Scaffold(
        topBar = { TopAppBar(title = { Text(stringResource(R.string.notes_title)) }) },
        floatingActionButton = {
            Button(onClick = onNewNote, contentPadding = PaddingValues(24.dp, 16.dp)) {
                Text(stringResource(R.string.new_note))
            }
        },
    ) { insets ->
        when (val current = state) {
            NotesUiState.Loading -> Unit
            NotesUiState.Failed -> Message(stringResource(R.string.notes_failed), insets)
            is NotesUiState.Loaded ->
                if (current.notes.isEmpty()) {
                    Message(
                        stringResource(R.string.notes_empty_body),
                        insets,
                        title = stringResource(R.string.notes_empty_title),
                    )
                } else {
                    NoteList(current.notes, insets, onOpenNote)
                }
        }
    }
}

@Composable
private fun NoteList(notes: List<RecentNote>, insets: PaddingValues, onOpenNote: (String) -> Unit) {
    LazyColumn(
        Modifier.fillMaxSize().padding(top = insets.calculateTopPadding()),
        // Room to scroll the last note clear of the button.
        contentPadding = PaddingValues(bottom = insets.calculateBottomPadding() + 88.dp),
    ) {
        items(notes, key = { it.id }) { note ->
            NoteRow(note, Modifier.clickable { onOpenNote(note.id) })
            HorizontalDivider(Modifier.padding(horizontal = 16.dp))
        }
    }
}

@Composable
private fun NoteRow(note: RecentNote, modifier: Modifier = Modifier) {
    val date = remember(note.updatedAt) { formatDay(note.updatedAt) }
    Column(
        modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            note.preview.ifEmpty { stringResource(R.string.note_without_text) },
            style = MaterialTheme.typography.bodyLarge,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            (listOf(date) + note.tags).joinToString("  "),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun Message(text: String, insets: PaddingValues, title: String? = null) {
    Box(Modifier.fillMaxSize().padding(insets).padding(32.dp), Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            title?.let { Text(it, style = MaterialTheme.typography.titleLarge) }
            Text(
                text,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

private fun formatDay(instant: Instant): String =
    DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
        .withZone(ZoneId.systemDefault())
        .format(instant)
