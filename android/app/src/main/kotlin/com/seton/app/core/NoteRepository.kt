package com.seton.app.core

import java.time.LocalDate
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** What the UI reads and writes notes through. */
class NoteRepository(
    private val core: SetonCoreClient,
    private val onLocalMutation: () -> Unit = {},
) {
    private val revision = MutableStateFlow(0)

    /** Emits now, and again after every change made here or pulled by sync. */
    val changes: Flow<Any> = revision

    /** Notifies observers (feed, calendar, tags, editor) that sync pulled remote changes. */
    fun notifyRemoteChanges() {
        revision.update(Int::inc)
    }

    suspend fun listRecentNotes(limit: Int): List<RecentNote> = core.listRecentNotes(limit)

    suspend fun listUnreviewedNotes(limit: Int): UnreviewedNotes = core.listUnreviewedNotes(limit)

    suspend fun setReviewed(noteId: String, reviewed: Boolean): NoteDetail =
        core.setNoteReviewed(noteId, reviewed).also {
            revision.update(Int::inc)
            onLocalMutation()
        }

    suspend fun getNote(noteId: String): NoteDetail = core.getNote(noteId)

    suspend fun searchNotes(query: String, tags: List<String> = emptyList()): List<NoteSearchResult> =
        core.searchNotes(query, tags)

    suspend fun countNotesByDay(from: LocalDate, to: LocalDate): Map<LocalDate, Int> =
        core.countNotesByDay(from, to)

    suspend fun listNotesOnDay(date: LocalDate): DayNotes = core.listNotesOnDay(date)

    suspend fun tagVocabulary(): TagVocabulary = core.tagVocabulary()

    suspend fun listTags(): List<StoredTag> = core.listTags()

    suspend fun renameTag(id: String, label: String) {
        core.renameTag(id, label)
        revision.update(Int::inc)
        onLocalMutation()
    }

    suspend fun deleteTag(id: String) {
        core.deleteTag(id)
        revision.update(Int::inc)
        onLocalMutation()
    }

    suspend fun rankTags(query: String, selected: List<String>, vocabulary: TagVocabulary): List<String> =
        core.rankTags(query, selected, vocabulary)

    suspend fun inlineTags(body: String): List<String> = core.inlineTags(body)

    suspend fun saveNote(input: SaveNoteInput): NoteDetail =
        core.saveNote(input).also {
            revision.update(Int::inc)
            onLocalMutation()
        }

    suspend fun deleteNote(noteId: String) {
        core.deleteNote(noteId)
        revision.update(Int::inc)
        onLocalMutation()
    }
}
