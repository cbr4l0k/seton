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
    assert_eq!(core.trigger_sync().unwrap(), SyncStatus::Unpaired);
    core.stop_sync().unwrap();
    assert_eq!(core.sync_status().unwrap(), SyncStatus::Stopped);
    core.shutdown();
    core.shutdown();
    assert!(matches!(
        block_on(core.bootstrap_workspace()),
        Err(MobileError::Closed)
    ));
}

#[test]
fn tags_rank_related_labels_and_merge_by_id() {
    assert!(extract_inline_tags(String::new()).is_empty());
    assert_eq!(
        extract_inline_tags("#diseño `#skip` #diseño".into()),
        ["diseño"]
    );
    let dir = tempfile::tempdir().unwrap();
    let core = MobileCore::start_with_paths(dir.path().display().to_string()).unwrap();
    block_on(async {
        assert!(rank_text_context_suggestions(String::new(), vec![], vec![], vec![]).is_empty());
        let mut draft = input(None, "draft");
        draft.capture_contexts = ["red", "blue"]
            .map(|s| CaptureContextInput::Text { text: s.into() })
            .into();
        let note = core.save_note(draft).await.unwrap();
        let data = core.bootstrap_workspace().await.unwrap();
        let ranked = rank_text_context_suggestions(
            String::new(),
            vec!["red".into()],
            data.known_text_contexts,
            data.text_context_relationships,
        );
        assert_eq!(ranked.len(), 1);
        assert_eq!(ranked[0].label, "blue");
        assert!(ranked[0].related_score > 0);
        let tags = core.list_editable_text_contexts().await.unwrap();
        let id = |label: &str| tags.iter().find(|t| t.label == label).unwrap().id.clone();
        assert!(
            core.rename_text_context(id("red"), " ".into())
                .await
                .is_err()
        );
        core.rename_text_context(id("red"), "green".into())
            .await
            .unwrap();
        assert!(
            core.rename_or_merge_text_context(id("red"), "blue".into())
                .await
                .unwrap()
        );
        assert_eq!(
            core.filter_notes_by_text_contexts(vec!["blue".into()])
                .await
                .unwrap()[0]
                .id,
            note.id
        );
        core.delete_text_context(id("blue")).await.unwrap();
        assert!(core.list_editable_text_contexts().await.unwrap().is_empty());
    });
}

#[test]
fn local_calendar_and_review_pages_hide_tombstones() {
    let dir = tempfile::tempdir().unwrap();
    let core = MobileCore::start_with_paths(dir.path().display().to_string()).unwrap();
    block_on(async {
        for date in ["", "2025-02-29", "2024-13-01", "2024-1-1"] {
            assert!(matches!(
                core.filter_notes_by_day(date.into()).await,
                Err(MobileError::Invalid { .. })
            ));
        }
        assert!(matches!(
            core.note_counts_by_day("2024-03-01".into(), "2024-02-29".into())
                .await,
            Err(MobileError::Invalid { .. })
        ));
        let note = core.save_note(input(None, "draft")).await.unwrap();
        let day = chrono::DateTime::parse_from_rfc3339(&note.created_at)
            .unwrap()
            .with_timezone(&chrono::Local)
            .date_naive()
            .to_string();
        let counts = core
            .note_counts_by_day(day.clone(), day.clone())
            .await
            .unwrap();
        assert_eq!(counts.len(), 1);
        assert_eq!(counts[0].date, day);
        assert_eq!(counts[0].count, 1);
        assert_eq!(
            core.filter_notes_by_day(day.clone()).await.unwrap().notes[0].id,
            note.id
        );
        assert_eq!(core.list_unreviewed_notes().await.unwrap().total, 1);
        let page = core.list_notes_by_review(Some(false), 1, 1).await.unwrap();
        assert_eq!(page.total, 1);
        assert!(page.notes.is_empty());
        let reviewed = core.set_note_reviewed(note.id.clone(), true).await.unwrap();
        assert!(reviewed.reviewed_at.is_some());
        assert_eq!(
            core.get_note_for_sync(note.id.clone())
                .await
                .unwrap()
                .unwrap()
                .reviewed_at,
            reviewed.reviewed_at
        );
        assert_eq!(core.list_unreviewed_notes().await.unwrap().total, 0);
        core.set_note_reviewed(note.id.clone(), false)
            .await
            .unwrap();
        core.delete_note(note.id.clone()).await.unwrap();
        assert!(matches!(
            core.set_note_reviewed(note.id, true).await,
            Err(MobileError::NotFound { .. })
        ));
        assert_eq!(
            core.list_notes_by_review(None, 10, 0).await.unwrap().total,
            0
        );
        assert_eq!(
            core.filter_notes_by_day(day.clone()).await.unwrap().total,
            0
        );
        assert!(
            core.note_counts_by_day(day.clone(), day)
                .await
                .unwrap()
                .is_empty()
        );
    });
}

#[test]
fn managed_hash_uses_persisted_bytes_and_missing_files_are_nullable() {
    let dir = tempfile::tempdir().unwrap();
    let core = MobileCore::start_with_paths(dir.path().display().to_string()).unwrap();
    let path = dir.path().join("source.png");
    block_on(async {
        let mut draft = input(None, "file");
        draft.capture_contexts = vec![CaptureContextInput::ImageFile {
            source_path: path.display().to_string(),
        }];
        assert!(core.save_note(draft).await.is_err());
        std::fs::write(&path, b"abc").unwrap();
        for image in [
            CaptureContextInput::ImageFile {
                source_path: path.display().to_string(),
            },
            CaptureContextInput::ImagePasted {
                bytes: b"abc".to_vec(),
                mime_type: "image/png".into(),
                file_name: None,
            },
        ] {
            let mut draft = input(None, "image");
            draft.capture_contexts = vec![image];
            let note = core.save_note(draft).await.unwrap();
            let saved = &note.capture_contexts[0];
            assert_eq!(
                saved.content_hash.as_deref(),
                Some("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
            );
            std::fs::remove_file(saved.managed_path.as_ref().unwrap()).unwrap();
            let loaded = core.get_note(note.id).await.unwrap();
            assert_eq!(loaded.capture_contexts[0].id, saved.id);
            assert!(loaded.capture_contexts[0].content_hash.is_none());
        }
    });
}

#[test]
fn review_assignment_checks_revision_and_preserves_managed_images() {
    let dir = tempfile::tempdir().unwrap();
    let core = MobileCore::start_with_paths(dir.path().display().to_string()).unwrap();
    block_on(async {
        let saved = core.save_note(input(None, "draft")).await.unwrap();
        assert!(matches!(
            core.assign_tags(saved.id.clone(), "stale".into(), vec!["new".into()], true)
                .await,
            Err(MobileError::Invalid { .. })
        ));
        assert_eq!(core.list_unreviewed_notes().await.unwrap().total, 1);
        let updated = core
            .assign_tags(
                saved.id.clone(),
                saved.updated_at,
                vec!["#new".into(), "NEW".into()],
                true,
            )
            .await
            .unwrap();
        assert_eq!(updated.id, saved.id);
        assert!(updated.reviewed_at.is_some());
        assert_eq!(
            updated
                .capture_contexts
                .iter()
                .filter(|c| c.text_value.as_deref() == Some("new"))
                .count(),
            1
        );
        let image = saved
            .capture_contexts
            .iter()
            .find(|c| c.managed_path.is_some())
            .unwrap();
        assert!(image.content_hash.is_some());
        assert!(
            updated
                .capture_contexts
                .iter()
                .any(|c| c.id == image.id && c.content_hash == image.content_hash)
        );
        assert!(
            updated
                .capture_contexts
                .iter()
                .filter(|c| c.managed_path.is_none())
                .all(|c| c.content_hash.is_none())
        );
    });
}

#[test]
fn parse_pairing_payload_validates_relay_and_webdav_uris() {
    let secret = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"; // 32 zero bytes in base64url no-pad
    let fp = "QkJCQkJCQkJCQkJCQkJCQkJCQkJCQkJCQkJCQkJCQkI"; // 32 0x42 bytes in base64url no-pad
    let mailbox = "0123456789abcdef0123456789abcdef";

    let relay_uri = format!(
        "  seton-sync://v1?b=relay&u=https%3A%2F%2Frelay.example.com&m={mailbox}&s={secret}&e=2&fp={fp} \n"
    );
    let parsed = parse_pairing_payload(relay_uri).unwrap();
    assert_eq!(parsed.backend, SyncBackend::Relay);
    assert_eq!(parsed.server_url, "https://relay.example.com/");
    assert_eq!(parsed.mailbox_id, mailbox);
    assert_eq!(parsed.secret_b64u, secret);
    assert_eq!(parsed.key_epoch, 2);
    assert_eq!(parsed.spki_pin_b64u.as_deref(), Some(fp));

    let dav_uri = format!(
        "seton-sync://v1?b=webdav&u=https%3A%2F%2Fdav.example.com%2Fremote.php%2Fdav&m={mailbox}&s={secret}&e=1"
    );
    let parsed_dav = parse_pairing_payload(dav_uri).unwrap();
    assert_eq!(parsed_dav.backend, SyncBackend::WebDav);
    assert_eq!(parsed_dav.spki_pin_b64u, None);

    // Reject http://, wrong scheme, bad mailbox, bad secret, missing fields.
    assert!(matches!(
        parse_pairing_payload(format!(
            "seton-sync://v1?b=relay&u=http%3A%2F%2Frelay.example.com&m={mailbox}&s={secret}&e=1"
        )),
        Err(MobileError::Invalid { .. })
    ));
    assert!(matches!(
        parse_pairing_payload("https://example.com".into()),
        Err(MobileError::Invalid { .. })
    ));
    assert!(matches!(
        parse_pairing_payload(format!(
            "seton-sync://v1?b=relay&u=https%3A%2F%2Frelay.example.com&m=bad&s={secret}&e=1"
        )),
        Err(MobileError::Invalid { .. })
    ));
}

#[test]
fn sync_bindings_configure_status_transient_error_and_unpair() {
    let dir = tempfile::tempdir().unwrap();
    let core = MobileCore::start_with_paths(dir.path().display().to_string()).unwrap();
    let secret = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA".to_string();
    let mailbox = "0123456789abcdef0123456789abcdef".to_string();

    block_on(async {
        // Before pairing: saving a note must NOT enqueue anything into sync_outbox.
        let note = core.save_note(input(None, "offline note")).await.unwrap();
        let status = core.get_sync_status().await.unwrap();
        assert!(!status.paired);
        assert!(!status.enabled);
        assert!(!status.device_id.is_empty());
        assert_eq!(status.mailbox_id, None);
        assert_eq!(status.pending_outbox_count, 0);
        assert_eq!(status.unresolved_conflict_count, 0);
        assert_eq!(status.last_synced_at, None);

        // sync_now while unpaired fails with Invalid without network activity.
        assert!(matches!(
            core.sync_now().await,
            Err(MobileError::Invalid { .. })
        ));

        // Non-https non-loopback URL is rejected at configure time.
        let bad_cfg = SyncConfiguration {
            backend: SyncBackend::Relay,
            server_url: "http://relay.example.com".into(),
            mailbox_id: mailbox.clone(),
            secret_b64u: secret.clone(),
            key_epoch: 1,
            webdav_auth: WebDavAuth::None,
            custom_root_ca_pem: None,
            spki_pin_b64u: None,
            allow_insecure_loopback_http: false,
        };
        assert!(matches!(
            core.configure_sync(bad_cfg).await,
            Err(MobileError::Invalid { .. })
        ));

        // Valid WebDAV config configures cleanly without touching the network.
        let dav_cfg = SyncConfiguration {
            backend: SyncBackend::WebDav,
            server_url: "https://dav.example.com/seton".into(),
            mailbox_id: mailbox.clone(),
            secret_b64u: secret.clone(),
            key_epoch: 1,
            webdav_auth: WebDavAuth::Basic {
                username: "alice".into(),
                password: "app-password".into(),
            },
            custom_root_ca_pem: None,
            spki_pin_b64u: None,
            allow_insecure_loopback_http: false,
        };
        let paired_status = core.configure_sync(dav_cfg).await.unwrap();
        assert!(paired_status.paired);
        assert!(paired_status.enabled);
        assert_eq!(paired_status.state, SyncStatus::Running);
        assert_eq!(paired_status.backend, Some(SyncBackend::WebDav));
        assert_eq!(
            paired_status.server_url.as_deref(),
            Some("https://dav.example.com/seton")
        );
        assert_eq!(paired_status.mailbox_id.as_deref(), Some(mailbox.as_str()));

        // Saving a note after pairing enqueues into sync_outbox.
        core.save_note(input(None, "paired note")).await.unwrap();
        let after_save = core.get_sync_status().await.unwrap();
        assert!(after_save.pending_outbox_count > 0);

        // Configure a Relay pointing to an unused loopback port so sync_now returns SyncTransient.
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let closed_port = listener.local_addr().unwrap().port();
        drop(listener);
        let relay_cfg = SyncConfiguration {
            backend: SyncBackend::Relay,
            server_url: format!("http://127.0.0.1:{closed_port}"),
            mailbox_id: mailbox.clone(),
            secret_b64u: secret.clone(),
            key_epoch: 1,
            webdav_auth: WebDavAuth::None,
            custom_root_ca_pem: None,
            spki_pin_b64u: None,
            allow_insecure_loopback_http: true,
        };
        core.configure_sync(relay_cfg).await.unwrap();
        let err = core.sync_now().await.unwrap_err();
        assert!(
            matches!(err, MobileError::SyncTransient { .. }),
            "expected SyncTransient for closed loopback port, got: {err:?}"
        );
        let after_err = core.get_sync_status().await.unwrap();
        assert!(after_err.last_error.is_some());

        // Unpair clears sync config, disables outbox, clears pending outbox, keeps local notes.
        core.unpair_sync().await.unwrap();
        let unpaired = core.get_sync_status().await.unwrap();
        assert!(!unpaired.paired);
        assert!(!unpaired.enabled);
        assert_eq!(unpaired.state, SyncStatus::Unpaired);
        assert_eq!(unpaired.backend, None);
        assert_eq!(unpaired.mailbox_id, None);
        assert_eq!(unpaired.pending_outbox_count, 0);
        assert_eq!(unpaired.last_error, None);
        assert_eq!(core.get_note(note.id).await.unwrap().body, "offline note");
    });
}
