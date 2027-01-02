package com.seton.app.core

import java.io.File
import java.time.LocalDate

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

    /**
     * The best matches for [query] in bodies, tags, quotes and sources, on notes
     * that have all of [tags]. A blank [query] finds every note with those tags.
     */
    suspend fun searchNotes(query: String, tags: List<String>): List<NoteSearchResult>

    /**
     * How many notes were created on each day from [from] to [to], both included.
     * Days are in the phone's time zone. Days without notes are left out.
     */
    suspend fun countNotesByDay(from: LocalDate, to: LocalDate): Map<LocalDate, Int>

    /** The notes [countNotesByDay] counts for [date]. */
    suspend fun listNotesOnDay(date: LocalDate): DayNotes

    suspend fun tagVocabulary(): TagVocabulary

    /** Every tag, including those no note has any more. */
    suspend fun listTags(): List<StoredTag>

    /**
     * Changes the label on every note that has the tag. `#tags` written in a note's text stay as they are.
     * [SetonCoreException.Invalid] if [label] is blank or belongs to another tag.
     */
    suspend fun renameTag(id: String, label: String)

    /** Takes the tag off every note. The notes stay. */
    suspend fun deleteTag(id: String)

    /**
     * The best few labels for [query], or the most used if it is blank. Leaves out
     * [selected] and favors tags that often go with them. Doesn't read storage.
     */
    suspend fun rankTags(query: String, selected: List<String>, vocabulary: TagVocabulary): List<String>

    /** The `#tags` written in [body], without the `#`. Doesn't read storage. */
    suspend fun inlineTags(body: String): List<String>

    /** Must answer from local state, without touching the network. */
    suspend fun syncState(): SyncState

    /** Only called once paired. */
    suspend fun startSync()

    suspend fun stopSync()

    /** Parses a `seton-sync://v1?...` pairing URI without touching storage or network. */
    suspend fun parsePairingPayload(raw: String): ParsedPairingPayload =
        throw SetonCoreException.Invalid("Pairing is not supported by this bridge")

    /** Configures sync in core without performing network I/O. */
    suspend fun configureSync(config: SyncConfig): SyncStatusInfo =
        throw SetonCoreException.Invalid("Sync configuration is not supported by this bridge")

    /** Executes one sync tick against the configured transport. */
    suspend fun syncNow(): SyncTickResult =
        throw SetonCoreException.Invalid("Sync is not configured")

    /** Reads local sync status without touching the network. */
    suspend fun getSyncStatus(): SyncStatusInfo = SyncStatusInfo(
        state = SyncState.Unpaired,
        paired = false,
        enabled = false,
        deviceId = "",
        mailboxId = null,
        backend = null,
        serverUrl = null,
        pendingOutboxCount = 0L,
        unresolvedConflictCount = 0L,
        lastSyncedAt = null,
        lastError = null,
    )

    /** Clears sync configuration, outbox, and mailbox binding. */
    suspend fun unpairSync() = Unit

    suspend fun shutdown()
}
