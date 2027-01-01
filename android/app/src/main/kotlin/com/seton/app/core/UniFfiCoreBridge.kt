package com.seton.app.core

import java.io.File
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.concurrent.ConcurrentHashMap
import uniffi.seton_mobile.CaptureContext as FfiCaptureContext
import uniffi.seton_mobile.CaptureContextInput as FfiCaptureContextInput
import uniffi.seton_mobile.CaptureContextKind as FfiCaptureContextKind
import uniffi.seton_mobile.KnownTextContext
import uniffi.seton_mobile.MobileCore
import uniffi.seton_mobile.MobileCoreInterface
import uniffi.seton_mobile.MobileException
import uniffi.seton_mobile.NoteDetail as FfiNoteDetail
import uniffi.seton_mobile.RecentNote as FfiRecentNote
import uniffi.seton_mobile.SaveNoteInput as FfiSaveNoteInput
import uniffi.seton_mobile.SyncStatus as FfiSyncStatus
import uniffi.seton_mobile.TextContextRelationship
import uniffi.seton_mobile.extractInlineTags
import uniffi.seton_mobile.rankTextContextSuggestions

/**
 * Production [SetonCoreBridge] backed by `crates/seton-mobile` UniFFI bindings.
 */
class UniFfiCoreBridge internal constructor(
    private val mobile: MobileCoreInterface,
) : SetonCoreBridge {
    private class CachedKinds(val updatedAt: String, val kinds: Set<ContextKind>)

    /** By note ID. The core's lists leave contexts out, so each note version is read once. */
    private val contextKinds = ConcurrentHashMap<String, CachedKinds>()

    override suspend fun listRecentNotes(limit: Int): List<RecentNote> = guarded {
        if (limit < 0) throw SetonCoreException.Invalid("limit must be non-negative")
        mobile.listRecentNotes(limit.toUInt()).map { toRecentNote(it) }
    }

    override suspend fun listUnreviewedNotes(limit: Int): UnreviewedNotes = guarded {
        if (limit < 0) throw SetonCoreException.Invalid("limit must be non-negative")
        val page = mobile.listNotesByReview(reviewed = false, limit = limit.toUInt(), offset = 0u)
        UnreviewedNotes(page.notes.map { toRecentNote(it) }, page.total.toInt())
    }

    override suspend fun setNoteReviewed(noteId: String, reviewed: Boolean): NoteDetail = guarded {
        toNoteDetail(mobile.setNoteReviewed(noteId, reviewed))
    }

    override suspend fun getNote(noteId: String): NoteDetail = guarded {
        toNoteDetail(mobile.getNote(noteId))
    }

    override suspend fun saveNote(input: SaveNoteInput): NoteDetail = guarded {
        val ffiInput = FfiSaveNoteInput(
            noteId = input.noteId,
            body = input.body,
            captureContexts = input.contexts.map(::toFfiContextInput),
            knownTags = null,
        )
        toNoteDetail(mobile.saveNote(ffiInput))
    }

    override suspend fun deleteNote(noteId: String) = guarded {
        mobile.deleteNote(noteId)
    }

    override suspend fun tagVocabulary(): TagVocabulary = guarded {
        val workspace = mobile.bootstrapWorkspace()
        TagVocabulary(
            tags = workspace.knownTextContexts.map { KnownTag(it.label, it.useCount) },
            pairs = workspace.textContextRelationships.map { TagPair(it.left, it.right, it.useCount) },
        )
    }

    override suspend fun rankTags(
        query: String,
        selected: List<String>,
        vocabulary: TagVocabulary,
    ): List<String> = rankTextContextSuggestions(
        query = query,
        selectedLabels = selected,
        knownTextContexts = vocabulary.tags.map { KnownTextContext(it.label, it.label.lowercase(), it.useCount) },
        textContextRelationships = vocabulary.pairs.map { TextContextRelationship(it.left, it.right, it.useCount) },
    ).map { it.label }

    override suspend fun inlineTags(body: String): List<String> = extractInlineTags(body)

    override suspend fun syncState(): SyncState = guarded {
        when (mobile.syncStatus()) {
            FfiSyncStatus.UNPAIRED -> SyncState.Unpaired
            FfiSyncStatus.STOPPED -> SyncState.Stopped
        }
    }

    override suspend fun startSync() = guarded {
        mobile.startSync()
        Unit
    }

    override suspend fun stopSync() = guarded {
        mobile.stopSync()
    }

    override suspend fun shutdown() = guarded {
        mobile.shutdown()
        if (mobile is AutoCloseable) {
            mobile.close()
        }
    }

    private suspend fun toRecentNote(note: FfiRecentNote) = RecentNote(
        id = note.id,
        preview = note.preview,
        updatedAt = parseTimestamp(note.updatedAt),
        tags = note.textContextLabels,
        reviewed = note.reviewed,
        contextKinds = contextKindsOf(note),
    )

    private suspend fun contextKindsOf(note: FfiRecentNote): Set<ContextKind> {
        contextKinds[note.id]?.let { if (it.updatedAt == note.updatedAt) return it.kinds }
        val kinds = try {
            mobile.getNote(note.id).captureContexts.map(::toCaptureContext).kinds()
        } catch (_: MobileException.NotFound) {
            return emptySet() // Deleted since it was listed.
        }
        contextKinds[note.id] = CachedKinds(note.updatedAt, kinds)
        return kinds
    }

    companion object : SetonCoreBridge.Factory {
        override suspend fun open(filesDir: File): SetonCoreBridge = guarded {
            filesDir.mkdirs()
            UniFfiCoreBridge(MobileCore.startWithPaths(filesDir.absolutePath))
        }

        private fun toNoteDetail(note: FfiNoteDetail): NoteDetail = NoteDetail(
            id = note.id,
            body = note.body,
            createdAt = parseTimestamp(note.createdAt),
            updatedAt = parseTimestamp(note.updatedAt),
            contexts = note.captureContexts.map(::toCaptureContext),
            reviewedAt = note.reviewedAt?.let(::parseTimestamp),
        )

        private fun toCaptureContext(ctx: FfiCaptureContext): CaptureContext = CaptureContext(
            id = ctx.id,
            content = when (ctx.kind) {
                FfiCaptureContextKind.TEXT -> ContextContent.Tag(
                    label = ctx.textValue.orEmpty(),
                )
                FfiCaptureContextKind.URL -> ContextContent.Url(
                    url = ctx.urlValue.orEmpty(),
                    displayLabel = ctx.displayLabel,
                    quote = ctx.quote,
                )
                FfiCaptureContextKind.SOURCE -> ContextContent.Source(
                    quote = ctx.quote,
                    label = ctx.displayLabel,
                    uri = ctx.sourceUri,
                    mediaArtist = ctx.mediaArtist,
                    mediaPositionMs = ctx.mediaPositionMs,
                )
                FfiCaptureContextKind.IMAGE -> ContextContent.Image(
                    managedPath = ctx.managedPath.orEmpty(),
                )
            },
            createdAt = parseTimestamp(ctx.createdAt),
            updatedAt = parseTimestamp(ctx.updatedAt),
        )

        private fun toFfiContextInput(content: ContextContent): FfiCaptureContextInput =
            when (content) {
                is ContextContent.Tag -> FfiCaptureContextInput.Text(text = content.label)
                is ContextContent.Url -> FfiCaptureContextInput.Url(
                    url = content.url,
                    displayLabel = content.displayLabel,
                    quote = content.quote,
                )
                is ContextContent.Source -> FfiCaptureContextInput.Source(
                    quote = content.quote,
                    label = content.label,
                    uri = content.uri,
                    mediaArtist = content.mediaArtist,
                    mediaPositionMs = content.mediaPositionMs,
                )
                is ContextContent.Image -> FfiCaptureContextInput.ImageManaged(
                    managedPath = content.managedPath,
                )
            }

        private fun parseTimestamp(raw: String): Instant =
            OffsetDateTime.parse(raw).toInstant()

        private inline fun <T> guarded(block: () -> T): T =
            try {
                block()
            } catch (e: MobileException.NotFound) {
                throw SetonCoreException.NotFound(e.message ?: "Not found")
            } catch (e: MobileException.Invalid) {
                throw SetonCoreException.Invalid(e.message ?: "Invalid input")
            } catch (e: MobileException) {
                throw SetonCoreException.Internal(e.message ?: "Core error", e)
            } catch (e: DateTimeParseException) {
                throw SetonCoreException.Internal("Invalid timestamp from core", e)
            }
    }
}
