package com.seton.app.core

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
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

    private suspend fun assertNotFound(block: suspend () -> Unit) {
        val result = runCatching { block() }
        assertThrows(SetonCoreException.NotFound::class.java) { result.getOrThrow() }
    }
}
