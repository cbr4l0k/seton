package com.seton.app.core

import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SetonCoreClientTest {
    private val calls = CopyOnWriteArrayList<String>()
    private var sync = SyncState.Unpaired

    private fun record(call: String) {
        assertFalse("$call ran on the main thread", Looper.getMainLooper().isCurrentThread)
        calls += call
    }

    private val bridge = object : SetonCoreBridge {
        private val note = NoteDetail("id", "body", Instant.EPOCH, Instant.EPOCH, emptyList())

        override suspend fun listRecentNotes(limit: Int) = emptyList<RecentNote>().also { record("list") }
        override suspend fun listUnreviewedNotes(limit: Int) =
            UnreviewedNotes(emptyList(), 0).also { record("listUnreviewed") }
        override suspend fun setNoteReviewed(noteId: String, reviewed: Boolean) =
            note.also { record("review") }
        override suspend fun getNote(noteId: String) = note.also { record("get") }
        override suspend fun saveNote(input: SaveNoteInput) = note.also { record("save") }
        override suspend fun deleteNote(noteId: String) = record("delete")
        override suspend fun searchNotes(query: String, tags: List<String>) =
            emptyList<NoteSearchResult>().also { record("search") }
        override suspend fun countNotesByDay(from: LocalDate, to: LocalDate) =
            emptyMap<LocalDate, Int>().also { record("countByDay") }
        override suspend fun listNotesOnDay(date: LocalDate) =
            DayNotes(date, emptyList(), 0).also { record("listOnDay") }
        override suspend fun tagVocabulary() = TagVocabulary().also { record("vocabulary") }
        override suspend fun listTags() = emptyList<StoredTag>().also { record("listTags") }
        override suspend fun renameTag(id: String, label: String) = record("renameTag")
        override suspend fun deleteTag(id: String) = record("deleteTag")
        override suspend fun rankTags(query: String, selected: List<String>, vocabulary: TagVocabulary) =
            emptyList<String>().also { record("rank") }
        override suspend fun inlineTags(body: String) = emptyList<String>().also { record("inline") }
        override suspend fun syncState() = sync.also { record("syncState") }
        override suspend fun startSync() = record("startSync")
        override suspend fun stopSync() = record("stopSync")
        override suspend fun shutdown() = record("shutdown")
    }

    private val client = SetonCoreClient({ bridge.also { record("open") } }) {
        record("filesDir")
        File("unused")
    }

    @Test
    fun everyCallFromTheMainThreadRunsOffIt() = runBlocking {
        client.listRecentNotes()
        client.listUnreviewedNotes()
        client.setNoteReviewed("id", true)
        client.getNote("id")
        client.saveNote(SaveNoteInput(body = "body"))
        client.deleteNote("id")
        client.searchNotes("body")
        client.countNotesByDay(LocalDate.EPOCH, LocalDate.EPOCH)
        client.listNotesOnDay(LocalDate.EPOCH)
        client.tagVocabulary()
        client.listTags()
        client.renameTag("id", "label")
        client.deleteTag("id")
        client.rankTags("", emptyList(), TagVocabulary())
        client.inlineTags("body")
        client.shutdown()
        assertEquals(
            listOf(
                "filesDir", "open", "list", "listUnreviewed", "review", "get", "save", "delete",
                "search", "countByDay", "listOnDay", "vocabulary", "listTags", "renameTag", "deleteTag",
                "rank", "inline", "shutdown",
            ),
            calls,
        )
    }

    @Test
    fun concurrentFirstCallsShareOneCore() = runBlocking {
        List(20) { async { client.listRecentNotes() } }.awaitAll()
        assertEquals(1, calls.count { it == "open" })
    }

    @Test
    fun syncStaysDormantUntilPaired() = runBlocking {
        client.resumeSync()
        client.pauseSync()
        assertEquals(emptyList<String>(), calls.filter { it == "startSync" || it == "stopSync" })

        sync = SyncState.Stopped
        client.resumeSync()
        sync = SyncState.Running
        client.pauseSync()
        assertEquals(
            listOf("startSync", "stopSync"),
            calls.filter { it == "startSync" || it == "stopSync" },
        )
    }
}
