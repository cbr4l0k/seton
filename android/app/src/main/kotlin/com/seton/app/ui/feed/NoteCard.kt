package com.seton.app.ui.feed

import android.text.format.DateUtils
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxDefaults
import androidx.compose.material3.SwipeToDismissBoxState
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.seton.app.R
import com.seton.app.core.ContextKind
import com.seton.app.core.RecentNote
import java.time.Instant
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal val CardShape = RoundedCornerShape(12.dp)
private const val MAX_TAGS = 3

/** Swipe right to mark reviewed, left to delete. */
@Composable
internal fun SwipeableNoteCard(
    note: RecentNote,
    now: Instant,
    onOpen: () -> Unit,
    onMarkReviewed: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val threshold = SwipeToDismissBoxDefaults.positionalThreshold
    // Not saveable: a note that comes back after an undo must not still be swiped away.
    val swipe = remember { SwipeToDismissBoxState(SwipeToDismissBoxValue.Settled, threshold) }
    val scope = rememberCoroutineScope()
    val deleteLabel = stringResource(R.string.delete)

    SwipeToDismissBox(
        state = swipe,
        backgroundContent = { SwipeBackground(swipe.dismissDirection) },
        modifier = modifier,
        enableDismissFromStartToEnd = !note.reviewed,
        onDismiss = { direction ->
            if (direction == SwipeToDismissBoxValue.EndToStart) {
                onDelete()
            } else {
                onMarkReviewed()
                // The card stays in Recent.
                scope.launch { swipe.reset() }
            }
        },
    ) {
        NoteCard(
            note,
            relativeTime(note.updatedAt, now),
            onOpen,
            onMarkReviewed,
            Modifier.semantics {
                customActions = listOf(CustomAccessibilityAction(deleteLabel) { onDelete(); true })
            },
        )
    }
}

@Composable
private fun SwipeBackground(direction: SwipeToDismissBoxValue) {
    val colors = MaterialTheme.colorScheme
    val deleting = direction == SwipeToDismissBoxValue.EndToStart
    if (direction == SwipeToDismissBoxValue.Settled) return
    Box(
        Modifier
            .fillMaxSize()
            .clip(CardShape)
            .background(if (deleting) colors.errorContainer else colors.secondaryContainer)
            .padding(horizontal = 24.dp),
        contentAlignment = if (deleting) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        Icon(
            painterResource(if (deleting) R.drawable.ic_delete else R.drawable.ic_check),
            contentDescription = null,
            tint = if (deleting) colors.onErrorContainer else colors.primary,
        )
    }
}

/** [time] is the time to show, already formatted. Without [onMarkReviewed] there is no button for it. */
@Composable
internal fun NoteCard(
    note: RecentNote,
    time: String,
    onOpen: () -> Unit,
    onMarkReviewed: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onOpen,
        modifier = modifier.fillMaxWidth(),
        shape = CardShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(Modifier.padding(start = 16.dp, top = 14.dp)) {
            Text(
                note.preview.ifEmpty { stringResource(R.string.note_without_text) },
                Modifier.padding(end = 16.dp),
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            TagRow(note.tags.map(::AnnotatedString))
            Row(
                Modifier.fillMaxWidth().heightIn(min = 40.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                NoteDetails(note.reviewed, time, note.contextKinds)
                Spacer(Modifier.weight(1f))
                if (!note.reviewed && onMarkReviewed != null) {
                    IconButton(onClick = onMarkReviewed) {
                        Icon(
                            painterResource(R.drawable.ic_check),
                            stringResource(R.string.mark_reviewed),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun RowScope.NoteDetails(
    reviewed: Boolean,
    time: String,
    contextKinds: Set<ContextKind>,
) {
    val unreviewed = stringResource(R.string.filter_unreviewed)
    if (!reviewed) {
        Box(
            Modifier
                .padding(end = 8.dp)
                .size(8.dp)
                .background(MaterialTheme.colorScheme.primary, CircleShape)
                .semantics { contentDescription = unreviewed }
        )
    }
    Text(
        time,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    contextKinds.forEach { kind ->
        Icon(
            painterResource(kind.icon),
            stringResource(kind.description),
            Modifier.padding(start = 12.dp).size(16.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun TagRow(tags: List<AnnotatedString>) {
    if (tags.isEmpty()) return
    FlowRow(
        Modifier.padding(top = 10.dp, end = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        tags.take(MAX_TAGS).forEach { TagChip(it) }
        if (tags.size > MAX_TAGS) {
            Text(
                stringResource(R.string.more_tags, tags.size - MAX_TAGS),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun TagChip(label: AnnotatedString) {
    Text(
        label,
        Modifier
            .background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(6.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/** Ticks every minute, to keep [relativeTime] right. */
@Composable
internal fun currentTime(key: Any): State<Instant> = produceState(Instant.now(), key) {
    while (true) {
        value = Instant.now()
        delay(60_000)
    }
}

/** "5 min. ago" within the week, then the date. */
@Composable
internal fun relativeTime(time: Instant, now: Instant): String {
    val age = now.toEpochMilli() - time.toEpochMilli()
    if (age < DateUtils.MINUTE_IN_MILLIS) return stringResource(R.string.just_now)
    return DateUtils.getRelativeTimeSpanString(
        time.toEpochMilli(),
        now.toEpochMilli(),
        DateUtils.MINUTE_IN_MILLIS,
        DateUtils.FORMAT_ABBREV_ALL,
    ).toString()
}

private val ContextKind.icon: Int
    @DrawableRes get() = when (this) {
        ContextKind.Link -> R.drawable.ic_link
        ContextKind.Quote -> R.drawable.ic_quote
        ContextKind.Image -> R.drawable.ic_image
        ContextKind.Media -> R.drawable.ic_media
    }

private val ContextKind.description: Int
    @StringRes get() = when (this) {
        ContextKind.Link -> R.string.context_link
        ContextKind.Quote -> R.string.context_quote
        ContextKind.Image -> R.string.context_image
        ContextKind.Media -> R.string.context_media
    }
