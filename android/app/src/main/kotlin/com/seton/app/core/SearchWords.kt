package com.seton.app.core

import java.text.Normalizer

/**
 * The words of a query, matched the way seton-core's FTS5 index matches them:
 * each word must start some word of the note, ignoring case and accents.
 * Highlights cover whole words and count UTF-16 units, as Kotlin strings do.
 */
internal class SearchWords(query: String) {
    private val words = tokens(query).map { fold(query.substring(it)) }

    val isEmpty: Boolean get() = words.isEmpty()

    /** Whether every word is somewhere in [texts], not necessarily in the same one. */
    fun allIn(texts: List<String>): Boolean {
        val found = texts.flatMap { text -> tokens(text).map { fold(text.substring(it)) } }
        return words.all { word -> found.any { it.startsWith(word) } }
    }

    fun highlight(text: String) = HighlightedText(text, tokens(text).filter { matches(text.substring(it)) })

    fun matches(token: String): Boolean = fold(token).let { folded -> words.any(folded::startsWith) }

    /** The part of [text] around its first match, or its start if nothing matches. */
    fun snippet(text: String): HighlightedText {
        val tokens = tokens(text)
        if (tokens.size <= SNIPPET_WORDS) return highlight(text)
        val match = tokens.indexOfFirst { matches(text.substring(it)) }
        // Like FTS5, prefer the start of the text if the match is that close to it.
        val first = if (match < SNIPPET_WORDS) 0 else (match - WORDS_BEFORE_MATCH).coerceAtMost(tokens.size - SNIPPET_WORDS)
        val last = first + SNIPPET_WORDS - 1
        val atStart = first == 0
        val atEnd = last == tokens.lastIndex
        return highlight(
            (if (atStart) "" else ELLIPSIS) +
                text.substring(
                    if (atStart) 0 else tokens[first].first,
                    if (atEnd) text.length else tokens[last].last + 1,
                ) +
                if (atEnd) "" else ELLIPSIS
        )
    }

    companion object {
        /** What seton-core asks of FTS5's `snippet()`. */
        private const val SNIPPET_WORDS = 18
        private const val ELLIPSIS = "..."
        private const val WORDS_BEFORE_MATCH = 4
        private val ACCENTS = Regex("[\u0300-\u036F]")

        private fun tokens(text: String): List<IntRange> = buildList {
            var start = -1
            var at = 0
            while (at < text.length) {
                // Letters outside the basic plane take two chars, so step by code point.
                val char = text.codePointAt(at)
                val inToken = isWordChar(char) || (start >= 0 && char in 0x300..0x36F)
                if (inToken && start < 0) start = at
                if (!inToken && start >= 0) {
                    add(start until at)
                    start = -1
                }
                at += Character.charCount(char)
            }
            if (start >= 0) add(start until text.length)
        }

        private fun isWordChar(char: Int) = Character.isLetterOrDigit(char) ||
            Character.getType(char).toByte().let { it == Character.LETTER_NUMBER || it == Character.OTHER_NUMBER }

        /** Drops case and accents. Recomposed afterwards, so that Hangul still matches by syllable. */
        fun fold(token: String): String = Normalizer.normalize(
            Normalizer.normalize(token, Normalizer.Form.NFD).replace(ACCENTS, ""),
            Normalizer.Form.NFC,
        ).lowercase()
    }
}
