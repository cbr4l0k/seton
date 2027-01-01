-- Delivery receipts survive draining the outbox. Local and remote operations
-- participate in the same total order, including late arrivals.
CREATE TABLE sync_history (
    op_id TEXT PRIMARY KEY, hlc TEXT NOT NULL, kind TEXT NOT NULL,
    data TEXT NOT NULL CHECK(json_valid(data)),
    entity_id TEXT GENERATED ALWAYS AS (CASE
        WHEN kind LIKE 'context_%' THEN data->>'context_id'
        WHEN kind LIKE 'tag_%' OR kind LIKE 'note_link_%' THEN data->>'id'
        ELSE data->>'note_id' END) STORED NOT NULL
);
CREATE INDEX sync_history_order ON sync_history(entity_id, hlc, op_id);
INSERT INTO sync_history(op_id,hlc,kind,data) SELECT op_id,hlc,kind,data FROM sync_outbox;
CREATE TRIGGER remember_local AFTER INSERT ON sync_outbox BEGIN
    INSERT INTO sync_history(op_id,hlc,kind,data) VALUES(NEW.op_id,NEW.hlc,NEW.kind,NEW.data);
END;

CREATE TABLE note_conflicts (
    op_id TEXT PRIMARY KEY, note_id TEXT NOT NULL REFERENCES notes(id) DEFERRABLE INITIALLY DEFERRED,
    base_body TEXT, current_body TEXT NOT NULL, incoming_body TEXT NOT NULL,
    resolved_at TEXT
);
ALTER TABLE capture_contexts ADD COLUMN blob_id TEXT;

DROP TRIGGER sync_note_update;
CREATE TRIGGER sync_note_update AFTER UPDATE OF body, content_hash, updated_at, reviewed_at, last_opened_at, deleted_at ON notes
WHEN (SELECT NOT applying_remote FROM sync_state) AND NEW.deleted_at IS NULL BEGIN
    INSERT INTO sync_change VALUES ('note_upsert', CASE WHEN (SELECT enabled FROM sync_state)
        THEN (SELECT json_set(data,'$.base_body',OLD.body) FROM sync_note_data WHERE id = NEW.id) END);
END;

DROP TRIGGER sync_review_update;
CREATE TRIGGER sync_review_update AFTER UPDATE ON note_memory
WHEN (SELECT NOT applying_remote FROM sync_state) BEGIN
    INSERT INTO sync_change VALUES ('note_memory_review', CASE WHEN (SELECT enabled FROM sync_state)
        THEN (SELECT json_set(data,'$.base_reps',OLD.reps) FROM sync_review_data WHERE id = NEW.note_id) END);
END;

CREATE VIEW sync_latest AS
SELECT * FROM (
    SELECT *, row_number() OVER (
        PARTITION BY substr(kind,1,instr(kind,'_')-1) || CASE
            WHEN kind LIKE 'note_link_%' THEN '_link'
            WHEN kind = 'note_memory_review' THEN '_memory' ELSE '' END, entity_id
        ORDER BY hlc DESC, op_id DESC
    ) AS position FROM sync_history
) WHERE position = 1;

-- Include snapshot tags in collision handling even before their first edit.
CREATE TRIGGER sync_initial_tags AFTER UPDATE OF enabled ON sync_state
WHEN NEW.enabled AND NOT OLD.enabled BEGIN
    INSERT OR IGNORE INTO sync_history(op_id,hlc,kind,data)
    SELECT 'snapshot-tag:'||id,'0000000000000:0000:'||NEW.device_id,'tag_upsert',data
    FROM sync_tag_data;
END;
INSERT OR IGNORE INTO sync_history(op_id,hlc,kind,data)
SELECT 'snapshot-tag:'||id,'0000000000000:0000:'||device_id,'tag_upsert',data
FROM sync_tag_data CROSS JOIN sync_state WHERE enabled;
