package com.seton.app.ui.capture

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.seton.app.R

/**
 * Tags to add with one tap, in a row that scrolls sideways. They are outlined,
 * like a capture that isn't going with the note. [query] is marked in each.
 */
@Composable
internal fun TagStrip(
    suggestions: List<TagSuggestion>,
    query: String,
    enabled: Boolean,
    onPick: (TagSuggestion) -> Unit,
) {
    val scroll = rememberScrollState()
    // The best match is first, so a new list starts from there.
    LaunchedEffect(suggestions) { scroll.scrollTo(0) }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).horizontalScroll(scroll).padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (suggestion in suggestions) {
            Chip(
                if (suggestion.isNew) {
                    AnnotatedString(stringResource(R.string.capture_new_tag, suggestion.label))
                } else {
                    marked(suggestion.label, query)
                },
                color = Color.Transparent,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                enabled = enabled,
                onClick = { onPick(suggestion) },
            )
        }
    }
}

/** Tags going with the note. Tapping one takes it off. */
@Composable
internal fun AttachedTags(tags: List<String>, enabled: Boolean, onRemove: (String) -> Unit) {
    FlowRow(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        for (tag in tags) {
            Chip(
                AnnotatedString("#$tag"),
                color = MaterialTheme.colorScheme.surfaceContainer,
                enabled = enabled,
                onClick = { onRemove(tag) },
            ) {
                Icon(
                    painterResource(R.drawable.ic_close),
                    stringResource(R.string.remove_tag),
                    Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun Chip(
    text: AnnotatedString,
    color: Color,
    enabled: Boolean,
    onClick: () -> Unit,
    border: BorderStroke? = null,
    trailing: @Composable () -> Unit = {},
) {
    Surface(onClick, enabled = enabled, shape = RoundedCornerShape(8.dp), color = color, border = border) {
        Row(
            Modifier.heightIn(min = 34.dp).widthIn(max = 240.dp).padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text,
                Modifier.weight(1f, fill = false),
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            trailing()
        }
    }
}

@Composable
private fun marked(label: String, query: String): AnnotatedString = buildAnnotatedString {
    append("#")
    val match = if (query.isEmpty()) -1 else label.indexOf(query, ignoreCase = true)
    if (match < 0) {
        append(label)
    } else {
        append(label.substring(0, match))
        withStyle(SpanStyle(color = MaterialTheme.colorScheme.primary)) {
            append(label.substring(match, match + query.length))
        }
        append(label.substring(match + query.length))
    }
}
