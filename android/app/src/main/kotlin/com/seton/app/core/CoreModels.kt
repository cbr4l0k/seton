package com.seton.app.core

import java.time.Instant
import java.time.LocalDate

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
    /** Null until reviewed. The core clears it when the body or a non-tag context changes. */
    val reviewedAt: Instant? = null,
)

/** What a note carries besides its words and tags. */
enum class ContextKind { Link, Quote, Image, Media }

data class RecentNote(
    val id: String,
    val preview: String,
    val createdAt: Instant,
    val updatedAt: Instant,
    val tags: List<String>,
    val reviewed: Boolean = false,
    val contextKinds: Set<ContextKind> = emptySet(),
)

/** [total] counts every unreviewed note, not only the ones in [notes]. */
data class UnreviewedNotes(val notes: List<RecentNote>, val total: Int)

/** The notes created on [date], newest first. [total] counts them all, not only the ones in [notes]. */
data class DayNotes(val date: LocalDate, val notes: List<RecentNote>, val total: Int)

/** [highlights] are UTF-16 offsets into [text]. */
data class HighlightedText(val text: String, val highlights: List<IntRange> = emptyList())

/** A note that matches a search, and where. */
data class NoteSearchResult(
    val id: String,
    /** The part of the body around the match, or its start if the match is elsewhere. */
    val preview: HighlightedText,
    val updatedAt: Instant,
    /** Every tag on the note, highlighted or not. */
    val tags: List<HighlightedText>,
    /** The passage that matches, if a quote does. */
    val quote: HighlightedText? = null,
    /** The link or source that matches, if one does. */
    val source: HighlightedText? = null,
    val reviewed: Boolean = false,
    val contextKinds: Set<ContextKind> = emptySet(),
)

internal fun List<CaptureContext>.quotes(): List<String> = mapNotNull {
    when (val content = it.content) {
        is ContextContent.Url -> content.quote
        is ContextContent.Source -> content.quote
        else -> null
    }
}

internal fun List<CaptureContext>.kinds(): Set<ContextKind> = flatMapTo(sortedSetOf()) {
    when (val content = it.content) {
        is ContextContent.Tag -> emptyList()
        is ContextContent.Image -> listOf(ContextKind.Image)
        is ContextContent.Url ->
            listOfNotNull(ContextKind.Link, ContextKind.Quote.takeUnless { content.quote.isNullOrBlank() })
        is ContextContent.Source -> listOfNotNull(
            when {
                content.mediaArtist != null || content.mediaPositionMs != null -> ContextKind.Media
                content.uri != null -> ContextKind.Link
                else -> null
            },
            ContextKind.Quote.takeUnless { content.quote.isNullOrBlank() },
        )
    }
}

/**
 * Creates the note, or replaces it if [noteId] exists. [contexts] is the whole
 * list: a stored context missing from it is removed.
 */
data class SaveNoteInput(
    val noteId: String? = null,
    val body: String,
    val contexts: List<ContextContent> = emptyList(),
)

/** Labels are unique when lowercased. */
data class KnownTag(val label: String, val useCount: Long)

/** Two tags that appear on the same [useCount] notes. */
data class TagPair(val left: String, val right: String, val useCount: Long)

/** Every tag in use, and which go together. Ranking reads it instead of storage. */
data class TagVocabulary(val tags: List<KnownTag> = emptyList(), val pairs: List<TagPair> = emptyList())

/** A tag as it can be managed. The [id] outlives renaming. Labels are unique when lowercased. */
data class StoredTag(
    val id: String,
    val label: String,
    /** How many notes have it. A tag stays at 0 until it is deleted. */
    val useCount: Long,
    /** The tags it shares notes with, most often first. */
    val related: List<String> = emptyList(),
)

/** By lowercased label, the labels each tag shares notes with, most often first. */
internal fun List<TagPair>.related(): Map<String, List<String>> =
    flatMap { listOf(Triple(it.left, it.right, it.useCount), Triple(it.right, it.left, it.useCount)) }
        .sortedWith(compareByDescending<Triple<String, String, Long>> { it.third }.thenBy { it.second.lowercase() })
        .groupBy({ it.first.lowercase() }, { it.second })

enum class SyncState { Unpaired, Stopped, Running }

enum class SyncBackend { Relay, WebDav }

sealed interface WebDavAuth {
    data object None : WebDavAuth

    data class Basic(val username: String, val password: String) : WebDavAuth {
        override fun toString(): String = "WebDavAuth.Basic(username=$username, password=[REDACTED])"
    }

    data class Bearer(val token: String) : WebDavAuth {
        override fun toString(): String = "WebDavAuth.Bearer(token=[REDACTED])"
    }
}

data class ParsedPairingPayload(
    val backend: SyncBackend,
    val serverUrl: String,
    val mailboxId: String,
    val secretB64u: String,
    val keyEpoch: Int,
    val spkiPinB64u: String? = null,
) {
    override fun toString(): String =
        "ParsedPairingPayload(backend=$backend, serverUrl=$serverUrl, mailboxId=$mailboxId, secretB64u=[REDACTED], keyEpoch=$keyEpoch, spkiPinB64u=$spkiPinB64u)"
}

data class SyncConfig(
    val backend: SyncBackend,
    val serverUrl: String,
    val mailboxId: String,
    val secretB64u: String,
    val keyEpoch: Int = 1,
    val webDavAuth: WebDavAuth = WebDavAuth.None,
    val customRootCaPem: String? = null,
    val spkiPinB64u: String? = null,
    val allowInsecureLoopbackHttp: Boolean = false,
) {
    override fun toString(): String =
        "SyncConfig(backend=$backend, serverUrl=$serverUrl, mailboxId=$mailboxId, secretB64u=[REDACTED], keyEpoch=$keyEpoch, webDavAuth=$webDavAuth, hasCustomCa=${!customRootCaPem.isNullOrBlank()}, hasSpkiPin=${!spkiPinB64u.isNullOrBlank()})"
}

data class SyncTickResult(
    val pushed: Long,
    val pulled: Long,
    val conflicts: Long,
    val trimmed: Long,
    val lastSyncedAt: String,
)

data class SyncStatusInfo(
    val state: SyncState,
    val paired: Boolean,
    val enabled: Boolean,
    val deviceId: String,
    val mailboxId: String?,
    val backend: SyncBackend?,
    val serverUrl: String?,
    val pendingOutboxCount: Long,
    val unresolvedConflictCount: Long,
    val lastSyncedAt: String?,
    val lastError: String?,
)

sealed class SetonCoreException(message: String, cause: Throwable? = null) :
    Exception(message, cause) {
    class NotFound(message: String) : SetonCoreException(message)
    class Invalid(message: String) : SetonCoreException(message)
    class SyncTransient(message: String, cause: Throwable? = null) : SetonCoreException(message, cause)
    class SyncUnauthorized(message: String, cause: Throwable? = null) : SetonCoreException(message, cause)
    class SyncPermanent(message: String, cause: Throwable? = null) : SetonCoreException(message, cause)
    class Internal(message: String, cause: Throwable? = null) : SetonCoreException(message, cause)
}
