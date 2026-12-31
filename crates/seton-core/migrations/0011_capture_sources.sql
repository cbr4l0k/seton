-- Source captures share the existing verbatim quote column, without URL jobs.
ALTER TABLE capture_contexts ADD COLUMN source_label TEXT;
ALTER TABLE capture_contexts ADD COLUMN source_uri TEXT;
ALTER TABLE capture_contexts ADD COLUMN media_artist TEXT;
ALTER TABLE capture_contexts ADD COLUMN media_position_ms INTEGER CHECK (media_position_ms >= 0);
