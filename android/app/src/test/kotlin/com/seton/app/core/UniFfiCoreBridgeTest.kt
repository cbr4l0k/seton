package com.seton.app.core

import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.seton_mobile.CaptureContext as FfiCaptureContext
import uniffi.seton_mobile.CaptureContextInput as FfiCaptureContextInput
import uniffi.seton_mobile.CaptureContextKind as FfiCaptureContextKind
import uniffi.seton_mobile.DayCount
import uniffi.seton_mobile.DayNotes as FfiDayNotes
import uniffi.seton_mobile.EditableTextContext
import uniffi.seton_mobile.HighlightedText as FfiHighlightedText
import uniffi.seton_mobile.KnownTextContext
import uniffi.seton_mobile.MobileCoreInterface
import uniffi.seton_mobile.MobileException
import uniffi.seton_mobile.NoteDetail as FfiNoteDetail
import uniffi.seton_mobile.NoteSearchResult
import uniffi.seton_mobile.RecentNote as FfiRecentNote
import uniffi.seton_mobile.ReviewNotes
import uniffi.seton_mobile.SaveNoteInput as FfiSaveNoteInput
import uniffi.seton_mobile.SyncBackend as FfiSyncBackend
import uniffi.seton_mobile.SyncConfiguration as FfiSyncConfiguration
import uniffi.seton_mobile.SyncNote
import uniffi.seton_mobile.SyncStatus as FfiSyncStatus
import uniffi.seton_mobile.SyncStatusInfo as FfiSyncStatusInfo
import uniffi.seton_mobile.SyncTickResult as FfiSyncTickResult
import uniffi.seton_mobile.TextContextRelationship
import uniffi.seton_mobile.Utf16Range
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
    fun mapsDayCountsAndDayNotes() = runTest {
        val bridge = UniFfiCoreBridge(FakeMobileCore())
        bridge.saveNote(SaveNoteInput("note-1", "body", listOf(ContextContent.Image("a.png"))))
        val first = LocalDate.of(2024, 2, 1)
        val last = LocalDate.of(2024, 2, 29)
        assertEquals(mapOf(first to 2, last to 1), bridge.countNotesByDay(first, last))

        val day = bridge.listNotesOnDay(last)
        assertEquals(last, day.date)
        assertEquals(201, day.total)
        assertEquals("note-1", day.notes.single().id)
        assertEquals(Instant.parse("2026-01-02T03:04:05Z"), day.notes.single().createdAt)
        assertEquals(setOf(ContextKind.Image), day.notes.single().contextKinds)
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
                pairs = listOf(TagPair("gpui", "Rust", 1), TagPair("books", "Rust", 2)),
            ),
            UniFfiCoreBridge(FakeMobileCore()).tagVocabulary(),
        )
    }

    @Test
    fun mapsStoredTagsWithTheirRelatedOnes() = runTest {
        assertEquals(
            listOf(
                StoredTag("1", "Rust", 3, listOf("books", "gpui")),
                StoredTag("2", "gpui", 1, listOf("Rust")),
                StoredTag("3", "books", 2, listOf("Rust")),
                StoredTag("4", "unused", 0),
            ),
            UniFfiCoreBridge(FakeMobileCore()).listTags(),
        )
    }

    @Test
    fun renamesAndDeletesTags() = runTest {
        val fake = FakeMobileCore()
        val bridge = UniFfiCoreBridge(fake)
        bridge.renameTag("1", "Oxide")
        bridge.deleteTag("2")
        assertEquals(listOf("1" to "Oxide", "2" to null), fake.tagWrites)

        fake.nextError = MobileException.Invalid("a text context with that label already exists")
        val duplicate = runCatching { bridge.renameTag("1", "gpui") }
        assertThrows(SetonCoreException.Invalid::class.java) { duplicate.getOrThrow() }
    }

    private fun hit(
        id: String,
        preview: FfiHighlightedText,
        matchedTags: List<FfiHighlightedText> = emptyList(),
        tags: List<String> = emptyList(),
    ) = NoteSearchResult(id, preview, null, "2026-01-02T04:05:06+00:00", matchedTags, tags, false)

    private fun ffi(text: String, vararg spans: Pair<Int, Int>) =
        FfiHighlightedText(text, spans.map { (start, end) -> Utf16Range(start, end) })

    @Test
    fun mapsSearchResultsAndTheirHighlights() = runTest {
        val fake = FakeMobileCore()
        val bridge = UniFfiCoreBridge(fake)
        bridge.saveNote(
            SaveNoteInput("note-1", "😀 café", listOf(ContextContent.Url("https://x.org", "Cafés", "Un café 🚀 solo")))
        )
        fake.onSearch = {
            listOf(
                hit(
                    "note-1",
                    // The last two don't fit the text, and must not reach the screen.
                    ffi("😀 café", 3 to 7, 5 to 99, 40 to 41),
                    listOf(ffi("Café tips", 0 to 4), ffi("Cafés", 0 to 5)),
                    listOf("other", "café tips"),
                )
            )
        }

        val result = bridge.searchNotes("cafe", emptyList()).single()
        assertEquals(HighlightedText("😀 café", listOf(3..6, 5..6)), result.preview)
        assertEquals(listOf(HighlightedText("other"), HighlightedText("Café tips", listOf(0..3))), result.tags)
        assertEquals(HighlightedText("Cafés", listOf(0..4)), result.source)
        assertEquals(HighlightedText("Un café 🚀 solo", listOf(3..6)), result.quote)
        assertEquals(setOf(ContextKind.Link, ContextKind.Quote), result.contextKinds)
        assertEquals(listOf("cafe"), fake.searches)
    }

    @Test
    fun filtersSearchesByTag() = runTest {
        val fake = FakeMobileCore()
        val bridge = UniFfiCoreBridge(fake)
        fake.onSearch = { listOf(hit("a", ffi("x"), tags = listOf("Rust", "gpui")), hit("b", ffi("x"), tags = listOf("rust"))) }
        assertEquals(listOf("a"), bridge.searchNotes("x", listOf("rust", "GPUI")).map { it.id })
        assertEquals(listOf("x"), fake.searches)

        // With a full page, a tagged note may have been cut off, so the tag joins the query.
        fake.onSearch = { query ->
            if (query == "x") {
                List(24) { hit("full-$it", ffi("x")) }
            } else {
                listOf(hit("late", ffi("x in rust", 0 to 1, 5 to 9), listOf(ffi("rust", 0 to 4)), listOf("rust")))
            }
        }
        val late = bridge.searchNotes("x", listOf("rust")).single()
        assertEquals("x rust", fake.searches.last())
        assertEquals(HighlightedText("x in rust", listOf(0..0)), late.preview)
        assertEquals(listOf(HighlightedText("rust")), late.tags)
        assertEquals(null, late.source)

        // No words to search for.
        fake.searches.clear()
        bridge.saveNote(SaveNoteInput("note-1", "body", listOf(ContextContent.Tag("rust"))))
        assertEquals(listOf("note-1"), bridge.searchNotes(" ", listOf("rust")).map { it.id })
        assertEquals(emptyList<Any>(), bridge.searchNotes("🚀", listOf("rust")))
        assertEquals(emptyList<String>(), fake.searches)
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

        fake.nextError = MobileException.SyncTransient("timeout")
        val transientErr = runCatching { bridge.syncNow() }
        assertThrows(SetonCoreException.SyncTransient::class.java) { transientErr.getOrThrow() }

        fake.nextError = MobileException.SyncUnauthorized("bad token")
        val authErr = runCatching { bridge.syncNow() }
        assertThrows(SetonCoreException.SyncUnauthorized::class.java) { authErr.getOrThrow() }

        fake.nextError = MobileException.SyncPermanent("corrupt")
        val permErr = runCatching { bridge.syncNow() }
        assertThrows(SetonCoreException.SyncPermanent::class.java) { permErr.getOrThrow() }
    }

    @Test
    fun mapsSyncConfigureTickStatusAndUnpair() = runTest {
        val fake = FakeMobileCore()
        val bridge = UniFfiCoreBridge(fake)

        val status = bridge.configureSync(
            SyncConfig(
                backend = SyncBackend.WebDav,
                serverUrl = "https://dav.example.com",
                mailboxId = "0123456789abcdef0123456789abcdef",
                secretB64u = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
                keyEpoch = 1,
                webDavAuth = WebDavAuth.Basic("alice", "secret"),
            )
        )
        assertTrue(status.paired)
        assertEquals(SyncState.Running, status.state)
        assertEquals(SyncBackend.WebDav, status.backend)
        assertEquals(SyncState.Running, bridge.syncState())

        val tick = bridge.syncNow()
        assertEquals(2L, tick.pushed)
        assertEquals(3L, tick.pulled)

        bridge.unpairSync()
        assertEquals(SyncState.Unpaired, bridge.syncState())
        assertTrue(!bridge.getSyncStatus().paired)
    }

    private class FakeMobileCore : MobileCoreInterface, AutoCloseable {
        var nextError: MobileException? = null
        var status: FfiSyncStatus = FfiSyncStatus.STOPPED
        var shutDown = false
        var noteReads = 0
        val searches = mutableListOf<String>()
        var onSearch: (String) -> List<NoteSearchResult> = { emptyList() }
        var closed = false
        val deletedIds = mutableListOf<String>()
        /** Each tag written to, with its new label, or null if it was deleted. */
        val tagWrites = mutableListOf<Pair<String, String?>>()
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

        private var configuredBackend: FfiSyncBackend? = null
        private var configuredUrl: String? = null
        private var configuredMailbox: String? = null

        override suspend fun configureSync(config: FfiSyncConfiguration): FfiSyncStatusInfo {
            checkError()
            configuredBackend = config.backend
            configuredUrl = config.serverUrl
            configuredMailbox = config.mailboxId
            status = FfiSyncStatus.RUNNING
            return getSyncStatus()
        }

        override suspend fun syncNow(): FfiSyncTickResult {
            checkError()
            return FfiSyncTickResult(
                pushed = 2uL,
                pulled = 3uL,
                conflicts = 0uL,
                trimmed = 1uL,
                lastSyncedAt = "2026-01-02T05:00:00Z",
            )
        }

        override suspend fun getSyncStatus(): FfiSyncStatusInfo {
            checkError()
            return FfiSyncStatusInfo(
                state = status,
                paired = configuredBackend != null,
                enabled = configuredBackend != null,
                deviceId = "device-1",
                mailboxId = configuredMailbox,
                backend = configuredBackend,
                serverUrl = configuredUrl,
                pendingOutboxCount = 0uL,
                unresolvedConflictCount = 0uL,
                lastSyncedAt = null,
                lastError = null,
            )
        }

        override suspend fun unpairSync() {
            checkError()
            configuredBackend = null
            configuredUrl = null
            configuredMailbox = null
            status = FfiSyncStatus.UNPAIRED
        }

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
                textContextRelationships = listOf(
                    TextContextRelationship("gpui", "Rust", 1),
                    TextContextRelationship("books", "Rust", 2),
                ),
                editableTextContexts = listOf(
                    EditableTextContext("1", "Rust", "rust", 3),
                    EditableTextContext("2", "gpui", "gpui", 1),
                    EditableTextContext("3", "books", "books", 2),
                    EditableTextContext("4", "unused", "unused", 0),
                ),
                unreviewedCount = 0u,
            )
        }
        override suspend fun deleteTextContext(id: String) {
            checkError()
            tagWrites += id to null
        }
        override suspend fun filterNotesByDay(date: String): FfiDayNotes {
            checkError()
            return FfiDayNotes(date, listRecentNotes(200u), 201u)
        }
        override suspend fun filterNotesByTextContexts(labels: List<String>): List<FfiRecentNote> =
            listRecentNotes(10u)
        override suspend fun getNoteForSync(noteId: String): SyncNote? = error("unused")
        override suspend fun listEditableTextContexts(): List<EditableTextContext> = error("unused")
        override suspend fun listNotesByReview(reviewed: Boolean?, limit: UInt, offset: UInt): ReviewNotes {
            val notes = listRecentNotes(limit).filter { it.reviewed == reviewed }
            return ReviewNotes(notes, notes.size.toUInt())
        }
        override suspend fun listUnreviewedNotes(): ReviewNotes = error("unused")
        override suspend fun noteCountsByDay(from: String, to: String): List<DayCount> {
            checkError()
            return listOf(DayCount(from, 2u), DayCount(to, 1u))
        }
        override suspend fun renameOrMergeTextContext(id: String, label: String): Boolean = error("unused")
        override suspend fun renameTextContext(id: String, label: String) {
            checkError()
            tagWrites += id to label
        }
        override suspend fun searchNotes(query: String): List<NoteSearchResult> {
            searches += query
            return onSearch(query)
        }
        override suspend fun setNoteReviewed(noteId: String, reviewed: Boolean): FfiNoteDetail =
            stored!!.copy(reviewedAt = if (reviewed) "2026-01-03T00:00:00+00:00" else null)
                .also { stored = it }
    }
}
