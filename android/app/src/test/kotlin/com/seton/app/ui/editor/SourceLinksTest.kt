package com.seton.app.ui.editor

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.seton.app.core.ContextContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SourceLinksTest {
    @Test
    fun findsWhereALinkOpens() {
        assertEquals(LinkSpot.Passage, linkSpot("https://e.org/a#:~:text=the%20habit"))
        assertEquals(LinkSpot.Passage, linkSpot("https://e.org/a#part:~:text=habit"))
        assertEquals(LinkSpot.Time(134), linkSpot("https://youtu.be/x?t=134"))
        assertEquals(LinkSpot.Time(134), linkSpot("https://www.youtube.com/watch?v=x&t=134s"))
        assertEquals(LinkSpot.Time(3734), linkSpot("https://www.youtube.com/watch?v=x&t=1h2m14s"))
        assertEquals(LinkSpot.Time(60), linkSpot("https://vimeo.com/1#t=1m"))
        for (url in listOf(
            "https://e.org/a#part", "https://x.com/a/status/1?t=kJ3_dQ&s=20", "https://e.org/?t=",
            "mailto:a@e.org?t=1", "spotify:track:1", "",
        )) assertNull(url, linkSpot(url))
    }

    @Test
    fun mediaReopensAtItsPosition() {
        fun link(uri: String?, position: Long? = 134_900) =
            ContextContent.Source(uri = uri, mediaPositionMs = position).link()
        assertEquals("https://youtu.be/x?t=134s", link("https://youtu.be/x"))
        assertEquals("https://music.youtube.com/watch?v=x&t=134s", link("https://music.youtube.com/watch?v=x"))
        assertEquals("https://youtu.be/x?t=9", link("https://youtu.be/x?t=9"))
        assertEquals("https://youtu.be/x", link("https://youtu.be/x", position = null))
        assertEquals("https://notyoutube.com/x", link("https://notyoutube.com/x"))
        assertEquals("spotify:track:1", link("spotify:track:1"))
        assertNull(link(null))
    }

    @Test
    fun acceptsOnlyWebAddresses() {
        assertEquals("https://example.org/a?b#c", normalizeLink(" example.org/a?b#c "))
        assertEquals("http://localhost:3000", normalizeLink("http://localhost:3000"))
        for (typed in listOf("", "hello", "two words.com", "ftp://e.org", "https://", "a.")) {
            assertNull(typed, normalizeLink(typed))
        }
        assertEquals("spaced repetition", normalizeTag(" #spaced repetition "))
        assertNull(normalizeTag(" # "))
    }

    @Test
    fun opensAnythingButFilesAndRelativeLinks() {
        assertTrue(canOpen("HTTPS://e.org"))
        assertTrue(canOpen("zotero://select/1"))
        assertFalse(canOpen("file:///home/me/a.pdf"))
        assertFalse(canOpen("notes/a.md"))
    }
}
