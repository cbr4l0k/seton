package com.seton.app.core

import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.concurrent.ConcurrentHashMap
import uniffi.seton_mobile.CaptureContext as FfiCaptureContext
import uniffi.seton_mobile.CaptureContextInput as FfiCaptureContextInput
import uniffi.seton_mobile.CaptureContextKind as FfiCaptureContextKind
import uniffi.seton_mobile.HighlightedText as FfiHighlightedText
import uniffi.seton_mobile.KnownTextContext
import uniffi.seton_mobile.MobileCore
import uniffi.seton_mobile.MobileCoreInterface
import uniffi.seton_mobile.MobileException
import uniffi.seton_mobile.NoteDetail as FfiNoteDetail
import uniffi.seton_mobile.NoteSearchResult as FfiNoteSearchResult
import uniffi.seton_mobile.ParsedPairingPayload as FfiParsedPairingPayload
import uniffi.seton_mobile.RecentNote as FfiRecentNote
import uniffi.seton_mobile.SaveNoteInput as FfiSaveNoteInput
import uniffi.seton_mobile.SyncBackend as FfiSyncBackend
import uniffi.seton_mobile.SyncConfiguration as FfiSyncConfiguration
import uniffi.seton_mobile.SyncStatus as FfiSyncStatus
import uniffi.seton_mobile.SyncStatusInfo as FfiSyncStatusInfo
import uniffi.seton_mobile.SyncTickResult as FfiSyncTickResult
import uniffi.seton_mobile.TextContextRelationship
import uniffi.seton_mobile.WebDavAuth as FfiWebDavAuth
import uniffi.seton_mobile.extractInlineTags
import uniffi.seton_mobile.parsePairingPayload as ffiParsePairingPayload
import uniffi.seton_mobile.rankTextContextSuggestions

/**
 * Production [SetonCoreBridge] backed by `crates/seton-mobile` UniFFI bindings.
 */
class UniFfiCoreBridge internal constructor(
    private val mobile: MobileCoreInterface,
) : SetonCoreBridge {
    private class CachedContexts(val updatedAt: String, val kinds: Set<ContextKind>, val quotes: List<String>)

    /** By note ID. The core's lists leave contexts out, so each note version is read once. */
    private val cachedContexts = ConcurrentHashMap<String, CachedContexts>()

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

    override suspend fun searchNotes(query: String, tags: List<String>): List<NoteSearchResult> = guarded {
        if (query.isBlank()) {
            // The core answers an empty list for no tags at all.
            return@guarded mobile.filterNotesByTextContexts(tags).map { toRecentNote(it).toSearchResult() }
        }
        val words = SearchWords(query)
        if (words.isEmpty) return@guarded emptyList()
        var found = mobile.searchNotes(query)
        // The core returns only its best few matches. If that may have cut off notes
        // with these tags, search for the tags too, but don't highlight them.
        val cut = tags.isNotEmpty() && found.size >= SEARCH_LIMIT
        if (cut) found = mobile.searchNotes("$query ${tags.joinToString(" ")}")
        val wanted = tags.map { it.trim().lowercase() }
        found
            .filter { note -> note.textContextLabels.map { it.lowercase() }.containsAll(wanted) }
            .map { toSearchResult(it, words, onlyWords = cut) }
    }

    // The core works out which local day each note belongs to.
    override suspend fun countNotesByDay(from: LocalDate, to: LocalDate): Map<LocalDate, Int> = guarded {
        mobile.noteCountsByDay(from.toString(), to.toString())
            .associate { LocalDate.parse(it.date) to it.count.toInt() }
    }

    override suspend fun listNotesOnDay(date: LocalDate): DayNotes = guarded {
        val day = mobile.filterNotesByDay(date.toString())
        DayNotes(LocalDate.parse(day.date), day.notes.map { toRecentNote(it) }, day.total.toInt())
    }

    override suspend fun tagVocabulary(): TagVocabulary = guarded {
        val workspace = mobile.bootstrapWorkspace()
        TagVocabulary(
            tags = workspace.knownTextContexts.map { KnownTag(it.label, it.useCount) },
            pairs = workspace.textContextRelationships.map { TagPair(it.left, it.right, it.useCount) },
        )
    }

    override suspend fun listTags(): List<StoredTag> = guarded {
        val workspace = mobile.bootstrapWorkspace()
        val related = workspace.textContextRelationships
            .map { TagPair(it.left, it.right, it.useCount) }.related()
        workspace.editableTextContexts.map {
            StoredTag(it.id, it.label, it.useCount, related[it.label.lowercase()].orEmpty())
        }
    }

    // `renameOrMergeTextContext` would join two tags without asking, and that can't be undone.
    override suspend fun renameTag(id: String, label: String) = guarded {
        mobile.renameTextContext(id, label)
    }

    override suspend fun deleteTag(id: String) = guarded {
        mobile.deleteTextContext(id)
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
        toSyncState(mobile.syncStatus())
    }

    override suspend fun startSync() = guarded {
        mobile.startSync()
        Unit
    }

    override suspend fun stopSync() = guarded {
        mobile.stopSync()
    }

    override suspend fun parsePairingPayload(raw: String): ParsedPairingPayload = guarded {
        toParsedPairingPayload(ffiParsePairingPayload(raw))
    }

    override suspend fun configureSync(config: SyncConfig): SyncStatusInfo = guarded {
        toSyncStatusInfo(mobile.configureSync(toFfiSyncConfiguration(config)))
    }

    override suspend fun syncNow(): SyncTickResult = guarded {
        toSyncTickResult(mobile.syncNow())
    }

    override suspend fun getSyncStatus(): SyncStatusInfo = guarded {
        toSyncStatusInfo(mobile.getSyncStatus())
    }

    override suspend fun unpairSync() = guarded {
        mobile.unpairSync()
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
        createdAt = parseTimestamp(note.createdAt),
        updatedAt = parseTimestamp(note.updatedAt),
        tags = note.textContextLabels,
        reviewed = note.reviewed,
        contextKinds = contextsOf(note.id, note.updatedAt).kinds,
    )

    private fun RecentNote.toSearchResult() = NoteSearchResult(
        id = id,
        preview = HighlightedText(preview),
        updatedAt = updatedAt,
        tags = tags.map(::HighlightedText),
        reviewed = reviewed,
        contextKinds = contextKinds,
    )

    private suspend fun toSearchResult(
        note: FfiNoteSearchResult,
        words: SearchWords,
        onlyWords: Boolean,
    ): NoteSearchResult {
        fun convert(text: FfiHighlightedText) = toHighlightedText(text).let { converted ->
            if (!onlyWords) return@let converted
            converted.copy(highlights = converted.highlights.filter { words.matches(converted.text.substring(it)) })
        }
        val contexts = contextsOf(note.id, note.updatedAt)
        // The core counts links and sources among the matched tags, and leaves out quotes.
        val matched = note.matchedTags.map(::convert)
        val labels = note.textContextLabels
        return NoteSearchResult(
            id = note.id,
            preview = convert(note.preview),
            updatedAt = parseTimestamp(note.updatedAt),
            tags = labels.map { label ->
                matched.find { it.text.equals(label, ignoreCase = true) } ?: HighlightedText(label)
            },
            quote = contexts.quotes.map(words::snippet).find { it.highlights.isNotEmpty() },
            source = matched.find { match ->
                match.highlights.isNotEmpty() && labels.none { it.equals(match.text, ignoreCase = true) }
            },
            reviewed = note.reviewed,
            contextKinds = contexts.kinds,
        )
    }

    private suspend fun contextsOf(noteId: String, updatedAt: String): CachedContexts {
        cachedContexts[noteId]?.let { if (it.updatedAt == updatedAt) return it }
        val contexts = try {
            mobile.getNote(noteId).captureContexts.map(::toCaptureContext)
        } catch (_: MobileException.NotFound) {
            return CachedContexts(updatedAt, emptySet(), emptyList()) // Deleted since it was listed.
        }
        return CachedContexts(updatedAt, contexts.kinds(), contexts.quotes()).also { cachedContexts[noteId] = it }
    }

    companion object : SetonCoreBridge.Factory {
        override suspend fun open(filesDir: File): SetonCoreBridge = guarded {
            filesDir.mkdirs()
            UniFfiCoreBridge(MobileCore.startWithPaths(filesDir.absolutePath))
        }

        /** `DEFAULT_SEARCH_LIMIT` in seton-core. */
        private const val SEARCH_LIMIT = 24

        /** seton-mobile already converts the core's UTF-8 offsets to UTF-16. Any that don't fit are cut. */
        private fun toHighlightedText(value: FfiHighlightedText) = HighlightedText(
            value.text,
            value.highlights
                .map { it.start.coerceAtLeast(0) until it.endExclusive.coerceAtMost(value.text.length) }
                .filterNot { it.isEmpty() },
        )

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

        private fun toSyncState(status: FfiSyncStatus): SyncState = when (status) {
            FfiSyncStatus.UNPAIRED -> SyncState.Unpaired
            FfiSyncStatus.STOPPED -> SyncState.Stopped
            FfiSyncStatus.RUNNING -> SyncState.Running
        }

        private fun toSyncBackend(backend: FfiSyncBackend): SyncBackend = when (backend) {
            FfiSyncBackend.RELAY -> SyncBackend.Relay
            FfiSyncBackend.WEB_DAV -> SyncBackend.WebDav
        }

        private fun toFfiSyncBackend(backend: SyncBackend): FfiSyncBackend = when (backend) {
            SyncBackend.Relay -> FfiSyncBackend.RELAY
            SyncBackend.WebDav -> FfiSyncBackend.WEB_DAV
        }

        private fun toParsedPairingPayload(value: FfiParsedPairingPayload): ParsedPairingPayload =
            ParsedPairingPayload(
                backend = toSyncBackend(value.backend),
                serverUrl = value.serverUrl,
                mailboxId = value.mailboxId,
                secretB64u = value.secretB64u,
                keyEpoch = value.keyEpoch.toInt(),
                spkiPinB64u = value.spkiPinB64u,
            )

        private fun toFfiSyncConfiguration(config: SyncConfig): FfiSyncConfiguration {
            if (config.keyEpoch <= 0) {
                throw SetonCoreException.Invalid("keyEpoch must be >= 1")
            }
            val auth = when (val a = config.webDavAuth) {
                WebDavAuth.None -> FfiWebDavAuth.None
                is WebDavAuth.Basic -> FfiWebDavAuth.Basic(a.username, a.password)
                is WebDavAuth.Bearer -> FfiWebDavAuth.Bearer(a.token)
            }
            return FfiSyncConfiguration(
                backend = toFfiSyncBackend(config.backend),
                serverUrl = config.serverUrl,
                mailboxId = config.mailboxId,
                secretB64u = config.secretB64u,
                keyEpoch = config.keyEpoch.toUInt(),
                webdavAuth = auth,
                customRootCaPem = config.customRootCaPem,
                spkiPinB64u = config.spkiPinB64u,
                allowInsecureLoopbackHttp = config.allowInsecureLoopbackHttp,
            )
        }

        private fun toSyncTickResult(result: FfiSyncTickResult): SyncTickResult = SyncTickResult(
            pushed = result.pushed.toLong(),
            pulled = result.pulled.toLong(),
            conflicts = result.conflicts.toLong(),
            trimmed = result.trimmed.toLong(),
            lastSyncedAt = result.lastSyncedAt,
        )

        private fun toSyncStatusInfo(info: FfiSyncStatusInfo): SyncStatusInfo = SyncStatusInfo(
            state = toSyncState(info.state),
            paired = info.paired,
            enabled = info.enabled,
            deviceId = info.deviceId,
            mailboxId = info.mailboxId,
            backend = info.backend?.let(::toSyncBackend),
            serverUrl = info.serverUrl,
            pendingOutboxCount = info.pendingOutboxCount.toLong(),
            unresolvedConflictCount = info.unresolvedConflictCount.toLong(),
            lastSyncedAt = info.lastSyncedAt,
            lastError = info.lastError,
        )

        private fun parseTimestamp(raw: String): Instant =
            OffsetDateTime.parse(raw).toInstant()

        private inline fun <T> guarded(block: () -> T): T =
            try {
                block()
            } catch (e: MobileException.NotFound) {
                throw SetonCoreException.NotFound(e.message ?: "Not found")
            } catch (e: MobileException.Invalid) {
                throw SetonCoreException.Invalid(e.message ?: "Invalid input")
            } catch (e: MobileException.SyncTransient) {
                throw SetonCoreException.SyncTransient(e.message ?: "Transient sync error", e)
            } catch (e: MobileException.SyncUnauthorized) {
                throw SetonCoreException.SyncUnauthorized(e.message ?: "Sync authentication failed", e)
            } catch (e: MobileException.SyncPermanent) {
                throw SetonCoreException.SyncPermanent(e.message ?: "Sync error", e)
            } catch (e: MobileException) {
                throw SetonCoreException.Internal(e.message ?: "Core error", e)
            } catch (e: DateTimeParseException) {
                throw SetonCoreException.Internal("Invalid timestamp from core", e)
            }
    }
}
