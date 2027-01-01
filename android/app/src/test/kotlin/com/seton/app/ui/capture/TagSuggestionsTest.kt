package com.seton.app.ui.capture

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** In these notes, `|` is the cursor. */
class TagSuggestionsTest {
    private fun note(text: String) = TextFieldValue(text.replace("|", ""), TextRange(text.indexOf('|')))

    private fun TextFieldValue.show() = text.replaceRange(selection.start, selection.start, "|")

    private fun complete(text: String, label: String) =
        note(text).run { completeTag(activeTag()!!, label) }.show()

    private fun remove(text: String) = note(text).run { removeTag(activeTag()!!) }.show()

    @Test
    fun findsTheTagAroundTheCursor() {
        assertEquals(TagToken(0, 1, ""), note("#|").activeTag())
        assertEquals(TagToken(2, 9, "wal"), note("a #wal|den b").activeTag())
        assertEquals(TagToken(2, 6, "a/b"), note("x\n#a/b|").activeTag())
        assertEquals("diseño", note("(#diseño|)").activeTag()?.query)
    }

    @Test
    fun ignoresWhatIsNotATag() {
        for (text in listOf("|", "word|", "|#tag", "#tag |", "a#tag|", "#42|", "##|", "https://a.b/#part|")) {
            assertNull(text, note(text).activeTag())
        }
        assertNull(TextFieldValue("#tag", TextRange(0, 4)).activeTag())
    }

    @Test
    fun completesInPlace() {
        assertEquals("#walden |", complete("#wal|", "walden"))
        assertEquals("On #Walden |and after", complete("On #wal| and after", "Walden"))
        assertEquals("On #walden |and after", complete("On #wal|xyz and after", "walden"))
        assertEquals("#walden |\nnext", complete("#wal|\nnext", "walden"))
        assertEquals("(#walden|), then", complete("(#wal|), then", "walden"))
    }

    @Test
    fun removesWithoutDoublingSpaces() {
        assertEquals("|", remove("#app|"))
        assertEquals("On |and after", remove("On #app| and after"))
        assertEquals("(|)", remove("(#app|)"))
    }
}
