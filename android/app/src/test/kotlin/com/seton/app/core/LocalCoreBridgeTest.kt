package com.seton.app.core

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.util.TimeZone
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalCoreBridgeTest {
    @get:Rule val filesDir = TemporaryFolder()

    private suspend fun open() = LocalCoreBridge.open(filesDir.root)

    private fun query(sql: String): List<String> =
        SQLiteDatabase.openDatabase(
            File(filesDir.root, LocalCoreBridge.FILE_NAME).path,
            null,
            SQLiteDatabase.OPEN_READONLY,
        ).use { db ->
            db.rawQuery(sql, null).use { rows ->
                buildList { while (rows.moveToNext()) add(rows.getString(0)) }
            }
        }

    @Test
    fun savedAndDeletedNotesSurviveReopening() = runTest {
        val contexts = listOf(
            ContextContent.Tag("café"),
            ContextContent.Url("https://example.org", "Example", "a passage"),
            ContextContent.Source(label = "Album", mediaArtist = "Artist", mediaPositionMs = 0),
            ContextContent.Image("images/a.png"),
        )
        var bridge = open()
        val kept = bridge.saveNote(SaveNoteInput(body = " kept 📝 ", contexts = contexts))
        val gone = bridge.saveNote(
            SaveNoteInput(body = "gone", contexts = listOf(ContextContent.Tag("x")))
        )
        bridge.shutdown()

        bridge = open()
        assertEquals(kept, bridge.getNote(kept.id))
        assertEquals("kept 📝", kept.body)
        assertEquals(contexts, kept.contexts.map { it.content })
        bridge.deleteNote(gone.id)
        bridge.shutdown()

        bridge = open()
        assertEquals(listOf(kept.id), bridge.listRecentNotes(10).map { it.id })
        assertNotFound { bridge.getNote(gone.id) }
        // A deletion is final: saving to the ID can't bring the note back.
        assertNotFound { bridge.saveNote(SaveNoteInput(gone.id, "back")) }
        bridge.shutdown()

        assertEquals(listOf(gone.id), query("SELECT id FROM notes WHERE deleted_at IS NOT NULL"))
        assertEquals(gone.contexts.map { it.id }, query("SELECT entity_id FROM sync_tombstones"))
    }

    @Test
    fun notesBelongToTheLocalDayTheyWereCreatedOn() = runTest {
        val bridge = open()
        suspend fun add(createdAt: String): String = bridge.saveNote(SaveNoteInput(body = createdAt)).id.also { id ->
            SQLiteDatabase.openDatabase(
                File(filesDir.root, LocalCoreBridge.FILE_NAME).path, null, SQLiteDatabase.OPEN_READWRITE,
            ).use {
                it.execSQL(
                    "UPDATE notes SET created_at = ? WHERE id = ?",
                    arrayOf<Any>(Instant.parse(createdAt).toEpochMilli(), id),
                )
            }
        }
        val leapDay = LocalDate.of(2024, 2, 29)
        val changed = LocalDate.of(2024, 3, 10)
        val original = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
            add("2024-02-29T04:59:59.999Z") // Still the 28th in New York.
            val early = add("2024-02-29T05:00:00Z")
            val late = add("2024-03-01T04:59:59.999Z")
            val march = add("2024-03-01T05:00:00Z")
            // The clocks go forward, so this day is 23 hours long.
            val first = add("2024-03-10T05:00:00Z")
            val last = add("2024-03-11T03:59:59.999Z")
            add("2024-03-11T04:00:00Z")
            bridge.deleteNote(add("2024-02-29T12:00:00Z"))

            assertEquals(
                mapOf(leapDay.minusDays(1) to 1, leapDay to 2),
                bridge.countNotesByDay(leapDay.withDayOfMonth(1), leapDay),
            )
            val day = bridge.listNotesOnDay(leapDay)
            assertEquals(listOf(late, early), day.notes.map { it.id })
            assertEquals(2, day.total)
            assertEquals(Instant.parse("2024-02-29T05:00:00Z"), day.notes.last().createdAt)
            assertEquals(listOf(last, first), bridge.listNotesOnDay(changed).notes.map { it.id })

            // The same notes fall on other days elsewhere.
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            assertEquals(2, bridge.listNotesOnDay(leapDay).total)
            assertEquals(listOf(march, late), bridge.listNotesOnDay(LocalDate.of(2024, 3, 1)).notes.map { it.id })
            assertEquals(emptyList<Any>(), bridge.listNotesOnDay(LocalDate.of(2023, 2, 28)).notes)
        } finally {
            TimeZone.setDefault(original)
            bridge.shutdown()
        }
    }

    @Test
    fun editsKeepTheIdsOfRemainingContexts() = runTest {
        val bridge = open()
        val link = ContextContent.Url("https://example.org")
        val before = bridge.saveNote(
            SaveNoteInput(
                body = "first",
                contexts = listOf(ContextContent.Tag("remove"), ContextContent.Tag("keep"), link, link),
            )
        )
        val after = bridge.saveNote(
            SaveNoteInput(before.id, "second", listOf(link, link, ContextContent.Tag("keep")))
        )
        bridge.shutdown()

        val (removed, tag, firstLink, secondLink) = before.contexts
        assertEquals(listOf(firstLink, secondLink, tag), after.contexts)
        assertEquals(4, before.contexts.map { it.id }.toSet().size)
        assertEquals(before.createdAt, after.createdAt)
        assertEquals(listOf(removed.id), query("SELECT entity_id FROM sync_tombstones"))
    }

    @Test
    fun rejectsANoteWithNothingInIt() = runTest {
        val bridge = open()
        val result = runCatching {
            bridge.saveNote(SaveNoteInput(body = "  ", contexts = listOf(ContextContent.Tag("x"))))
        }
        assertThrows(SetonCoreException.Invalid::class.java) { result.getOrThrow() }
        bridge.shutdown()
    }

    @Test
    fun reviewLastsUntilTheContentChanges() = runTest {
        var bridge = open()
        val note = bridge.saveNote(SaveNoteInput(body = "body"))
        val other = bridge.saveNote(SaveNoteInput(body = "other"))
        assertEquals(2, bridge.listUnreviewedNotes(0).total)

        val reviewed = bridge.setNoteReviewed(note.id, true)
        assertNotNull(reviewed.reviewedAt)
        assertEquals(note.updatedAt, reviewed.updatedAt)
        bridge.shutdown()

        bridge = open()
        assertEquals(listOf(other.id), bridge.listUnreviewedNotes(10).notes.map { it.id })
        assertEquals(
            mapOf(note.id to true, other.id to false),
            bridge.listRecentNotes(10).associate { it.id to it.reviewed },
        )

        val tagged = SaveNoteInput(note.id, "body", listOf(ContextContent.Tag("tag")))
        assertEquals(reviewed.reviewedAt, bridge.saveNote(tagged).reviewedAt)
        assertNull(bridge.saveNote(tagged.copy(body = "edited")).reviewedAt)
        assertEquals(2, bridge.listUnreviewedNotes(1).total)

        bridge.deleteNote(note.id)
        assertEquals(1, bridge.listUnreviewedNotes(10).total)
        assertNotFound { bridge.setNoteReviewed(note.id, true) }
        bridge.shutdown()
    }

    @Test
    fun countsTagsAndPairsOnLiveNotes() = runTest {
        val bridge = open()
        suspend fun save(vararg tags: String) =
            bridge.saveNote(SaveNoteInput(body = "body", contexts = tags.map(ContextContent::Tag)))
        save("rust", "gpui")
        save("rust", "gpui")
        save("rust")
        bridge.deleteNote(save("gone", "rust").id)

        val vocabulary = bridge.tagVocabulary()
        assertEquals(setOf(KnownTag("rust", 3), KnownTag("gpui", 2)), vocabulary.tags.toSet())
        assertEquals(listOf(TagPair("gpui", "rust", 2)), vocabulary.pairs)
        bridge.shutdown()
    }

    @Test
    fun renamesAndDeletesTagsAsSetonCoreDoes() = runTest {
        var bridge = open()
        suspend fun save(vararg tags: String) =
            bridge.saveNote(SaveNoteInput(body = "body", contexts = tags.map(ContextContent::Tag)))
        suspend fun tag(label: String) = bridge.listTags().single { it.label == label }
        val note = save("Diseño", "gpui")
        save("diseño", "books")
        save("DISEÑO", "books")
        bridge.deleteNote(save("unused", "Diseño").id)
        assertEquals(
            mapOf(
                "Diseño" to (3L to listOf("books", "gpui")),
                "gpui" to (1L to listOf("Diseño")),
                "books" to (2L to listOf("Diseño")),
                "unused" to (0L to emptyList()),
            ),
            bridge.listTags().associate { it.label to (it.useCount to it.related) },
        )

        val renamed = tag("Diseño")
        assertInvalid { bridge.renameTag(renamed.id, "  ") }
        assertInvalid { bridge.renameTag(renamed.id, " GPUI ") }
        bridge.renameTag(renamed.id, "DISEÑO")
        bridge.renameTag(renamed.id, " craft ")
        assertNotFound { bridge.renameTag("missing", "other") }
        bridge.shutdown()

        bridge = open()
        assertEquals(renamed.copy(label = "craft"), tag("craft"))
        assertEquals(listOf("craft"), tag("gpui").related)
        // The same attachment with a new label, so an edit doesn't replace it.
        assertEquals(
            note.contexts.first().id to ContextContent.Tag("craft"),
            bridge.getNote(note.id).contexts.first().let { it.id to it.content },
        )
        assertEquals(3, bridge.searchNotes("", listOf("craft")).size)
        assertEquals(emptyList<Any>(), bridge.searchNotes("", listOf("diseño")))

        bridge.deleteTag(renamed.id)
        bridge.deleteTag(tag("unused").id)
        assertEquals(setOf("gpui", "books"), bridge.listTags().map { it.label }.toSet())
        assertEquals(emptyList<String>(), tag("gpui").related)
        assertEquals(listOf(ContextContent.Tag("gpui")), bridge.getNote(note.id).contexts.map { it.content })
        assertEquals(3, bridge.listRecentNotes(10).size)
        bridge.shutdown()
        assertEquals(2, query("SELECT 1 FROM sync_tombstones WHERE entity_type = 'text_context'").size)
    }

    @Test
    fun searchesBodiesTagsQuotesAndSources() = runTest {
        val bridge = open()
        suspend fun save(body: String, vararg contexts: ContextContent) =
            bridge.saveNote(SaveNoteInput(body = body, contexts = contexts.toList())).id
        suspend fun find(query: String, vararg tags: String) =
            bridge.searchNotes(query, tags.toList()).map { it.id }.toSet()

        val body = save("🚀 Una canción", ContextContent.Tag("Música"))
        val quoted = save("", ContextContent.Url("https://example.org", "Radio", "the song 🎵 ends"))
        val media = save("Loud", ContextContent.Source(label = "Songs", mediaArtist = "Björk"), ContextContent.Tag("música"))
        bridge.deleteNote(save("canción borrada"))

        assertEquals(setOf(body), find("cancion"))
        assertEquals(setOf(quoted, media), find("SONG"))
        assertEquals(setOf(media), find("bjork loud"))
        assertEquals(emptySet<String>(), find("ong"))
        assertEquals(emptySet<String>(), find("🚀"))
        assertEquals(emptySet<String>(), find(" "))

        assertEquals(setOf(body, media), find("", "MÚSICA"))
        assertEquals(setOf(media), find("song", "música"))
        assertEquals(emptySet<String>(), find("🚀", "música"))
        assertEquals(emptySet<String>(), find("", "música", "other"))

        val quote = bridge.searchNotes("song", emptyList()).single { it.id == quoted }
        assertEquals(HighlightedText("the song 🎵 ends", listOf(4..7)), quote.quote)
        assertNull(quote.source)
        assertEquals(
            HighlightedText("Songs Björk", listOf(6..10)),
            bridge.searchNotes("björk", emptyList()).single().source,
        )
        assertEquals(
            listOf(HighlightedText("Música", listOf(0..5))),
            bridge.searchNotes("musica", emptyList()).single { it.id == body }.tags,
        )
        bridge.shutdown()
    }

    @Test
    fun ranksTagsAsSetonCoreDoes() {
        val vocabulary = TagVocabulary(
            tags = listOf(
                KnownTag("Design", 9), KnownTag("sign", 1), KnownTag("signal", 2),
                KnownTag("Sixing", 5), KnownTag("books", 20), KnownTag("type", 1),
            ),
            pairs = listOf(TagPair("books", "type", 3)),
        )
        fun rank(query: String, vararg selected: String) = LocalTags.rank(query, selected.toList(), vocabulary)

        // Exact, prefix, substring, then letters in order.
        assertEquals(listOf("sign", "signal", "Design"), rank("Sign"))
        assertEquals(listOf("Sixing"), rank("sxg"))
        assertEquals(listOf("books", "Design", "Sixing", "signal", "sign", "type"), rank(""))
        assertEquals("type", rank("", "BOOKS").first())
        assertEquals(emptyList<String>(), rank("books", "Books"))
    }

    @Test
    fun findsInlineTagsAsSetonCoreDoes() {
        assertEquals(
            listOf("diseño", "a/b-c", "done"),
            LocalTags.extract(
                """
                # Heading about #diseño, and (#a/b-c) again #Diseño
                ```
                #fenced
                ```
                `#code` https://example.com/#anchor x#no #42 #1a2b3c #fa0 #done-
                """.trimIndent()
            ),
        )
    }

    private suspend fun assertInvalid(block: suspend () -> Unit) {
        val result = runCatching { block() }
        assertThrows(SetonCoreException.Invalid::class.java) { result.getOrThrow() }
    }

    private suspend fun assertNotFound(block: suspend () -> Unit) {
        val result = runCatching { block() }
        assertThrows(SetonCoreException.NotFound::class.java) { result.getOrThrow() }
    }
}
