ALTER TABLE notes ADD COLUMN deleted_at TEXT;
CREATE VIEW live_notes AS SELECT * FROM notes WHERE deleted_at IS NULL;

-- Keep calendar range scans covering the live_notes filter.
DROP INDEX notes_created_epoch_idx;
CREATE INDEX notes_created_epoch_idx
ON notes (
    (CASE
        WHEN created_at GLOB '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]*'
        THEN unixepoch(UPPER(created_at))
    END),
    id,
    created_at,
    deleted_at
);

-- Keep existing capture_contexts.id values (desktop already writes UUIDs).
-- Legacy and newly appended contexts sort by creation time until the next edit.
ALTER TABLE capture_contexts ADD COLUMN sort_order INTEGER;

-- Removed children need only their identity and deletion time for sync.
CREATE TABLE sync_tombstones (
    entity_type TEXT NOT NULL,
    entity_id TEXT NOT NULL,
    deleted_at TEXT NOT NULL,
    PRIMARY KEY (entity_type, entity_id)
);

CREATE TRIGGER capture_context_deleted AFTER DELETE ON capture_contexts BEGIN
    INSERT INTO sync_tombstones VALUES ('capture_context', OLD.id,
        COALESCE((SELECT deleted_at FROM notes WHERE id = OLD.note_id),
                 strftime('%Y-%m-%dT%H:%M:%fZ', 'now')));
END;

CREATE TRIGGER text_context_deleted AFTER DELETE ON text_contexts BEGIN
    INSERT INTO sync_tombstones VALUES ('text_context', OLD.id,
        strftime('%Y-%m-%dT%H:%M:%fZ', 'now'));
END;

-- Mirror the previous foreign-key actions for both local and remote deletes.
CREATE TRIGGER note_deleted AFTER UPDATE OF deleted_at ON notes
WHEN OLD.deleted_at IS NULL AND NEW.deleted_at IS NOT NULL BEGIN
    DELETE FROM note_search WHERE note_id = NEW.id;
    DELETE FROM capture_contexts WHERE note_id = NEW.id;
    INSERT INTO sync_tombstones
        SELECT 'note_link', id, NEW.deleted_at FROM note_links
        WHERE synthesis_note_id = NEW.id OR source_b_id = NEW.id;
    DELETE FROM note_links WHERE synthesis_note_id = NEW.id OR source_b_id = NEW.id;
    UPDATE note_links SET source_a_id = NULL WHERE source_a_id = NEW.id;
    INSERT INTO sync_tombstones
        SELECT 'note_memory', note_id, NEW.deleted_at FROM note_memory WHERE note_id = NEW.id;
    DELETE FROM note_memory WHERE note_id = NEW.id;
END;
