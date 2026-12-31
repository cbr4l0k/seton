use futures_lite::future::block_on;
use seton_mobile::*;

#[test]
fn highlights_use_exclusive_utf16_offsets_and_skip_invalid_boundaries() {
    let output = HighlightedText::from(seton_core::HighlightedText {
        text: "a😀中文é".into(),
        highlights: vec![
            1..5,
            5..11,
            11..13,
            2..5,
            5..9,
            11..99,
            usize::MAX..usize::MAX,
        ],
    });
    assert_eq!(
        output.highlights,
        vec![
            Utf16Range {
                start: 1,
                end_exclusive: 3
            },
            Utf16Range {
                start: 3,
                end_exclusive: 5
            },
            Utf16Range {
                start: 5,
                end_exclusive: 6
            },
        ]
    );
}

fn input(note_id: Option<String>, body: &str) -> SaveNoteInput {
    use CaptureContextInput::*;
    SaveNoteInput {
        note_id,
        body: body.into(),
        known_tags: None,
        capture_contexts: vec![
            Text {
                text: "research".into(),
            },
            Url {
                url: "https://example.org".into(),
                display_label: Some("Example".into()),
                quote: Some("passage".into()),
            },
            Source {
                quote: Some("excerpt".into()),
                label: None,
                uri: None,
                media_artist: None,
                media_position_ms: None,
            },
            ImagePasted {
                bytes: b"image".to_vec(),
                mime_type: "image/png".into(),
                file_name: None,
            },
        ],
    }
}

#[test]
fn editing_preserves_context_ids_and_deletion_leaves_only_a_tombstone() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().to_str().unwrap();
    let core = MobileCore::start_with_paths(path.into()).unwrap();
    block_on(async {
        let saved = core.save_note(input(None, "draft")).await.unwrap();
        let id = saved.id;
        let ids = |contexts: Vec<CaptureContext>| {
            contexts
                .into_iter()
                .map(|c| c.id)
                .collect::<std::collections::BTreeSet<_>>()
        };
        let original = ids(saved.capture_contexts);
        assert_eq!(original.len(), 4);
        core.save_note(input(Some(id.clone()), "😀 café"))
            .await
            .unwrap();
        let loaded = core.get_note(id.clone()).await.unwrap();
        assert_eq!(ids(loaded.capture_contexts), original);
        assert_eq!(core.bootstrap_workspace().await.unwrap().history[0].id, id);
        assert_eq!(core.list_recent_notes(1).await.unwrap()[0].id, id);
        let results = core.search_notes("café".into()).await.unwrap();
        assert_eq!(results[0].id, id);
        assert_eq!(
            results[0].preview.highlights[0],
            Utf16Range {
                start: 3,
                end_exclusive: 7
            }
        );
        core.delete_note(id.clone()).await.unwrap();
        assert!(matches!(
            core.get_note(id.clone()).await,
            Err(MobileError::NotFound { .. })
        ));
        assert!(core.search_notes("café".into()).await.unwrap().is_empty());
        assert!(core.list_recent_notes(1).await.unwrap().is_empty());
        let tombstone = core.get_note_for_sync(id.clone()).await.unwrap().unwrap();
        assert!(tombstone.deleted_at.is_some());
        core.shutdown();
        let reopened = MobileCore::start_with_paths(path.into()).unwrap();
        reopened.delete_note(id.clone()).await.unwrap();
        assert_eq!(
            reopened
                .get_note_for_sync(id)
                .await
                .unwrap()
                .unwrap()
                .deleted_at,
            tombstone.deleted_at
        );
    });
}

#[test]
fn sync_stays_dormant_and_shutdown_is_idempotent() {
    let dir = tempfile::tempdir().unwrap();
    let core = MobileCore::start_with_paths(dir.path().to_str().unwrap().into()).unwrap();
    assert_eq!(core.sync_status().unwrap(), SyncStatus::Stopped);
    assert_eq!(core.start_sync().unwrap(), SyncStatus::Unpaired);
    core.stop_sync().unwrap();
    assert_eq!(core.sync_status().unwrap(), SyncStatus::Stopped);
    core.shutdown();
    core.shutdown();
    assert!(matches!(
        block_on(core.bootstrap_workspace()),
        Err(MobileError::Closed)
    ));
}
