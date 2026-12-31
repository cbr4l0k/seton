package com.seton.app.core

import java.io.File

/**
 * The seam between the app and seton-core. #62 adds an implementation that
 * delegates to the UniFFI bindings and swaps the [Factory] in `AppContainer`.
 *
 * Calls may block. Only [SetonCoreClient] should use this, as it moves every
 * call off the main thread. Implementations throw nothing but
 * [SetonCoreException].
 */
interface SetonCoreBridge {
    fun interface Factory {
        /** Opens the core on [filesDir], the counterpart of `AppPaths::from_root`. */
        suspend fun open(filesDir: File): SetonCoreBridge
    }

    suspend fun listRecentNotes(limit: Int): List<RecentNote>

    /** Newest first. A [limit] of 0 only counts. */
    suspend fun listUnreviewedNotes(limit: Int): UnreviewedNotes

    /** Leaves `updatedAt` alone. */
    suspend fun setNoteReviewed(noteId: String, reviewed: Boolean): NoteDetail

    suspend fun getNote(noteId: String): NoteDetail

    suspend fun saveNote(input: SaveNoteInput): NoteDetail

    /** Leaves a tombstone so the deletion can sync. The ID can't be saved to again. */
    suspend fun deleteNote(noteId: String)

    /** Must answer from local state, without touching the network. */
    suspend fun syncState(): SyncState

    /** Only called once paired. */
    suspend fun startSync()

    suspend fun stopSync()

    suspend fun shutdown()
}
