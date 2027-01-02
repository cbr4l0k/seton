INSERT INTO notes(id,body,content_hash,analysis_status,created_at,updated_at,reviewed_at,last_opened_at)
SELECT value->>'note_id',value->>'body',value->>'content_hash','not_requested',
       value->>'created_at',value->>'updated_at',value->>'reviewed_at',value->>'last_opened_at'
FROM json_each(?1,'$.notes');

UPDATE notes SET deleted_at=value->>'deleted_at'
FROM json_each(?1,'$.note_tombstones') t WHERE notes.id=t.value->>'note_id';

INSERT INTO text_contexts(id,label,normalized_label,created_at,updated_at,updated_by_device_id)
SELECT value->>'id',value->>'label',value->>'normalized_label',value->>'created_at',
       value->>'updated_at',value->>'updated_by_device_id' FROM json_each(?1,'$.text_contexts');

INSERT INTO text_context_aliases(alias_id,canonical_id,merged_at)
SELECT value->>'alias_id',value->>'canonical_id',value->>'merged_at' FROM json_each(?1,'$.text_context_aliases');

INSERT INTO capture_contexts(id,note_id,context_type,text_context_id,text_value,url_value,
 url_label,source_label,quote,source_uri,media_artist,media_position_ms,image_sha256,
 image_mime_type,image_byte_len,blob_id,sort_order,created_at,updated_at)
SELECT value->>'context_id',value->>'note_id',value->>'context_type',value->>'text_context_id',
 value->>'text_value',value->>'url_value',
 CASE WHEN value->>'context_type'='url' THEN value->>'display_label' END,
 CASE WHEN value->>'context_type'='source' THEN value->>'display_label' END,
 value->>'quote',value->>'source_uri',value->>'media_artist',value->>'media_position_ms',
 value->>'plaintext_sha256',value->>'mime_type',value->>'byte_len',value->>'blob_id',
 value->>'sort_order',value->>'created_at',value->>'updated_at' FROM json_each(?1,'$.capture_contexts');

INSERT INTO note_links(id,synthesis_note_id,source_a_id,source_b_id,relation,created_at)
SELECT value->>'id',value->>'synthesis_note_id',value->>'source_a_id',value->>'source_b_id',
 value->>'relation',value->>'created_at' FROM json_each(?1,'$.note_links');

INSERT INTO note_memory(note_id,stability_days,difficulty,reps,last_reviewed_at,due_at)
SELECT value->>'note_id',value->>'stability_days',value->>'difficulty',value->>'reps',
 value->>'last_reviewed_at',value->>'due_at' FROM json_each(?1,'$.note_memory');

INSERT INTO sync_tombstones(entity_type,entity_id,deleted_at,deleted_by_device_id)
SELECT value->>'entity_type',value->>'entity_id',value->>'deleted_at',value->>'deleted_by_device_id'
FROM json_each(?1,'$.sync_tombstones');

INSERT INTO note_conflicts(op_id,note_id,base_body,current_body,incoming_body,resolved_at)
SELECT value->>'op_id',value->>'note_id',value->>'base_body',value->>'current_body',
 value->>'incoming_body',value->>'resolved_at' FROM json_each(?1,'$.unresolved_conflicts');

INSERT INTO sync_history(op_id,hlc,kind,data)
SELECT value->>'op_id',value->>'hlc',value->>'kind',value->'data' FROM json_each(?1,'$.history');
