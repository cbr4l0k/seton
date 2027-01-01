-- Tag reconciliation metadata and content-hashed managed images (#93).

ALTER TABLE text_contexts ADD COLUMN updated_by_device_id TEXT NOT NULL DEFAULT '';

ALTER TABLE sync_tombstones ADD COLUMN deleted_by_device_id TEXT NOT NULL DEFAULT '';

-- Recreate tombstone triggers with explicit column lists and upsert semantics so
-- adding columns to sync_tombstones never breaks deletes or re-deletes.
DROP TRIGGER IF EXISTS capture_context_deleted;
CREATE TRIGGER capture_context_deleted AFTER DELETE ON capture_contexts BEGIN
    INSERT OR REPLACE INTO sync_tombstones (entity_type, entity_id, deleted_at, deleted_by_device_id)
    VALUES (
        'capture_context',
        OLD.id,
        COALESCE((SELECT deleted_at FROM notes WHERE id = OLD.note_id),
                 strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
        ''
    );
END;

DROP TRIGGER IF EXISTS text_context_deleted;
CREATE TRIGGER text_context_deleted AFTER DELETE ON text_contexts BEGIN
    INSERT OR REPLACE INTO sync_tombstones (entity_type, entity_id, deleted_at, deleted_by_device_id)
    VALUES ('text_context', OLD.id, strftime('%Y-%m-%dT%H:%M:%fZ', 'now'), '');
END;

DROP TRIGGER IF EXISTS note_deleted;
CREATE TRIGGER note_deleted AFTER UPDATE OF deleted_at ON notes
WHEN OLD.deleted_at IS NULL AND NEW.deleted_at IS NOT NULL BEGIN
    DELETE FROM note_search WHERE note_id = NEW.id;
    DELETE FROM capture_contexts WHERE note_id = NEW.id;
    INSERT OR REPLACE INTO sync_tombstones (entity_type, entity_id, deleted_at, deleted_by_device_id)
        SELECT 'note_link', id, NEW.deleted_at, '' FROM note_links
        WHERE synthesis_note_id = NEW.id OR source_b_id = NEW.id;
    DELETE FROM note_links WHERE synthesis_note_id = NEW.id OR source_b_id = NEW.id;
    UPDATE note_links SET source_a_id = NULL WHERE source_a_id = NEW.id;
    INSERT OR REPLACE INTO sync_tombstones (entity_type, entity_id, deleted_at, deleted_by_device_id)
        SELECT 'note_memory', note_id, NEW.deleted_at, '' FROM note_memory WHERE note_id = NEW.id;
    DELETE FROM note_memory WHERE note_id = NEW.id;
END;

-- Tracks canonical ID remappings after concurrent tag creation/rename merges
-- so late-arriving capture_contexts referencing a merged tag ID resolve cleanly.
CREATE TABLE text_context_aliases (
    alias_id TEXT PRIMARY KEY,
    canonical_id TEXT NOT NULL REFERENCES text_contexts(id) ON DELETE CASCADE,
    merged_at TEXT NOT NULL
);

CREATE INDEX text_context_aliases_canonical_idx
    ON text_context_aliases(canonical_id);

-- Content-hashed image digest (64 lowercase hex SHA-256 of raw plaintext bytes,
-- matching plaintext_sha256 in docs/sync-mailbox-spec.md §2).
ALTER TABLE capture_contexts ADD COLUMN image_sha256 TEXT;

CREATE INDEX capture_contexts_image_sha256_idx
    ON capture_contexts(image_sha256)
    WHERE image_sha256 IS NOT NULL;
