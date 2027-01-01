package com.seton.app.ui.capture

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.seton.app.core.NoteRepository
import com.seton.app.core.TagVocabulary

/** A `#word` with the cursor in it. [query] is the part before the cursor. */
internal data class TagToken(val start: Int, val end: Int, val query: String)

internal data class TagSuggestion(
    val label: String,
    /** False for a label `#` can't spell, such as one with a space. It is attached instead. */
    val inline: Boolean = true,
    /** No note has this tag yet. */
    val isNew: Boolean = false,
)

/** What may come before the `#` of a tag in seton-core, besides the start of a line. */
private const val BEFORE_TAG = " \t\n([{,;\"'"

private fun Char.inTag() = isLetterOrDigit() || this in "-_/"

internal fun TextFieldValue.activeTag(): TagToken? {
    if (!selection.collapsed) return null
    val cursor = selection.start
    val query = text.substring(0, cursor).takeLastWhile(Char::inTag)
    val start = cursor - query.length - 1
    if (text.getOrNull(start) != '#' || (start > 0 && text[start - 1] !in BEFORE_TAG)) return null
    val end = cursor + text.substring(cursor).takeWhile(Char::inTag).length
    // `#42` is a number, not a tag.
    if (text.getOrNull(start + 1)?.let { it.inTag() && !it.isLetter() } == true) return null
    return TagToken(start, end, query)
}

/** Replaces all of [token] and leaves the cursor where the next word goes. */
internal fun TextFieldValue.completeTag(token: TagToken, label: String): TextFieldValue {
    val before = text.substring(0, token.start) + "#$label"
    val after = text.substring(token.end)
    return when (after.firstOrNull()) {
        null, '\n' -> TextFieldValue("$before $after", TextRange(before.length + 1))
        ' ' -> TextFieldValue(before + after, TextRange(before.length + 1))
        // Punctuation belongs right against the tag.
        else -> TextFieldValue(before + after, TextRange(before.length))
    }
}

/** Takes [token] out, along with the space it would leave doubled. */
internal fun TextFieldValue.removeTag(token: TagToken): TextFieldValue {
    val before = text.substring(0, token.start)
    val after = text.substring(token.end)
    val gap = before.isEmpty() || before.last().isWhitespace()
    return TextFieldValue(before + if (gap) after.removePrefix(" ") else after, TextRange(before.length))
}

/**
 * Matches for the tag being typed, or else the tags most likely to come next.
 * Tags the note already has are left out.
 */
internal suspend fun NoteRepository.suggestTags(
    note: TextFieldValue,
    attached: List<String>,
    vocabulary: TagVocabulary,
): List<TagSuggestion> {
    val token = note.activeTag()
    val query = token?.query.orEmpty()
    // The tag being typed isn't on the note yet.
    val written = inlineTags(if (token == null) note.text else note.text.removeRange(token.start, token.end))
    val used = attached + written
    val ranked = rankTags(query, used, vocabulary)
    val inline = inlineTags((ranked + query).joinToString("\n") { "#$it" })
    val isNew = query in inline && (used + vocabulary.tags.map { it.label }).none { it.equals(query, ignoreCase = true) }
    return ranked.map { TagSuggestion(it, inline = it in inline) } +
        listOfNotNull(TagSuggestion(query, isNew = true).takeIf { isNew })
}
