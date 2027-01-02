package com.seton.app.core

import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Owns the process's single core instance. It opens on first use, and every
 * call runs on [dispatcher], so any thread may call in.
 *
 * [filesDir] is a function because `Context.getFilesDir` itself touches disk.
 */
class SetonCoreClient(
    private val factory: SetonCoreBridge.Factory,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val filesDir: () -> File,
) {
    private val lifecycle = Mutex()
    private var bridge: SetonCoreBridge? = null

    suspend fun listRecentNotes(limit: Int = 50): List<RecentNote> = call { listRecentNotes(limit) }

    suspend fun listUnreviewedNotes(limit: Int = 50): UnreviewedNotes =
        call { listUnreviewedNotes(limit) }

    suspend fun setNoteReviewed(noteId: String, reviewed: Boolean): NoteDetail =
        call { setNoteReviewed(noteId, reviewed) }

    suspend fun getNote(noteId: String): NoteDetail = call { getNote(noteId) }

    suspend fun saveNote(input: SaveNoteInput): NoteDetail = call { saveNote(input) }

    suspend fun deleteNote(noteId: String) = call { deleteNote(noteId) }

    suspend fun searchNotes(query: String, tags: List<String> = emptyList()): List<NoteSearchResult> =
        call { searchNotes(query, tags) }

    suspend fun countNotesByDay(from: LocalDate, to: LocalDate): Map<LocalDate, Int> =
        call { countNotesByDay(from, to) }

    suspend fun listNotesOnDay(date: LocalDate): DayNotes = call { listNotesOnDay(date) }

    suspend fun tagVocabulary(): TagVocabulary = call { tagVocabulary() }

    suspend fun listTags(): List<StoredTag> = call { listTags() }

    suspend fun renameTag(id: String, label: String) = call { renameTag(id, label) }

    suspend fun deleteTag(id: String) = call { deleteTag(id) }

    suspend fun rankTags(query: String, selected: List<String>, vocabulary: TagVocabulary): List<String> =
        call { rankTags(query, selected, vocabulary) }

    suspend fun inlineTags(body: String): List<String> = call { inlineTags(body) }

    /** Does nothing until this device is paired. */
    suspend fun resumeSync() = call {
        if (syncState() == SyncState.Stopped) startSync()
    }

    suspend fun pauseSync() = call {
        if (syncState() == SyncState.Running) stopSync()
    }

    suspend fun parsePairingPayload(raw: String): ParsedPairingPayload =
        call { parsePairingPayload(raw) }

    suspend fun configureSync(config: SyncConfig): SyncStatusInfo =
        call { configureSync(config) }

    suspend fun syncNow(): SyncTickResult = call { syncNow() }

    suspend fun getSyncStatus(): SyncStatusInfo = call { getSyncStatus() }

    suspend fun unpairSync() = call { unpairSync() }

    /** Closes the core. A later call opens it again. */
    suspend fun shutdown() = withContext(dispatcher) {
        lifecycle.withLock {
            bridge?.shutdown()
            bridge = null
        }
    }

    private suspend fun <T> call(block: suspend SetonCoreBridge.() -> T): T =
        withContext(dispatcher) {
            val open = lifecycle.withLock {
                bridge ?: factory.open(filesDir()).also { bridge = it }
            }
            open.block()
        }
}
