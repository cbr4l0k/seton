package com.seton.app.core

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/** What the UI reads and writes notes through. */
class NoteRepository(private val core: SetonCoreClient) {
    private val revision = MutableStateFlow(0)

    /** Reloads after every change made here. Fails with [SetonCoreException]. */
    val recentNotes: Flow<List<RecentNote>> = revision.map { core.listRecentNotes() }

    suspend fun getNote(noteId: String): NoteDetail = core.getNote(noteId)

    suspend fun saveNote(input: SaveNoteInput): NoteDetail =
        core.saveNote(input).also { revision.update(Int::inc) }

    suspend fun deleteNote(noteId: String) {
        core.deleteNote(noteId)
        revision.update(Int::inc)
    }
}
