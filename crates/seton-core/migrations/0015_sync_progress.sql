-- JSON keeps the full unsigned 64-bit sequence range.
ALTER TABLE sync_state ADD COLUMN cursors TEXT NOT NULL DEFAULT '{}';
ALTER TABLE sync_state ADD COLUMN applied_snapshot_id TEXT;
