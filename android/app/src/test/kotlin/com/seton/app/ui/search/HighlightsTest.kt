package com.seton.app.ui.search

import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight
import com.seton.app.core.HighlightedText
import org.junit.Assert.assertEquals
import org.junit.Test

class HighlightsTest {
    private val style = SpanStyle(fontWeight = FontWeight.Bold)

    private fun marked(text: String, vararg spans: IntRange): List<String> {
        val result = HighlightedText(text, spans.toList()).annotated(style)
        return result.spanStyles.map { result.text.substring(it.start, it.end) }
    }

    @Test
    fun marksMultiByteTextExactly() {
        assertEquals(listOf("café"), marked("😀 café", 3 until 7))
        assertEquals(listOf("日本語", "é"), marked("日本語 🚀 é", 0 until 3, 7 until 8))
    }

    @Test
    fun cutsSpansThatDoNotFit() {
        // "café" ends at 4 in UTF-16, but at 5 in UTF-8.
        assertEquals(listOf("café"), marked("café", 0 until 5))
        assertEquals(listOf("ab"), marked("ab", -4..Int.MAX_VALUE))
        assertEquals(
            emptyList<String>(),
            marked("ab", 2 until 9, 7 until 9, -5 until -1, IntRange.EMPTY, Int.MIN_VALUE..Int.MIN_VALUE),
        )
        assertEquals(emptyList<String>(), marked("", 0 until 1))
    }

    @Test
    fun neverSplitsAnEmoji() {
        assertEquals(listOf("🚀"), marked("a🚀b", 1 until 2))
        assertEquals(listOf("🚀b"), marked("a🚀b", 2 until 4))
        assertEquals(listOf("a🚀"), marked("a🚀", 0 until 2))
    }

    @Test
    fun noRangeCanFallOutsideTheText() {
        val text = "👩‍🚀 ñandú 日本 e\u0301"
        for (start in -2..text.length + 2) for (end in -2..text.length + 2) {
            HighlightedText(text, listOf(start until end)).annotated(style).spanStyles.forEach {
                assertEquals(text.substring(it.start, it.end), String(text.substring(it.start, it.end).toByteArray()))
            }
        }
    }

    @Test
    fun lineBreaksBecomeSpaces() {
        assertEquals("one two", HighlightedText("one\ntwo").annotated(style).text)
    }
}
