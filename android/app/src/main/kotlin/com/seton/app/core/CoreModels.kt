package com.seton.app.core

import java.time.Instant

/** What a capture context holds. Mirrors `CaptureContextInput` in seton-core. */
sealed interface ContextContent {
    data class Tag(val label: String) : ContextContent

    data class Url(
        val url: String,
        val displayLabel: String? = null,
        val quote: String? = null,
    ) : ContextContent

    data class Source(
        val quote: String? = null,
        val label: String? = null,
        val uri: String? = null,
        val mediaArtist: String? = null,
        val mediaPositionMs: Long? = null,
    ) : ContextContent

    data class Image(val managedPath: String) : ContextContent
}

/** A persisted context. [id] is a UUID that survives edits which keep the context (#92). */
data class CaptureContext(
    val id: String,
    val content: ContextContent,
    val createdAt: Instant,
    val updatedAt: Instant,
)

data class NoteDetail(
    val id: String,
    val body: String,
    val createdAt: Instant,
    val updatedAt: Instant,
    val contexts: List<CaptureContext>,
)

data class RecentNote(
    val id: String,
    val preview: String,
    val updatedAt: Instant,
    val tags: List<String>,
)

/**
 * Creates the note, or replaces it if [noteId] exists. [contexts] is the whole
 * list: a stored context missing from it is removed.
 */
data class SaveNoteInput(
    val noteId: String? = null,
    val body: String,
    val contexts: List<ContextContent> = emptyList(),
)

enum class SyncState { Unpaired, Stopped, Running }

sealed class SetonCoreException(message: String, cause: Throwable? = null) :
    Exception(message, cause) {
    class NotFound(message: String) : SetonCoreException(message)
    class Invalid(message: String) : SetonCoreException(message)
    class Internal(message: String, cause: Throwable? = null) : SetonCoreException(message, cause)
}
