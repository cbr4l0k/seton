package com.seton.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchWordsTest {
    private fun marked(query: String, text: String) =
        SearchWords(query).highlight(text).run { highlights.map { this.text.substring(it) } }

    @Test
    fun marksWholeWordsThatStartWithAQueryWord() {
        assertEquals(listOf("Walking", "walked"), marked("walk", "Walking, he walked. Sleepwalk"))
        assertEquals(listOf("read", "slow"), marked("slow READ", "read (slow)"))
        assertEquals(emptyList<String>(), marked("", "anything"))
    }

    @Test
    fun offsetsStayRightPastEmojiAndAccents() {
        assertEquals(
            HighlightedText("👩‍🚀🚀 café", listOf(8..11)),
            SearchWords("cafe").highlight("👩‍🚀🚀 café"),
        )
        // The same word with its accent as a separate character.
        assertEquals(listOf("cafe\u0301"), marked("café", "🚀cafe\u0301🚀"))
        assertEquals(listOf("ÉTÉ"), marked("ete", "🇫🇷 ÉTÉ"))
        assertEquals(listOf("日本語"), marked("日本", "📚日本語、英語"))
        assertEquals(listOf("한글"), marked("한", "한글 하나"))
        // Letters that take two chars each.
        assertEquals(listOf("𝒜𝒷"), marked("𝒜", "x 𝒜𝒷 y"))
    }

    @Test
    fun emojiAndSymbolsAreNotWords() {
        assertTrue(SearchWords("🚀 !?").isEmpty)
        assertFalse(SearchWords("🚀 a").isEmpty)
    }

    @Test
    fun wordsMayBeSpreadOverSeveralTexts() {
        val words = SearchWords("rust memo")
        assertTrue(words.allIn(listOf("Rust", "On memory")))
        assertFalse(words.allIn(listOf("Rust")))
    }

    @Test
    fun snippetsAreCutAroundTheMatch() {
        val text = (1..40).joinToString(" ") { "é$it🚀" }
        val middle = SearchWords("e20").snippet(text)
        assertEquals("...é16🚀 é17", middle.text.take(12))
        assertTrue(middle.text.endsWith("é33..."))
        assertEquals(listOf("é20"), middle.highlights.map { middle.text.substring(it) })

        val end = SearchWords("e40").snippet(text)
        assertTrue(end.text.endsWith("é40🚀"))
        assertEquals(listOf("é40"), end.highlights.map { end.text.substring(it) })

        assertTrue(SearchWords("absent").snippet(text).text.startsWith("é1🚀"))
        assertEquals("short", SearchWords("absent").snippet("short").text)
    }
}
