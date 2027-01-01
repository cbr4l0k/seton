package com.seton.app.core

import android.content.ContentValues
import android.database.Cursor
import android.database.SQLException
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/**
 * Stand-in until #62 links the real core. It follows seton-core's rules for
 * soft deletes and stable context IDs (#92), scans every note to search, and is
 * never paired.
 *
 * It keeps its own file: seton-core must find `seton.sqlite` absent or created
 * by its own migrations. #62 can delete this class and [FILE_NAME] together.
 */
class LocalCoreBridge private constructor(private val db: SQLiteDatabase) : SetonCoreBridge {

    override suspend fun listRecentNotes(limit: Int): List<RecentNote> = guarded {
        list("deleted_at IS NULL ORDER BY updated_at DESC, id", limit)
    }

    override suspend fun listUnreviewedNotes(limit: Int): UnreviewedNotes = guarded {
        val unreviewed = "deleted_at IS NULL AND reviewed_at IS NULL"
        UnreviewedNotes(
            notes = list("$unreviewed ORDER BY created_at DESC, id DESC", limit),
            total = db.rawQuery("SELECT COUNT(*) FROM notes WHERE $unreviewed", null)
                .mapRows { getInt(0) }.single(),
        )
    }

    override suspend fun setNoteReviewed(noteId: String, reviewed: Boolean): NoteDetail = guarded {
        val row = ContentValues().apply {
            put("reviewed_at", if (reviewed) System.currentTimeMillis() else null)
        }
        db.update("notes", row, "id = ? AND deleted_at IS NULL", arrayOf(noteId))
        load(noteId)
    }

    override suspend fun getNote(noteId: String): NoteDetail = guarded { load(noteId) }

    override suspend fun saveNote(input: SaveNoteInput): NoteDetail = guarded {
        val body = input.body.trim()
        if (body.isEmpty() && input.contexts.all { it is ContextContent.Tag }) {
            throw SetonCoreException.Invalid("note body cannot be empty")
        }
        val noteId = input.noteId ?: UUID.randomUUID().toString()
        val now = System.currentTimeMillis()

        transaction {
            val deleted = db.rawQuery(
                "SELECT deleted_at IS NOT NULL FROM notes WHERE id = ?",
                arrayOf(noteId),
            ).mapRows { getInt(0) == 1 }.firstOrNull()

            val note = ContentValues().apply {
                put("body", body)
                put("updated_at", now)
            }
            when (deleted) {
                true -> throw SetonCoreException.NotFound("note was deleted")
                false -> {
                    val stored = load(noteId)
                    if (body != stored.body || input.contexts.untagged() !=
                        stored.contexts.map { it.content }.untagged()
                    ) {
                        note.putNull("reviewed_at")
                    }
                    db.update("notes", note, "id = ?", arrayOf(noteId))
                }
                null -> {
                    note.put("id", noteId)
                    note.put("created_at", now)
                    db.insertOrThrow("notes", null, note)
                }
            }
            replaceContexts(noteId, input.contexts, now)
            load(noteId)
        }
    }

    override suspend fun deleteNote(noteId: String) = guarded {
        transaction {
            val now = System.currentTimeMillis()
            contextsOf(noteId).forEach { removeContext(it.id, now) }
            db.execSQL(
                "UPDATE notes SET deleted_at = ? WHERE id = ? AND deleted_at IS NULL",
                arrayOf<Any>(now, noteId),
            )
        }
    }

    override suspend fun searchNotes(query: String, tags: List<String>): List<NoteSearchResult> = guarded {
        val words = SearchWords(query)
        val wanted = tags.map { it.trim().lowercase() }
        // As in seton-core, a query of only symbols or emoji finds nothing.
        if (if (query.isBlank()) wanted.isEmpty() else words.isEmpty) return@guarded emptyList()
        db.rawQuery("SELECT id FROM notes WHERE deleted_at IS NULL ORDER BY updated_at DESC, id", null)
            .mapRows { getString(0) }
            .mapNotNull { id ->
                val note = load(id)
                val labels = note.contexts.mapNotNull { (it.content as? ContextContent.Tag)?.label }
                val quotes = note.contexts.quotes()
                val sources = note.contexts.mapNotNull { it.content.sourceText() }
                val matches = words.allIn(labels + quotes + sources + note.body) &&
                    labels.map { it.lowercase() }.containsAll(wanted)
                if (!matches) return@mapNotNull null
                NoteSearchResult(
                    id = id,
                    preview = if (words.isEmpty) HighlightedText(previewOf(note.body)) else words.snippet(note.body),
                    updatedAt = note.updatedAt,
                    tags = labels.map(words::highlight),
                    quote = quotes.map(words::snippet).find { it.highlights.isNotEmpty() },
                    source = sources.map(words::highlight).find { it.highlights.isNotEmpty() },
                    reviewed = note.reviewedAt != null,
                    contextKinds = note.contexts.kinds(),
                )
            }
            .take(SEARCH_LIMIT)
    }

    override suspend fun countNotesByDay(from: LocalDate, to: LocalDate): Map<LocalDate, Int> = guarded {
        val zone = ZoneId.systemDefault()
        db.rawQuery("SELECT created_at FROM notes WHERE ${createdBetween(from, to, zone)}", null)
            .mapRows { Instant.ofEpochMilli(getLong(0)).atZone(zone).toLocalDate() }
            .groupingBy { it }.eachCount()
    }

    override suspend fun listNotesOnDay(date: LocalDate): DayNotes = guarded {
        val onDay = createdBetween(date, date, ZoneId.systemDefault())
        DayNotes(
            date = date,
            notes = list("$onDay ORDER BY created_at DESC, id DESC", DAY_LIMIT),
            total = db.rawQuery("SELECT COUNT(*) FROM notes WHERE $onDay", null).mapRows { getInt(0) }.single(),
        )
    }

    /** Days can be 23 or 25 hours long, so both ends are looked up in [zone]. */
    private fun createdBetween(from: LocalDate, to: LocalDate, zone: ZoneId): String {
        val start = from.atStartOfDay(zone).toInstant().toEpochMilli()
        val end = to.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        return "deleted_at IS NULL AND created_at >= $start AND created_at < $end"
    }

    override suspend fun tagVocabulary(): TagVocabulary = guarded {
        val byNote = db.rawQuery(
            "SELECT note_id, text_contexts.label FROM capture_contexts JOIN notes ON notes.id = note_id " +
                "JOIN text_contexts ON text_contexts.id = value " +
                "WHERE kind = 'text' AND deleted_at IS NULL ORDER BY capture_contexts.created_at",
            null,
        ).mapRows { getString(0) to getString(1) }
        val labels = byNote.map { it.second }.associateBy { it.lowercase() }
        val sets = byNote.groupBy({ it.first }, { it.second.lowercase() }).values.map { it.toSortedSet().toList() }
        val pairs = sets.flatMap { set -> set.flatMapIndexed { i, left -> set.drop(i + 1).map { left to it } } }
        TagVocabulary(
            tags = sets.flatten().groupingBy { it }.eachCount()
                .map { (key, count) -> KnownTag(labels.getValue(key), count.toLong()) },
            pairs = pairs.groupingBy { it }.eachCount()
                .map { (pair, count) ->
                    TagPair(labels.getValue(pair.first), labels.getValue(pair.second), count.toLong())
                },
        )
    }

    override suspend fun listTags(): List<StoredTag> {
        val related = tagVocabulary().pairs.related()
        return guarded {
            db.rawQuery(
                "SELECT text_contexts.id, text_contexts.label, COUNT(capture_contexts.id) FROM text_contexts " +
                    "LEFT JOIN capture_contexts ON kind = 'text' AND value = text_contexts.id " +
                    "GROUP BY text_contexts.id",
                null,
            ).mapRows {
                StoredTag(getString(0), getString(1), getLong(2), related[getString(1).lowercase()].orEmpty())
            }
        }
    }

    override suspend fun renameTag(id: String, label: String) = guarded {
        val trimmed = label.trim()
        if (trimmed.isEmpty()) throw SetonCoreException.Invalid("text context label cannot be empty")
        transaction {
            if ((findTag(trimmed) ?: id) != id) {
                throw SetonCoreException.Invalid("a text context with that label already exists")
            }
            val row = ContentValues().apply {
                put("label", trimmed)
                put("normalized_label", trimmed.lowercase())
            }
            if (db.update("text_contexts", row, "id = ?", arrayOf(id)) == 0) {
                throw SetonCoreException.NotFound("text context not found")
            }
        }
    }

    override suspend fun deleteTag(id: String) = guarded {
        transaction {
            val now = System.currentTimeMillis()
            db.rawQuery("SELECT id FROM capture_contexts WHERE kind = 'text' AND value = ?", arrayOf(id))
                .mapRows { getString(0) }
                .forEach { removeContext(it, now) }
            if (db.delete("text_contexts", "id = ?", arrayOf(id)) > 0) addTombstone("text_context", id, now)
        }
    }

    private fun findTag(label: String): String? =
        db.rawQuery("SELECT id FROM text_contexts WHERE normalized_label = ?", arrayOf(label.trim().lowercase()))
            .mapRows { getString(0) }.firstOrNull()

    private fun findOrCreateTag(label: String): String = findTag(label) ?: UUID.randomUUID().toString().also {
        val row = ContentValues().apply {
            put("id", it)
            put("label", label.trim())
            put("normalized_label", label.trim().lowercase())
        }
        db.insertOrThrow("text_contexts", null, row)
    }

    override suspend fun rankTags(query: String, selected: List<String>, vocabulary: TagVocabulary) =
        LocalTags.rank(query, selected, vocabulary)

    override suspend fun inlineTags(body: String) = LocalTags.extract(body)

    override suspend fun syncState() = SyncState.Unpaired

    override suspend fun startSync() = throw SetonCoreException.Invalid("not paired")

    override suspend fun stopSync() = Unit

    override suspend fun shutdown() = db.close()

    private fun list(where: String, limit: Int): List<RecentNote> =
        db.rawQuery(
            "SELECT id, body, updated_at, reviewed_at IS NOT NULL, created_at FROM notes WHERE $where LIMIT ?",
            arrayOf(limit.toString()),
        ).mapRows {
            val id = getString(0)
            val contexts = contextsOf(id)
            RecentNote(
                id = id,
                preview = previewOf(getString(1)),
                createdAt = Instant.ofEpochMilli(getLong(4)),
                updatedAt = Instant.ofEpochMilli(getLong(2)),
                tags = contexts.mapNotNull { (it.content as? ContextContent.Tag)?.label },
                reviewed = getInt(3) == 1,
                contextKinds = contexts.kinds(),
            )
        }

    private fun load(noteId: String): NoteDetail =
        db.rawQuery(
            "SELECT body, created_at, updated_at, reviewed_at FROM notes WHERE id = ? AND deleted_at IS NULL",
            arrayOf(noteId),
        ).mapRows {
            NoteDetail(
                id = noteId,
                body = getString(0),
                createdAt = Instant.ofEpochMilli(getLong(1)),
                updatedAt = Instant.ofEpochMilli(getLong(2)),
                contexts = contextsOf(noteId),
                reviewedAt = if (isNull(3)) null else Instant.ofEpochMilli(getLong(3)),
            )
        }.firstOrNull() ?: throw SetonCoreException.NotFound("note not found: $noteId")

    /** Contexts that are still present keep their row, and so their ID. */
    private fun replaceContexts(noteId: String, wanted: List<ContextContent>, now: Long) {
        val existing = contextsOf(noteId).toMutableList()
        wanted.forEachIndexed { position, content ->
            // Each match is consumed once, so duplicates keep separate IDs.
            val match = existing.indexOfFirst { it.content == content }
            if (match >= 0) {
                db.execSQL(
                    "UPDATE capture_contexts SET sort_order = ? WHERE id = ?",
                    arrayOf<Any>(position, existing.removeAt(match).id),
                )
            } else {
                val row = content.toRow().apply {
                    put("id", UUID.randomUUID().toString())
                    put("note_id", noteId)
                    put("sort_order", position)
                    put("created_at", now)
                    put("updated_at", now)
                }
                db.insertOrThrow("capture_contexts", null, row)
            }
        }
        existing.forEach { removeContext(it.id, now) }
    }

    private fun removeContext(id: String, now: Long) {
        db.delete("capture_contexts", "id = ?", arrayOf(id))
        addTombstone("capture_context", id, now)
    }

    private fun addTombstone(type: String, id: String, now: Long) =
        db.execSQL("INSERT INTO sync_tombstones VALUES (?, ?, ?)", arrayOf<Any>(type, id, now))

    private fun contextsOf(noteId: String): List<CaptureContext> =
        db.rawQuery(
            "SELECT capture_contexts.id, created_at, updated_at, kind, COALESCE(text_contexts.label, value), " +
                "capture_contexts.label, quote, media_artist, media_position_ms FROM capture_contexts " +
                "LEFT JOIN text_contexts ON kind = 'text' AND text_contexts.id = value " +
                "WHERE note_id = ? ORDER BY sort_order",
            arrayOf(noteId),
        ).mapRows {
            CaptureContext(
                id = getString(0),
                createdAt = Instant.ofEpochMilli(getLong(1)),
                updatedAt = Instant.ofEpochMilli(getLong(2)),
                content = when (val kind = getString(3)) {
                    "text" -> ContextContent.Tag(getString(4))
                    "url" -> ContextContent.Url(getString(4), getString(5), getString(6))
                    "image" -> ContextContent.Image(getString(4))
                    "source" -> ContextContent.Source(
                        uri = getString(4),
                        label = getString(5),
                        quote = getString(6),
                        mediaArtist = getString(7),
                        mediaPositionMs = if (isNull(8)) null else getLong(8),
                    )
                    else -> throw SetonCoreException.Internal("unknown context kind: $kind")
                },
            )
        }

    private fun ContextContent.toRow() = ContentValues().apply {
        when (val content = this@toRow) {
            is ContextContent.Tag -> {
                put("kind", "text")
                put("value", findOrCreateTag(content.label))
            }
            is ContextContent.Url -> {
                put("kind", "url")
                put("value", content.url)
                put("label", content.displayLabel)
                put("quote", content.quote)
            }
            is ContextContent.Image -> {
                put("kind", "image")
                put("value", content.managedPath)
            }
            is ContextContent.Source -> {
                put("kind", "source")
                put("value", content.uri)
                put("label", content.label)
                put("quote", content.quote)
                put("media_artist", content.mediaArtist)
                put("media_position_ms", content.mediaPositionMs)
            }
        }
    }

    private inline fun <T> transaction(block: () -> T): T {
        db.beginTransaction()
        try {
            return block().also { db.setTransactionSuccessful() }
        } finally {
            db.endTransaction()
        }
    }

    companion object : SetonCoreBridge.Factory {
        const val FILE_NAME = "local-bridge.sqlite"

        override suspend fun open(filesDir: File): SetonCoreBridge = guarded {
            val db = SQLiteDatabase.openOrCreateDatabase(File(filesDir, FILE_NAME), null)
            SCHEMA.forEach(db::execSQL)
            LocalCoreBridge(db)
        }

        private val SCHEMA = listOf(
            """CREATE TABLE IF NOT EXISTS notes (
                id TEXT PRIMARY KEY, body TEXT NOT NULL, created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL, deleted_at INTEGER, reviewed_at INTEGER)""",
            // For a tag, `value` is the ID of its text context.
            """CREATE TABLE IF NOT EXISTS capture_contexts (
                id TEXT PRIMARY KEY, note_id TEXT NOT NULL REFERENCES notes(id),
                kind TEXT NOT NULL, value TEXT, label TEXT, quote TEXT, media_artist TEXT,
                media_position_ms INTEGER, sort_order INTEGER NOT NULL,
                created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)""",
            """CREATE TABLE IF NOT EXISTS text_contexts (
                id TEXT PRIMARY KEY, label TEXT NOT NULL, normalized_label TEXT NOT NULL UNIQUE)""",
            "CREATE INDEX IF NOT EXISTS capture_contexts_note ON capture_contexts(note_id)",
            """CREATE TABLE IF NOT EXISTS sync_tombstones (
                entity_type TEXT NOT NULL, entity_id TEXT NOT NULL, deleted_at INTEGER NOT NULL,
                PRIMARY KEY (entity_type, entity_id))""",
        )

        private fun List<ContextContent>.untagged() = filter { it !is ContextContent.Tag }

        private fun ContextContent.sourceText(): String? = when (this) {
            is ContextContent.Url -> displayLabel ?: url
            is ContextContent.Source -> listOfNotNull(label, mediaArtist, uri).joinToString(" ").ifEmpty { null }
            else -> null
        }

        private const val PREVIEW_LENGTH = 80

        /** `DEFAULT_SEARCH_LIMIT` in seton-core. */
        private const val SEARCH_LIMIT = 24

        /** `DEFAULT_DAY_FILTER_LIMIT` in seton-core. */
        private const val DAY_LIMIT = 200

        private fun previewOf(body: String): String =
            if (body.codePointCount(0, body.length) <= PREVIEW_LENGTH) {
                body
            } else {
                body.substring(0, body.offsetByCodePoints(0, PREVIEW_LENGTH)) + "..."
            }

        private inline fun <T> guarded(block: () -> T): T =
            try {
                block()
            } catch (e: SQLException) {
                throw SetonCoreException.Internal("local store failed", e)
            }

        private inline fun <T> Cursor.mapRows(row: Cursor.() -> T): List<T> = use {
            buildList { while (moveToNext()) add(row()) }
        }
    }
}
