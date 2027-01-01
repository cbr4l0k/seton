package com.seton.app.ui.search

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import com.seton.app.core.HighlightedText

/**
 * Marks the matches in [style]. A span past the end of the text is cut short and
 * one that would split an emoji is widened, since Compose crashes on the former
 * and draws the latter as broken characters.
 */
internal fun HighlightedText.annotated(style: SpanStyle): AnnotatedString = AnnotatedString(
    // Snippets are short, so a line break would waste the room. This keeps every offset.
    text.replace('\n', ' '),
    highlights.mapNotNull { span ->
        var start = span.first.coerceIn(0, text.length)
        var end = if (span.last >= text.length) text.length else (span.last + 1).coerceAtLeast(0)
        if (start >= end) return@mapNotNull null
        if (text.splitsPairAt(start)) start--
        if (text.splitsPairAt(end)) end++
        AnnotatedString.Range(style, start, end)
    },
)

private fun String.splitsPairAt(index: Int) =
    index in 1..<length && this[index - 1].isHighSurrogate() && this[index].isLowSurrogate()
