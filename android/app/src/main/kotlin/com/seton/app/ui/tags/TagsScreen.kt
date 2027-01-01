package com.seton.app.ui.tags

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.seton.app.R
import com.seton.app.core.StoredTag
import com.seton.app.ui.Message
import com.seton.app.ui.feed.CardShape
import com.seton.app.ui.search.SearchField

private const val MAX_RELATED = 3

@Composable
fun TagsScreen(
    onOpenTag: (String) -> Unit,
    viewModel: TagsViewModel = viewModel(factory = TagsViewModel.Factory),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val sort by viewModel.sort.collectAsStateWithLifecycle()

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.statusBarsPadding().navigationBarsPadding().imePadding()) {
            if ((state as? TagsUiState.Loaded)?.isEmpty != true) {
                SearchField(
                    viewModel.query,
                    viewModel::filter,
                    hint = stringResource(R.string.tags_hint),
                    focusAtFirst = false,
                    Modifier.padding(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 8.dp),
                )
                SortBar(sort, viewModel::sortBy, Modifier.padding(horizontal = 16.dp).padding(bottom = 4.dp))
            }
            Box(Modifier.weight(1f)) {
                val insets = PaddingValues()
                when (val current = state) {
                    TagsUiState.Loading -> Unit
                    TagsUiState.Failed -> Message(stringResource(R.string.notes_failed), insets)
                    is TagsUiState.Loaded -> when {
                        current.isEmpty -> Message(
                            stringResource(R.string.tags_empty_body),
                            insets,
                            title = stringResource(R.string.tags_empty_title),
                        )
                        current.tags.isEmpty() -> Message(
                            stringResource(R.string.tags_no_match_body),
                            insets,
                            title = stringResource(R.string.search_empty_title),
                        )
                        else -> TagList(
                            current,
                            onOpen = onOpenTag,
                            onRename = viewModel::askToRename,
                            onDelete = viewModel::askToDelete,
                        )
                    }
                }
            }
        }
    }

    viewModel.dialog?.let { dialog ->
        when (dialog.kind) {
            TagDialog.Kind.Rename -> RenameTagDialog(
                dialog,
                onEdit = viewModel::clearProblem,
                onDismiss = viewModel::closeDialog,
                onRename = viewModel::rename,
            )
            TagDialog.Kind.Delete -> DeleteTagDialog(
                dialog,
                onDismiss = viewModel::closeDialog,
                onDelete = viewModel::delete,
            )
        }
    }
}

@Composable
private fun SortBar(selected: TagSort, onSelect: (TagSort) -> Unit, modifier: Modifier = Modifier) {
    SingleChoiceSegmentedButtonRow(modifier.fillMaxWidth()) {
        TagSort.entries.forEachIndexed { index, sort ->
            SegmentedButton(
                selected = sort == selected,
                onClick = { onSelect(sort) },
                shape = SegmentedButtonDefaults.itemShape(index, TagSort.entries.size),
                icon = {},
            ) {
                Text(
                    stringResource(
                        when (sort) {
                            TagSort.MostUsed -> R.string.tags_most_used
                            TagSort.Alphabetical -> R.string.tags_alphabetical
                        }
                    )
                )
            }
        }
    }
}

@Composable
private fun TagList(
    loaded: TagsUiState.Loaded,
    onOpen: (String) -> Unit,
    onRename: (StoredTag) -> Unit,
    onDelete: (StoredTag) -> Unit,
) {
    // Another order or filter starts from the top. Coming back from a tag's notes keeps the place.
    val listState = rememberSaveable(loaded.query, loaded.sort, saver = LazyListState.Saver) { LazyListState() }
    LazyColumn(
        Modifier.fillMaxSize(),
        state = listState,
        contentPadding = PaddingValues(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(loaded.tags, key = { it.id }) { tag ->
            TagCard(
                tag,
                onOpen = { onOpen(tag.label) },
                onRename = { onRename(tag) },
                onDelete = { onDelete(tag) },
                modifier = Modifier.animateItem(),
            )
        }
    }
}

@Composable
private fun TagCard(
    tag: StoredTag,
    onOpen: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onOpen,
        modifier = modifier.fillMaxWidth(),
        // There would be nothing to show.
        enabled = tag.useCount > 0,
        shape = CardShape,
        color = colors.surfaceContainerHigh,
    ) {
        Row(Modifier.heightIn(min = 64.dp).padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(vertical = 12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text(
                        "#${tag.label}",
                        Modifier.weight(1f).alignByBaseline(),
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        if (tag.useCount == 0L) {
                            stringResource(R.string.calendar_no_notes)
                        } else {
                            pluralStringResource(R.plurals.note_count, tag.noteCount, tag.noteCount)
                        },
                        Modifier.alignByBaseline(),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
                if (tag.related.isNotEmpty()) {
                    Text(
                        stringResource(R.string.tags_related, tag.related.take(MAX_RELATED).joinToString(", ")),
                        Modifier.padding(top = 2.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            TagMenu(tag, onRename, onDelete)
        }
    }
}

@Composable
private fun TagMenu(tag: StoredTag, onRename: () -> Unit, onDelete: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) {
            Icon(
                painterResource(R.drawable.ic_more),
                stringResource(R.string.tag_options, tag.label),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.tag_rename)) },
                onClick = {
                    open = false
                    onRename()
                },
                leadingIcon = { Icon(painterResource(R.drawable.ic_edit), contentDescription = null) },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.delete)) },
                onClick = {
                    open = false
                    onDelete()
                },
                leadingIcon = { Icon(painterResource(R.drawable.ic_delete), contentDescription = null) },
            )
        }
    }
}

/** What plurals take. */
internal val StoredTag.noteCount: Int get() = useCount.toInt()
