package com.seton.app.core

import java.time.Instant
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.seton_mobile.CaptureContext as FfiCaptureContext
import uniffi.seton_mobile.CaptureContextInput as FfiCaptureContextInput
import uniffi.seton_mobile.CaptureContextKind as FfiCaptureContextKind
import uniffi.seton_mobile.DayCount
import uniffi.seton_mobile.DayNotes
import uniffi.seton_mobile.EditableTextContext
import uniffi.seton_mobile.KnownTextContext
import uniffi.seton_mobile.MobileCoreInterface
import uniffi.seton_mobile.MobileException
import uniffi.seton_mobile.NoteDetail as FfiNoteDetail
import uniffi.seton_mobile.NoteSearchResult
import uniffi.seton_mobile.RecentNote as FfiRecentNote
import uniffi.seton_mobile.ReviewNotes
import uniffi.seton_mobile.SaveNoteInput as FfiSaveNoteInput
import uniffi.seton_mobile.SyncNote
import uniffi.seton_mobile.SyncStatus as FfiSyncStatus
import uniffi.seton_mobile.TextContextRelationship
import uniffi.seton_mobile.WorkspaceBootstrap

class UniFfiCoreBridgeTest {

    @Test
    fun mapsNotesContextsAndTimestamps() = runTest {
        val fake = FakeMobileCore()
        val bridge = UniFfiCoreBridge(fake)

        val saved = bridge.saveNote(
            SaveNoteInput(
                noteId = "note-1",
                body = "Field notes",
                contexts = listOf(
                    ContextContent.Tag("rust"),
                    ContextContent.Url("https://example.org", "Example", "excerpt"),
                    ContextContent.Source(
                        quote = "line",
                        label = "Track",
                        uri = "spotify:track:1",
                        mediaArtist = "Artist",
                        mediaPositionMs = 42_000L,
                    ),
                    ContextContent.Image("images/photo.jpg"),
                ),
            )
        )

        assertEquals("note-1", saved.id)
        assertEquals("Field notes", saved.body)
        assertEquals(Instant.parse("2026-01-02T03:04:05Z"), saved.createdAt)
        assertEquals(Instant.parse("2026-01-02T04:05:06Z"), saved.updatedAt)
        assertEquals(
            listOf(
                ContextContent.Tag("rust"),
                ContextContent.Url("https://example.org", "Example", "excerpt"),
                ContextContent.Source(
                    quote = "line",
                    label = "Track",
                    uri = "spotify:track:1",
                    mediaArtist = "Artist",
                    mediaPositionMs = 42_000L,
                ),
                ContextContent.Image("images/photo.jpg"),
            ),
            saved.contexts.map { it.content },
        )

        val recent = bridge.listRecentNotes(10)
        assertEquals(1, recent.size)
        assertEquals("note-1", recent.single().id)
        assertEquals(listOf("rust"), recent.single().tags)
        assertEquals(Instant.parse("2026-01-02T04:05:06Z"), recent.single().updatedAt)

        assertEquals(
            setOf(ContextKind.Link, ContextKind.Quote, ContextKind.Image, ContextKind.Media),
            recent.single().contextKinds,
        )

        assertEquals(saved, bridge.getNote("note-1"))

        bridge.deleteNote("note-1")
        assertEquals(listOf("note-1"), fake.deletedIds)
    }

    @Test
    fun listsUnreviewedNotesAndReviewsThem() = runTest {
        val fake = FakeMobileCore()
        val bridge = UniFfiCoreBridge(fake)
        bridge.saveNote(SaveNoteInput("note-1", "body", listOf(ContextContent.Image("a.png"))))

        val page = bridge.listUnreviewedNotes(10)
        assertEquals(1, page.total)
        assertEquals("note-1", page.notes.single().id)
        assertEquals(setOf(ContextKind.Image), page.notes.single().contextKinds)

        bridge.listRecentNotes(10)
        assertEquals("contexts are read once per note version", 1, fake.noteReads)

        assertEquals(
            Instant.parse("2026-01-03T00:00:00Z"),
            bridge.setNoteReviewed("note-1", true).reviewedAt,
        )
        assertEquals(UnreviewedNotes(emptyList(), 0), bridge.listUnreviewedNotes(10))
        assertTrue(bridge.listRecentNotes(10).single().reviewed)
    }

    @Test
    fun mapsTheTagVocabulary() = runTest {
        assertEquals(
            TagVocabulary(
                tags = listOf(KnownTag("Rust", 3), KnownTag("gpui", 1)),
                pairs = listOf(TagPair("gpui", "Rust", 1)),
            ),
            UniFfiCoreBridge(FakeMobileCore()).tagVocabulary(),
        )
    }

    @Test
    fun mapsSyncStateAndLifecycle() = runTest {
        val fake = FakeMobileCore()
        val bridge = UniFfiCoreBridge(fake)

        assertEquals(SyncState.Stopped, bridge.syncState())
        bridge.startSync()
        assertEquals(SyncState.Unpaired, bridge.syncState())
        bridge.stopSync()
        assertEquals(SyncState.Stopped, bridge.syncState())

        bridge.shutdown()
        assertTrue(fake.shutDown)
        assertTrue(fake.closed)
    }

    @Test
    fun translatesMobileExceptions() = runTest {
        val fake = FakeMobileCore().apply {
            nextError = MobileException.NotFound("missing")
        }
        val bridge = UniFfiCoreBridge(fake)

        val notFound = runCatching { bridge.getNote("missing") }
        assertThrows(SetonCoreException.NotFound::class.java) { notFound.getOrThrow() }

        fake.nextError = MobileException.Invalid("empty body")
        val invalid = runCatching { bridge.saveNote(SaveNoteInput(body = "")) }
        assertThrows(SetonCoreException.Invalid::class.java) { invalid.getOrThrow() }

        fake.nextError = MobileException.Database("disk full")
        val internal = runCatching { bridge.listRecentNotes(5) }
        assertThrows(SetonCoreException.Internal::class.java) { internal.getOrThrow() }
    }

    private class FakeMobileCore : MobileCoreInterface, AutoCloseable {
        var nextError: MobileException? = null
        var status: FfiSyncStatus = FfiSyncStatus.STOPPED
        var shutDown = false
        var noteReads = 0
        var closed = false
        val deletedIds = mutableListOf<String>()
        private var stored: FfiNoteDetail? = null

        private fun checkError() {
            nextError?.let { throw it }
        }

        override suspend fun saveNote(input: FfiSaveNoteInput): FfiNoteDetail {
            checkError()
            val id = input.noteId ?: "generated-id"
            val contexts = input.captureContexts.mapIndexed { index, ctx ->
                when (ctx) {
                    is FfiCaptureContextInput.Text -> FfiCaptureContext(
                        id = "ctx-$index",
                        noteId = id,
                        kind = FfiCaptureContextKind.TEXT,
                        textContextId = "tc-$index",
                        textValue = ctx.text,
                        urlValue = null,
                        displayLabel = null,
                        quote = null,
                        sourceUri = null,
                        mediaArtist = null,
                        mediaPositionMs = null,
                        urlTitleStatus = null,
                        urlTitleError = null,
                        urlTitleFetchedAt = null,
                        sourcePath = null,
                        managedPath = null,
                        contentHash = null,
                        createdAt = "2026-01-02T03:04:05+00:00",
                        updatedAt = "2026-01-02T04:05:06+00:00",
                    )
                    is FfiCaptureContextInput.Url -> FfiCaptureContext(
                        id = "ctx-$index",
                        noteId = id,
                        kind = FfiCaptureContextKind.URL,
                        textContextId = null,
                        textValue = null,
                        urlValue = ctx.url,
                        displayLabel = ctx.displayLabel,
                        quote = ctx.quote,
                        sourceUri = null,
                        mediaArtist = null,
                        mediaPositionMs = null,
                        urlTitleStatus = null,
                        urlTitleError = null,
                        urlTitleFetchedAt = null,
                        sourcePath = null,
                        managedPath = null,
                        contentHash = null,
                        createdAt = "2026-01-02T03:04:05+00:00",
                        updatedAt = "2026-01-02T04:05:06+00:00",
                    )
                    is FfiCaptureContextInput.Source -> FfiCaptureContext(
                        id = "ctx-$index",
                        noteId = id,
                        kind = FfiCaptureContextKind.SOURCE,
                        textContextId = null,
                        textValue = null,
                        urlValue = null,
                        displayLabel = ctx.label,
                        quote = ctx.quote,
                        sourceUri = ctx.uri,
                        mediaArtist = ctx.mediaArtist,
                        mediaPositionMs = ctx.mediaPositionMs,
                        urlTitleStatus = null,
                        urlTitleError = null,
                        urlTitleFetchedAt = null,
                        sourcePath = null,
                        managedPath = null,
                        contentHash = null,
                        createdAt = "2026-01-02T03:04:05+00:00",
                        updatedAt = "2026-01-02T04:05:06+00:00",
                    )
                    is FfiCaptureContextInput.ImageManaged -> FfiCaptureContext(
                        id = "ctx-$index",
                        noteId = id,
                        kind = FfiCaptureContextKind.IMAGE,
                        textContextId = null,
                        textValue = null,
                        urlValue = null,
                        displayLabel = null,
                        quote = null,
                        sourceUri = null,
                        mediaArtist = null,
                        mediaPositionMs = null,
                        urlTitleStatus = null,
                        urlTitleError = null,
                        urlTitleFetchedAt = null,
                        sourcePath = null,
                        managedPath = ctx.managedPath,
                        contentHash = null,
                        createdAt = "2026-01-02T03:04:05+00:00",
                        updatedAt = "2026-01-02T04:05:06+00:00",
                    )
                    else -> error("unexpected input: $ctx")
                }
            }
            return FfiNoteDetail(
                id = id,
                body = input.body,
                contentHash = "hash",
                reviewedAt = null,
                lastOpenedAt = null,
                createdAt = "2026-01-02T03:04:05+00:00",
                updatedAt = "2026-01-02T04:05:06+00:00",
                captureContexts = contexts,
            ).also { stored = it }
        }

        override suspend fun getNote(noteId: String): FfiNoteDetail {
            checkError()
            noteReads++
            return stored?.takeIf { it.id == noteId } ?: throw MobileException.NotFound(noteId)
        }

        override suspend fun deleteNote(noteId: String) {
            checkError()
            deletedIds += noteId
        }

        override suspend fun listRecentNotes(limit: UInt): List<FfiRecentNote> {
            checkError()
            val note = stored ?: return emptyList()
            return listOf(
                FfiRecentNote(
                    id = note.id,
                    preview = note.body,
                    lastOpenedAt = note.lastOpenedAt,
                    createdAt = note.createdAt,
                    updatedAt = note.updatedAt,
                    textContextLabels = note.captureContexts.mapNotNull { it.textValue },
                    reviewed = note.reviewedAt != null,
                )
            )
        }

        override fun startSync(): FfiSyncStatus {
            checkError()
            status = FfiSyncStatus.UNPAIRED
            return status
        }

        override fun stopSync() {
            checkError()
            status = FfiSyncStatus.STOPPED
        }

        override fun syncStatus(): FfiSyncStatus {
            checkError()
            return status
        }

        override fun triggerSync(): FfiSyncStatus = syncStatus()

        override fun shutdown() {
            shutDown = true
        }

        override fun close() {
            closed = true
        }

        override suspend fun assignTags(
            noteId: String,
            expectedUpdatedAt: String,
            labels: List<String>,
            markReviewed: Boolean,
        ): FfiNoteDetail = error("unused")

        override suspend fun bootstrapWorkspace(): WorkspaceBootstrap {
            checkError()
            return WorkspaceBootstrap(
                history = emptyList(),
                knownTextContexts = listOf(KnownTextContext("Rust", "rust", 3), KnownTextContext("gpui", "gpui", 1)),
                textContextRelationships = listOf(TextContextRelationship("gpui", "Rust", 1)),
                editableTextContexts = emptyList(),
                unreviewedCount = 0u,
            )
        }
        override suspend fun deleteTextContext(id: String) = error("unused")
        override suspend fun filterNotesByDay(date: String): DayNotes = error("unused")
        override suspend fun filterNotesByTextContexts(labels: List<String>): List<FfiRecentNote> = error("unused")
        override suspend fun getNoteForSync(noteId: String): SyncNote? = error("unused")
        override suspend fun listEditableTextContexts(): List<EditableTextContext> = error("unused")
        override suspend fun listNotesByReview(reviewed: Boolean?, limit: UInt, offset: UInt): ReviewNotes {
            val notes = listRecentNotes(limit).filter { it.reviewed == reviewed }
            return ReviewNotes(notes, notes.size.toUInt())
        }
        override suspend fun listUnreviewedNotes(): ReviewNotes = error("unused")
        override suspend fun noteCountsByDay(from: String, to: String): List<DayCount> = error("unused")
        override suspend fun renameOrMergeTextContext(id: String, label: String): Boolean = error("unused")
        override suspend fun renameTextContext(id: String, label: String) = error("unused")
        override suspend fun searchNotes(query: String): List<NoteSearchResult> = error("unused")
        override suspend fun setNoteReviewed(noteId: String, reviewed: Boolean): FfiNoteDetail =
            stored!!.copy(reviewedAt = if (reviewed) "2026-01-03T00:00:00+00:00" else null)
                .also { stored = it }
    }
}
