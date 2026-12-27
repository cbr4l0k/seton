ALTER TABLE notes
  ADD COLUMN reviewed_at TEXT;

UPDATE notes
SET reviewed_at = updated_at
WHERE EXISTS (
  SELECT 1
  FROM capture_contexts
  WHERE capture_contexts.note_id = notes.id
    AND capture_contexts.context_type = 'text'
);

CREATE INDEX IF NOT EXISTS notes_unreviewed_created_idx
  ON notes (created_at DESC, id DESC)
  WHERE reviewed_at IS NULL;
