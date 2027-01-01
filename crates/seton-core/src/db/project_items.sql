-- Materialize once per batch. A note deletion is terminal even if a concurrent
-- edit sorts later. Keep the merged body behind the tombstone.
CREATE TEMP TABLE latest AS SELECT * FROM sync_latest;
UPDATE notes SET deleted_at = d.data->>'deleted_at'
FROM (SELECT *, row_number() OVER (PARTITION BY entity_id ORDER BY hlc DESC,op_id DESC) AS rn
      FROM sync_history WHERE kind='note_delete') d
WHERE notes.id=d.entity_id AND d.rn=1;

-- Free old labels before applying renames (including label swaps). Equal
-- normalized labels share the oldest stable id and the newest spelling.
CREATE TEMP TABLE tags AS
SELECT entity_id,data,
       first_value(entity_id) OVER (PARTITION BY data->>'normalized_label'
           ORDER BY data->>'created_at',entity_id) AS canonical,
       first_value(data) OVER (PARTITION BY data->>'normalized_label'
           ORDER BY data->>'updated_at' DESC,data->>'updated_by_device_id' DESC,
                    data->>'label' DESC,entity_id DESC) AS spelling
FROM latest WHERE kind IN ('tag_upsert','tag_rename');
DELETE FROM text_context_aliases WHERE alias_id IN (SELECT entity_id FROM latest WHERE kind LIKE 'tag_%');
UPDATE text_contexts SET normalized_label=char(0)||id
WHERE id IN (SELECT entity_id FROM latest WHERE kind LIKE 'tag_%');
INSERT INTO text_contexts(id,label,normalized_label,created_at,updated_at,updated_by_device_id)
SELECT canonical, spelling->>'label',spelling->>'normalized_label',data->>'created_at',
       spelling->>'updated_at',spelling->>'updated_by_device_id'
FROM tags WHERE entity_id=canonical
ON CONFLICT(id) DO UPDATE SET label=excluded.label,normalized_label=excluded.normalized_label,
    created_at=excluded.created_at,updated_at=excluded.updated_at,updated_by_device_id=excluded.updated_by_device_id;
INSERT INTO text_context_aliases(alias_id,canonical_id,merged_at)
SELECT entity_id,canonical,spelling->>'updated_at' FROM tags WHERE entity_id<>canonical;
UPDATE capture_contexts SET text_context_id=a.canonical_id
FROM text_context_aliases a WHERE text_context_id=a.alias_id;
DELETE FROM text_contexts WHERE id IN (SELECT alias_id FROM text_context_aliases)
    OR id IN (SELECT entity_id FROM latest WHERE kind='tag_delete');

DELETE FROM capture_contexts WHERE id IN (SELECT entity_id FROM latest WHERE kind='context_delete');
INSERT INTO capture_contexts(id,note_id,context_type,text_context_id,text_value,url_value,
    url_label,source_label,quote,source_uri,media_artist,media_position_ms,image_sha256,
    image_mime_type,image_byte_len,blob_id,sort_order,created_at,updated_at)
SELECT l.entity_id,n.id,data->>'context_type',t.id,data->>'text_value',data->>'url_value',
    CASE WHEN data->>'context_type'='url' THEN data->>'display_label' END,
    CASE WHEN data->>'context_type'='source' THEN data->>'display_label' END,
    data->>'quote',data->>'source_uri',data->>'media_artist',data->>'media_position_ms',
    data->>'plaintext_sha256',data->>'mime_type',data->>'byte_len',data->>'blob_id',
    data->>'sort_order',data->>'created_at',data->>'updated_at'
FROM latest l JOIN live_notes n ON n.id=data->>'note_id'
LEFT JOIN text_context_aliases a ON a.alias_id=data->>'text_context_id'
LEFT JOIN text_contexts t ON t.id=coalesce(a.canonical_id,data->>'text_context_id')
WHERE kind='context_upsert'
ON CONFLICT(id) DO UPDATE SET note_id=excluded.note_id,context_type=excluded.context_type,
    text_context_id=excluded.text_context_id,text_value=excluded.text_value,url_value=excluded.url_value,
    url_label=excluded.url_label,source_label=excluded.source_label,quote=excluded.quote,
    source_uri=excluded.source_uri,media_artist=excluded.media_artist,media_position_ms=excluded.media_position_ms,
    managed_path=CASE WHEN image_sha256 IS excluded.image_sha256 THEN managed_path END,
    source_path=CASE WHEN image_sha256 IS excluded.image_sha256 THEN source_path END,
    image_sha256=excluded.image_sha256,image_mime_type=excluded.image_mime_type,
    image_byte_len=excluded.image_byte_len,blob_id=coalesce(excluded.blob_id, CASE WHEN image_sha256 IS excluded.image_sha256 THEN blob_id END),sort_order=excluded.sort_order,
    created_at=excluded.created_at,updated_at=excluded.updated_at;

DELETE FROM note_links WHERE id IN (SELECT entity_id FROM latest WHERE kind LIKE 'note_link_%');
INSERT INTO note_links(id,synthesis_note_id,source_a_id,source_b_id,relation,created_at)
SELECT entity_id,s.id,a.id,b.id,data->>'relation',data->>'created_at'
FROM latest JOIN live_notes s ON s.id=data->>'synthesis_note_id'
JOIN live_notes b ON b.id=data->>'source_b_id'
LEFT JOIN live_notes a ON a.id=data->>'source_a_id'
WHERE kind='note_link_upsert';

-- Each snapshot carries the count before this action. Count concurrent
-- increments once each and take scheduling fields from the latest event.
WITH reviews AS (
    SELECT entity_id,data,coalesce(data->>'base_reps',
        lag(data->>'reps',1,0) OVER (PARTITION BY entity_id,substr(hlc,20) ORDER BY hlc,op_id)) AS prior
    FROM sync_history WHERE kind='note_memory_review'
), counts AS (
    SELECT entity_id, min(prior) +
        sum(max(0,(data->>'reps')-prior)) AS reps
    FROM reviews GROUP BY entity_id
)
INSERT OR REPLACE INTO note_memory(note_id,stability_days,difficulty,reps,last_reviewed_at,due_at)
SELECT n.id,data->>'stability_days',data->>'difficulty',counts.reps,data->>'last_reviewed_at',data->>'due_at'
FROM latest JOIN counts USING(entity_id) JOIN live_notes n ON n.id=entity_id
WHERE kind='note_memory_review';

-- Replace local cascade timestamps with the originating deletion, even when
-- the child arrived after its parent had already been deleted.
DELETE FROM sync_tombstones WHERE (entity_type,entity_id) IN (
    SELECT CASE WHEN kind LIKE 'tag_%' THEN 'text_context'
                WHEN kind LIKE 'context_%' THEN 'capture_context'
                WHEN kind LIKE 'note_link_%' THEN 'note_link' ELSE 'note_memory' END,entity_id
    FROM latest WHERE kind NOT IN ('note_upsert','note_delete')
);
INSERT OR REPLACE INTO sync_tombstones(entity_type,entity_id,deleted_at,deleted_by_device_id)
SELECT CASE kind WHEN 'tag_delete' THEN 'text_context' WHEN 'context_delete' THEN 'capture_context'
                 ELSE 'note_link' END,entity_id,data->>'deleted_at',substr(hlc,20)
FROM latest WHERE kind IN ('tag_delete','context_delete','note_link_delete');
INSERT OR REPLACE INTO sync_tombstones(entity_type,entity_id,deleted_at,deleted_by_device_id)
SELECT CASE kind WHEN 'context_upsert' THEN 'capture_context' WHEN 'note_link_upsert' THEN 'note_link'
                 ELSE 'note_memory' END,entity_id,min(n.deleted_at),''
FROM latest JOIN notes n ON n.id IN (data->>'note_id',data->>'synthesis_note_id',data->>'source_b_id')
WHERE n.deleted_at IS NOT NULL AND kind IN ('context_upsert','note_link_upsert','note_memory_review')
GROUP BY kind,entity_id;
DROP TABLE tags;
DROP TABLE latest;
