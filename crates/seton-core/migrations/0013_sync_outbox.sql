CREATE TABLE sync_state (
    singleton INTEGER PRIMARY KEY CHECK (singleton = 1),
    device_id TEXT NOT NULL,
    enabled INTEGER NOT NULL DEFAULT 0 CHECK (enabled IN (0, 1)),
    applying_remote INTEGER NOT NULL DEFAULT 0,
    wall_ms INTEGER NOT NULL DEFAULT 0 CHECK (wall_ms BETWEEN 0 AND 9999999999999),
    counter INTEGER NOT NULL DEFAULT 0 CHECK (counter BETWEEN 0 AND 9999)
);

-- RFC 4122 version and variant bits.
INSERT INTO sync_state(singleton, device_id)
SELECT 1, lower(hex(randomblob(4)) || '-' || hex(randomblob(2)) || '-4' ||
    substr(hex(randomblob(2)), 2) || '-' || substr('89ab', 1 + (random() & 3), 1) ||
    substr(hex(randomblob(2)), 2) || '-' || hex(randomblob(6)));

CREATE TABLE sync_outbox (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    op_id TEXT NOT NULL UNIQUE,
    device_id TEXT NOT NULL,
    hlc TEXT NOT NULL,
    kind TEXT NOT NULL,
    critical INTEGER NOT NULL DEFAULT 1,
    data TEXT NOT NULL CHECK (json_valid(data))
);

-- A single write path for all local operations, including cascaded deletes.
-- SQLite freezes 'now' within a statement. Carry a full counter into the next ms.
CREATE VIEW sync_tick(tick) AS SELECT NULL WHERE 0;
CREATE TRIGGER advance_clock INSTEAD OF INSERT ON sync_tick BEGIN
    UPDATE sync_state SET
        counter = CASE WHEN unixepoch('subsec') * 1000 >= wall_ms + 1 THEN 0
                       ELSE (counter + 1) % 10000 END,
        wall_ms = max(CAST(unixepoch('subsec') * 1000 AS INTEGER), wall_ms + (counter = 9999));
END;

CREATE VIEW sync_change(kind, data) AS SELECT NULL, NULL WHERE 0;
CREATE TRIGGER record_change INSTEAD OF INSERT ON sync_change
WHEN (SELECT NOT applying_remote FROM sync_state) BEGIN
    INSERT INTO sync_tick VALUES (NULL);
    INSERT INTO sync_outbox(op_id, device_id, hlc, kind, data)
    SELECT lower(hex(randomblob(16))), device_id,
           printf('%013d:%04d:%s', wall_ms, counter, device_id), NEW.kind, NEW.data
    FROM sync_state WHERE enabled;
END;

ALTER TABLE capture_contexts ADD COLUMN image_byte_len INTEGER;
ALTER TABLE capture_contexts ADD COLUMN image_mime_type TEXT;

-- Project only portable fields. The sender adds the epoch-specific blob_id.
CREATE VIEW sync_note_data AS
SELECT id, json_object('note_id', id, 'body', body, 'content_hash', content_hash,
    'created_at', created_at, 'updated_at', updated_at, 'reviewed_at', reviewed_at,
    'last_opened_at', last_opened_at) AS data FROM notes;

CREATE VIEW sync_context_data AS
SELECT id, json_object('context_id', id, 'note_id', note_id, 'context_type', context_type,
    'text_context_id', text_context_id, 'text_value', text_value, 'url_value',
    CASE WHEN trim(url_value) NOT LIKE 'file:%' AND trim(url_value) NOT GLOB '/*'
         AND trim(url_value) NOT GLOB '[A-Za-z]:*' THEN url_value END,
    'display_label', coalesce(source_label, url_label), 'quote', quote, 'source_uri',
    CASE WHEN trim(source_uri) NOT LIKE 'file:%' AND trim(source_uri) NOT GLOB '/*'
         AND trim(source_uri) NOT GLOB '[A-Za-z]:*' THEN source_uri END,
    'media_artist', media_artist, 'media_position_ms', media_position_ms,
    'plaintext_sha256', image_sha256, 'mime_type', image_mime_type, 'byte_len', image_byte_len, 'sort_order', sort_order,
    'created_at', created_at, 'updated_at', updated_at) AS data FROM capture_contexts;

CREATE VIEW sync_tag_data AS
SELECT id, json_object('id', id, 'label', label, 'normalized_label', normalized_label,
    'created_at', created_at, 'updated_at', updated_at,
    'updated_by_device_id', updated_by_device_id) AS data FROM text_contexts;

CREATE VIEW sync_link_data AS
SELECT id, json_object('id', id, 'synthesis_note_id', synthesis_note_id,
    'source_a_id', source_a_id, 'source_b_id', source_b_id, 'relation', relation,
    'created_at', created_at) AS data FROM note_links;

CREATE VIEW sync_review_data AS
SELECT note_id AS id, json_object('note_id', note_id, 'stability_days', stability_days,
    'difficulty', difficulty, 'reps', reps, 'last_reviewed_at', last_reviewed_at,
    'due_at', due_at) AS data FROM note_memory;

CREATE TRIGGER sync_note_insert AFTER INSERT ON notes
WHEN (SELECT NOT applying_remote FROM sync_state) AND NEW.deleted_at IS NULL BEGIN
    INSERT INTO sync_change VALUES ('note_upsert', CASE WHEN (SELECT enabled FROM sync_state)
        THEN (SELECT data FROM sync_note_data WHERE id = NEW.id) END);
END;

CREATE TRIGGER sync_note_update AFTER UPDATE OF body, content_hash, updated_at, reviewed_at, last_opened_at, deleted_at ON notes
WHEN (SELECT NOT applying_remote FROM sync_state) AND NEW.deleted_at IS NULL BEGIN
    INSERT INTO sync_change VALUES ('note_upsert', CASE WHEN (SELECT enabled FROM sync_state)
        THEN (SELECT data FROM sync_note_data WHERE id = NEW.id) END);
END;

CREATE TRIGGER sync_context_insert AFTER INSERT ON capture_contexts
WHEN (SELECT NOT applying_remote FROM sync_state) BEGIN
    INSERT INTO sync_change VALUES ('context_upsert', CASE WHEN (SELECT enabled FROM sync_state)
        THEN (SELECT data FROM sync_context_data WHERE id = NEW.id) END);
END;

CREATE TRIGGER sync_context_update AFTER UPDATE OF text_context_id, text_value, url_value, quote, source_label, source_uri, media_artist, media_position_ms, sort_order, image_sha256 ON capture_contexts
WHEN (SELECT NOT applying_remote FROM sync_state) BEGIN
    INSERT INTO sync_change VALUES ('context_upsert', CASE WHEN (SELECT enabled FROM sync_state)
        THEN (SELECT data FROM sync_context_data WHERE id = NEW.id) END);
END;

CREATE TRIGGER sync_tag_insert AFTER INSERT ON text_contexts
WHEN (SELECT NOT applying_remote FROM sync_state) BEGIN
    UPDATE text_contexts SET updated_by_device_id = (SELECT device_id FROM sync_state) WHERE id = NEW.id;
    INSERT INTO sync_change VALUES ('tag_upsert', CASE WHEN (SELECT enabled FROM sync_state)
        THEN (SELECT data FROM sync_tag_data WHERE id = NEW.id) END);
END;

CREATE TRIGGER sync_tag_update AFTER UPDATE OF label, normalized_label ON text_contexts
WHEN (SELECT NOT applying_remote FROM sync_state) BEGIN
    UPDATE text_contexts SET updated_by_device_id = (SELECT device_id FROM sync_state) WHERE id = NEW.id;
    INSERT INTO sync_change VALUES ('tag_rename', CASE WHEN (SELECT enabled FROM sync_state)
        THEN (SELECT data FROM sync_tag_data WHERE id = NEW.id) END);
END;

CREATE TRIGGER sync_link_insert AFTER INSERT ON note_links
WHEN (SELECT NOT applying_remote FROM sync_state) BEGIN
    INSERT INTO sync_change VALUES ('note_link_upsert', CASE WHEN (SELECT enabled FROM sync_state)
        THEN (SELECT data FROM sync_link_data WHERE id = NEW.id) END);
END;

CREATE TRIGGER sync_link_update AFTER UPDATE ON note_links
WHEN (SELECT NOT applying_remote FROM sync_state) BEGIN
    INSERT INTO sync_change VALUES ('note_link_upsert', CASE WHEN (SELECT enabled FROM sync_state)
        THEN (SELECT data FROM sync_link_data WHERE id = NEW.id) END);
END;

CREATE TRIGGER sync_review_insert AFTER INSERT ON note_memory
WHEN (SELECT NOT applying_remote FROM sync_state) BEGIN
    INSERT INTO sync_change VALUES ('note_memory_review', CASE WHEN (SELECT enabled FROM sync_state)
        THEN (SELECT data FROM sync_review_data WHERE id = NEW.note_id) END);
END;

CREATE TRIGGER sync_review_update AFTER UPDATE ON note_memory
WHEN (SELECT NOT applying_remote FROM sync_state) BEGIN
    INSERT INTO sync_change VALUES ('note_memory_review', CASE WHEN (SELECT enabled FROM sync_state)
        THEN (SELECT data FROM sync_review_data WHERE id = NEW.note_id) END);
END;

CREATE TRIGGER sync_note_delete AFTER UPDATE OF deleted_at ON notes
WHEN OLD.deleted_at IS NULL AND NEW.deleted_at IS NOT NULL BEGIN
    INSERT INTO sync_change VALUES ('note_delete',
        json_object('note_id', NEW.id, 'deleted_at', NEW.deleted_at));
END;

-- Use the timestamps from the existing tombstone triggers, including cascades.
CREATE TRIGGER sync_tombstone_insert AFTER INSERT ON sync_tombstones
WHEN (SELECT NOT applying_remote FROM sync_state) BEGIN
    UPDATE sync_tombstones SET deleted_by_device_id = (SELECT device_id FROM sync_state)
    WHERE entity_type = NEW.entity_type AND entity_id = NEW.entity_id;
    INSERT INTO sync_change
    SELECT CASE NEW.entity_type WHEN 'text_context' THEN 'tag_delete'
             WHEN 'capture_context' THEN 'context_delete' END,
           json_object(CASE NEW.entity_type WHEN 'text_context' THEN 'id' ELSE 'context_id' END,
                       NEW.entity_id, 'deleted_at', NEW.deleted_at, 'device_id', device_id)
    FROM sync_state WHERE NEW.entity_type IN ('text_context', 'capture_context');
END;

CREATE TRIGGER sync_link_delete AFTER DELETE ON note_links BEGIN
    INSERT INTO sync_change VALUES ('note_link_delete', json_object('id', OLD.id,
        'deleted_at', coalesce((SELECT deleted_at FROM sync_tombstones
            WHERE entity_type = 'note_link' AND entity_id = OLD.id),
            strftime('%Y-%m-%dT%H:%M:%fZ', 'now'))));
END;
