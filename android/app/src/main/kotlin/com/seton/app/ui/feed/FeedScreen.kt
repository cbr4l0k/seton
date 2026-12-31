package com.seton.app.ui.feed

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
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Badge
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.seton.app.R
import com.seton.app.core.RecentNote
import com.seton.app.ui.Message
import java.time.Instant
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FeedScreen(
    onNewNote: () -> Unit,
    onOpenNote: (String) -> Unit,
    viewModel: FeedViewModel = viewModel(factory = FeedViewModel.Factory),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val loaded = state as? FeedUiState.Loaded
    val selected by viewModel.filter.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val listStates = FeedFilter.entries.associateWith { rememberLazyListState() }
    val listState = listStates.getValue(loaded?.filter ?: selected)
    val atTop by remember(listState) { derivedStateOf { listState.firstVisibleItemIndex == 0 } }

    NoticeEffect(viewModel, snackbar)
    LifecycleStartEffect(viewModel) { onStopOrDispose { viewModel.dismissNotice() } }

    Scaffold(
        topBar = {
            Column {
                TopAppBar(title = { Text(stringResource(R.string.notes_title)) })
                FilterBar(
                    selected = selected,
                    unreviewedCount = loaded?.unreviewedCount ?: 0,
                    onSelect = viewModel::select,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                )
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
        floatingActionButton = {
            val label = stringResource(R.string.new_note)
            ExtendedFloatingActionButton(
                text = { Text(label) },
                // The button hides its text from accessibility, so the icon carries the label.
                icon = { Icon(painterResource(R.drawable.ic_add), label) },
                onClick = onNewNote,
                expanded = atTop,
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
            )
        },
    ) { insets ->
        when (val current = state) {
            FeedUiState.Loading -> Unit
            FeedUiState.Failed -> Message(stringResource(R.string.notes_failed), insets)
            is FeedUiState.Loaded ->
                if (current.notes.isEmpty()) {
                    EmptyFeed(current.filter, insets)
                } else {
                    NoteList(
                        current.notes,
                        listState,
                        insets,
                        onOpenNote = onOpenNote,
                        onMarkReviewed = viewModel::markReviewed,
                        onDelete = viewModel::delete,
                        onNearEnd = viewModel::loadMore,
                    )
                }
        }
    }
}

@Composable
private fun NoticeEffect(viewModel: FeedViewModel, snackbar: SnackbarHostState) {
    val notice by viewModel.notice.collectAsStateWithLifecycle()
    val resources = LocalResources.current
    LaunchedEffect(notice) {
        val (message, canUndo) = when (val current = notice) {
            null -> return@LaunchedEffect
            is FeedNotice.Reviewed -> R.string.marked_reviewed to true
            is FeedNotice.Deleted -> R.string.note_deleted to true
            is FeedNotice.Failed -> current.message to false
        }
        val result = snackbar.showSnackbar(
            resources.getString(message),
            actionLabel = if (canUndo) resources.getString(R.string.undo) else null,
            duration = SnackbarDuration.Long,
        )
        when (result) {
            SnackbarResult.ActionPerformed -> viewModel.undo()
            SnackbarResult.Dismissed -> viewModel.dismissNotice()
        }
    }
}

@Composable
private fun FilterBar(
    selected: FeedFilter,
    unreviewedCount: Int,
    onSelect: (FeedFilter) -> Unit,
    modifier: Modifier = Modifier,
) {
    SingleChoiceSegmentedButtonRow(modifier.fillMaxWidth()) {
        FeedFilter.entries.forEachIndexed { index, filter ->
            SegmentedButton(
                selected = filter == selected,
                onClick = { onSelect(filter) },
                shape = SegmentedButtonDefaults.itemShape(index, FeedFilter.entries.size),
                icon = {},
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(stringResource(filter.label))
                    if (filter == FeedFilter.Unreviewed && unreviewedCount > 0) {
                        CountBadge(unreviewedCount)
                    }
                }
            }
        }
    }
}

@Composable
private fun CountBadge(count: Int) {
    val description = pluralStringResource(R.plurals.unreviewed_count, count, count)
    Badge(
        Modifier.semantics { contentDescription = description },
        containerColor = MaterialTheme.colorScheme.primary,
        contentColor = MaterialTheme.colorScheme.onPrimary,
    ) { Text(if (count > 999) "999+" else count.toString()) }
}

@Composable
private fun EmptyFeed(filter: FeedFilter, insets: PaddingValues) = when (filter) {
    FeedFilter.Recent -> Message(
        stringResource(R.string.notes_empty_body),
        insets,
        title = stringResource(R.string.notes_empty_title),
    )
    FeedFilter.Unreviewed -> Message(
        stringResource(R.string.unreviewed_empty_body),
        insets,
        title = stringResource(R.string.unreviewed_empty_title),
    )
}

@Composable
private fun NoteList(
    notes: List<RecentNote>,
    listState: LazyListState,
    insets: PaddingValues,
    onOpenNote: (String) -> Unit,
    onMarkReviewed: (String) -> Unit,
    onDelete: (String) -> Unit,
    onNearEnd: () -> Unit,
) {
    val now by produceState(Instant.now(), notes) {
        while (true) {
            value = Instant.now()
            delay(60_000)
        }
    }
    // The list holds its place by key, which would leave a new first note out of sight above.
    LaunchedEffect(notes.first().id) {
        if (listState.firstVisibleItemIndex <= 1) listState.scrollToItem(0)
    }
    val nearEnd by remember(listState) {
        derivedStateOf {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            last >= info.totalItemsCount - 10
        }
    }
    LaunchedEffect(nearEnd, notes.size) { if (nearEnd) onNearEnd() }

    val direction = LocalLayoutDirection.current
    LazyColumn(
        Modifier.fillMaxSize().padding(top = insets.calculateTopPadding()),
        state = listState,
        contentPadding = PaddingValues(
            start = insets.calculateStartPadding(direction) + 16.dp,
            end = insets.calculateEndPadding(direction) + 16.dp,
            // Room to scroll the last note clear of the button.
            bottom = insets.calculateBottomPadding() + 88.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(notes, key = { it.id }) { note ->
            SwipeableNoteCard(
                note,
                now,
                onOpen = { onOpenNote(note.id) },
                onMarkReviewed = { onMarkReviewed(note.id) },
                onDelete = { onDelete(note.id) },
                modifier = Modifier.animateItem(),
            )
        }
    }
}
