SELECT json_object(
 'notes', (SELECT json_group_array(json(data) ORDER BY id) FROM sync_note_data),
 'note_tombstones', (SELECT json_group_array(json_object('note_id',id,'deleted_at',deleted_at) ORDER BY id) FROM notes WHERE deleted_at IS NOT NULL),
 'text_contexts', (SELECT json_group_array(json(data) ORDER BY id) FROM sync_tag_data),
 'text_context_aliases', (SELECT json_group_array(json_object('alias_id',alias_id,'canonical_id',canonical_id,'merged_at',merged_at) ORDER BY alias_id) FROM text_context_aliases),
 'capture_contexts', (SELECT json_group_array(json(data) ORDER BY id) FROM sync_context_data),
 'note_links', (SELECT json_group_array(json(data) ORDER BY id) FROM sync_link_data),
 'note_memory', (SELECT json_group_array(json(data) ORDER BY id) FROM sync_review_data),
 'sync_tombstones', (SELECT json_group_array(json_object('entity_type',entity_type,'entity_id',entity_id,'deleted_at',deleted_at,'deleted_by_device_id',deleted_by_device_id) ORDER BY entity_type,entity_id) FROM sync_tombstones),
 'unresolved_conflicts', (SELECT json_group_array(json_object('op_id',op_id,'note_id',note_id,'base_body',base_body,'current_body',current_body,'incoming_body',incoming_body,'resolved_at',resolved_at) ORDER BY op_id) FROM note_conflicts),
 'history', (SELECT json_group_array(json_object('op_id',op_id,'hlc',hlc,'kind',kind,'data',json(data)) ORDER BY hlc,op_id) FROM sync_history)
)
