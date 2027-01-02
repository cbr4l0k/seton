ALTER TABLE sync_state ADD COLUMN mailbox_id TEXT;
ALTER TABLE sync_state ADD COLUMN key_epoch INTEGER;
ALTER TABLE sync_state ADD COLUMN maintained_at INTEGER;
-- One immutable, already sealed outbox prefix per local writer.
CREATE TABLE sync_upload (
    singleton INTEGER PRIMARY KEY CHECK(singleton = 1),
    seq TEXT NOT NULL,
    through_id INTEGER NOT NULL,
    envelope BLOB NOT NULL
);
