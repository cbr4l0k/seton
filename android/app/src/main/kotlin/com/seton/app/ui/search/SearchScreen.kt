package com.seton.app.ui.search

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.seton.app.R
import com.seton.app.core.NoteSearchResult
import com.seton.app.ui.Message
import com.seton.app.ui.feed.CardShape
import com.seton.app.ui.feed.NoteDetails
import com.seton.app.ui.feed.TagRow
import com.seton.app.ui.feed.currentTime
import com.seton.app.ui.feed.relativeTime
import java.time.Instant

/** [onBack] is for when this isn't a tab, and so needs its own way out. */
@Composable
fun SearchScreen(
    onOpenNote: (String) -> Unit,
    onBack: (() -> Unit)? = null,
    viewModel: SearchViewModel = viewModel(factory = SearchViewModel.Factory),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val tags by viewModel.tags.collectAsStateWithLifecycle()
    val loaded = state as? SearchUiState.Loaded

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.statusBarsPadding().navigationBarsPadding().imePadding()) {
            SearchField(
                viewModel.query,
                viewModel::search,
                hint = stringResource(R.string.search_hint),
                // Coming back from a note, the keyboard would cover the results.
                focusAtFirst = viewModel.query.isEmpty() && tags.isEmpty(),
                Modifier.padding(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 8.dp),
                onBack,
            )
            TagFilters(tags, loaded?.offeredTags.orEmpty(), viewModel::toggleTag)
            Box(Modifier.weight(1f)) { Results(state, onOpenNote) }
        }
    }
}

@Composable
internal fun SearchField(
    query: String,
    onSearch: (String) -> Unit,
    hint: String,
    focusAtFirst: Boolean,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { if (focusAtFirst) focus.requestFocus() }
    TextField(
        query,
        onSearch,
        modifier.fillMaxWidth().focusRequester(focus),
        placeholder = { Text(hint) },
        leadingIcon = {
            if (onBack == null) {
                Icon(painterResource(R.drawable.ic_search), contentDescription = null)
            } else {
                IconButton(onBack) { Icon(painterResource(R.drawable.ic_back), stringResource(R.string.back)) }
            }
        },
        trailingIcon = {
            if (query.isNotEmpty()) {
                IconButton(
                    onClick = {
                        onSearch("")
                        focus.requestFocus()
                    },
                ) { Icon(painterResource(R.drawable.ic_close), stringResource(R.string.search_clear)) }
            }
        },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        // Results are already there, so the key only makes room for them.
        keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
        singleLine = true,
        shape = CardShape,
        colors = TextFieldDefaults.colors(
            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
        ),
    )
}

/** The chosen tags, then the [offered] ones, in a row that scrolls sideways. */
@Composable
private fun TagFilters(selected: List<String>, offered: List<String>, onToggle: (String) -> Unit) {
    val labels = (selected + offered).distinctBy { it.lowercase() }
    if (labels.isEmpty()) return
    LazyRow(
        Modifier.fillMaxWidth().padding(bottom = 4.dp),
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(labels, key = { it.lowercase() }) { label ->
            val isSelected = selected.any { it.equals(label, ignoreCase = true) }
            FilterChip(
                selected = isSelected,
                onClick = { onToggle(label) },
                label = { Text("#$label", maxLines = 1) },
                modifier = Modifier.animateItem(),
                leadingIcon = if (isSelected) {
                    {
                        Icon(
                            painterResource(R.drawable.ic_check),
                            contentDescription = null,
                            Modifier.size(FilterChipDefaults.IconSize),
                        )
                    }
                } else {
                    null
                },
                colors = FilterChipDefaults.filterChipColors(
                    selectedLeadingIconColor = MaterialTheme.colorScheme.primary,
                ),
            )
        }
    }
}

@Composable
private fun Results(state: SearchUiState, onOpenNote: (String) -> Unit) {
    val insets = PaddingValues()
    when (state) {
        SearchUiState.Loading -> Unit
        SearchUiState.Failed -> Message(stringResource(R.string.notes_failed), insets)
        is SearchUiState.Loaded -> when {
            state.isIdle -> Message(
                stringResource(R.string.search_idle_body),
                insets,
                title = stringResource(R.string.search_idle_title),
            )
            state.results.isEmpty() -> Message(
                stringResource(
                    if (state.tags.isEmpty()) R.string.search_empty_body else R.string.search_empty_tags_body
                ),
                insets,
                title = stringResource(R.string.search_empty_title),
            )
            else -> ResultList(state, onOpenNote)
        }
    }
}

@Composable
private fun ResultList(loaded: SearchUiState.Loaded, onOpenNote: (String) -> Unit) {
    val now by currentTime(loaded.results)
    // A new search starts from its best match. Coming back from a note keeps the place.
    val listState = rememberSaveable(loaded.query, loaded.tags, saver = LazyListState.Saver) { LazyListState() }
    LazyColumn(
        Modifier.fillMaxSize(),
        state = listState,
        contentPadding = PaddingValues(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(loaded.results, key = { it.id }) { result ->
            ResultCard(result, now, onOpen = { onOpenNote(result.id) })
        }
    }
}

@Composable
internal fun ResultCard(result: NoteSearchResult, now: Instant, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val mark = SpanStyle(color = colors.onTertiaryContainer, background = colors.tertiaryContainer)
    Surface(
        onClick = onOpen,
        modifier = modifier.fillMaxWidth(),
        shape = CardShape,
        color = colors.surfaceContainerHigh,
    ) {
        Column(Modifier.padding(start = 16.dp, top = 14.dp, end = 16.dp, bottom = 12.dp)) {
            Text(
                if (result.preview.text.isBlank()) {
                    AnnotatedString(stringResource(R.string.note_without_text))
                } else {
                    result.preview.annotated(mark)
                },
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
            result.quote?.let { Found(R.drawable.ic_quote, R.string.search_in_quote, it.annotated(mark)) }
            result.source?.let { Found(R.drawable.ic_link, R.string.search_in_source, it.annotated(mark)) }
            // A matching tag must not end up among the ones only counted.
            TagRow(result.tags.sortedBy { it.highlights.isEmpty() }.map { it.annotated(mark) })
            Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                NoteDetails(result.reviewed, relativeTime(result.updatedAt, now), result.contextKinds)
            }
        }
    }
}

/** A match in something attached to the note. */
@Composable
private fun Found(icon: Int, description: Int, text: AnnotatedString) {
    Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(
            painterResource(icon),
            stringResource(description),
            Modifier.padding(top = 2.dp).size(16.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
