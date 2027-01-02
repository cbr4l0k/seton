use super::*;
use crate::{paths::AppPaths, sync_crypto::RootSecret, sync_transport::InMemoryTransport};
use serde_json::json;
use sqlx::sqlite::SqlitePoolOptions;

async fn replica() -> NoteRepository {
    let pool = SqlitePoolOptions::new()
        .max_connections(1)
        .connect("sqlite::memory:")
        .await
        .unwrap();
    sqlx::migrate!("./migrations").run(&pool).await.unwrap();
    let repo = NoteRepository::new(pool, AppPaths::from_root(".".as_ref()));
    repo.set_sync_enabled(true).await.unwrap();
    repo
}
struct Pair {
    a: NoteRepository,
    b: NoteRepository,
    keys: MailboxKeys,
    t: InMemoryTransport,
    id: String,
    other: String,
}
impl Pair {
    async fn new() -> Self {
        let a = replica().await;
        let b = replica().await;
        let id = a.sync_clock().await.unwrap().2;
        let other = b.sync_clock().await.unwrap().2;
        let keys = RootSecret::generate()
            .unwrap()
            .derive([7; 16], 1.try_into().unwrap());
        let t = InMemoryTransport::new();
        t.put_format(
            json!({"layout_version":1,"min_reader_version":1,"mailbox_id":keys.mailbox_id()})
                .to_string()
                .as_bytes(),
        )
        .await
        .unwrap();
        let m = json!({"payload_version":1,"mailbox_id":keys.mailbox_id(),"key_epoch":1,"manifest_seq":1,"latest_snapshot_id":null,"latest_snapshot_cursors":{},"devices":{(id.clone()):{"status":"active"},(other.clone()):{"status":"active"}}});
        t.put_manifest(
            &keys
                .encrypt(Object::Manifest, m.to_string().as_bytes())
                .unwrap(),
            None,
        )
        .await
        .unwrap();
        Self {
            a,
            b,
            id,
            other,
            keys,
            t,
        }
    }
    fn mailbox<'a>(&'a self, repo: &'a NoteRepository) -> Mailbox<'a> {
        Mailbox {
            repo,
            keys: &self.keys,
            transport: &self.t,
        }
    }
    async fn append(&self, seq: u64, body: &str) {
        let op = Operation {
            op_id: seq.to_string(),
            hlc: format!("1900000000000:{seq:04}:{}", self.id),
            kind: "note_upsert".into(),
            critical: true,
            data: json!({"note_id":"n","body":body,"base_body":"initial","created_at":"1","updated_at":"2"}),
        };
        let item = json!({"payload_version":1,"device_id":self.id,"seq":seq,"created_at":"2026-01-01T00:00:00Z","ops":[op]});
        let a = self.mailbox(&self.a);
        let enc = a
            .seal(
                Object::LogItem {
                    device: device(&self.id).unwrap(),
                    seq: seq.try_into().unwrap(),
                },
                &item,
            )
            .unwrap();
        self.t.put_log_item(&self.id, seq, &enc).await.unwrap();
        a.apply_log_item(&self.id, seq).await.unwrap();
    }
}

#[tokio::test]
async fn full_state_and_index_round_trip() {
    let p = Pair::new().await;
    p.append(1, "initial").await;
    sqlx::raw_sql("INSERT INTO notes(id,body,content_hash,analysis_status,created_at,updated_at) VALUES
 ('b','searchable','h','not_requested','1','1'),('c','gone','h','not_requested','1','1');
 INSERT INTO note_memory(note_id,reps,due_at) VALUES('n',2,'3'),('c',1,'3');
 UPDATE notes SET deleted_at='4' WHERE id='c';
 INSERT INTO text_contexts VALUES('tag','Rust','rust','1','2','');
 INSERT INTO text_context_aliases VALUES('old','tag','2');
 INSERT INTO capture_contexts(id,note_id,context_type,text_context_id,created_at,updated_at) VALUES('t','n','text','tag','1','1');
 INSERT INTO capture_contexts(id,note_id,context_type,source_path,managed_path,image_sha256,image_byte_len,image_mime_type,created_at,updated_at)
 VALUES('img','n','image','/private','/private',lower(hex(zeroblob(32))),99,'image/png','1','1');
 INSERT INTO note_links VALUES('l','n',NULL,'b','connection','1');
 INSERT INTO note_conflicts VALUES('op','n','base','left','right',NULL);").execute(p.a.pool()).await.unwrap();
    let a = p.mailbox(&p.a);
    let b = p.mailbox(&p.b);
    let state = a.export().await.unwrap().state;
    assert!(!serde_json::to_string(&state).unwrap().contains("/private"));
    let id = a.publish_snapshot().await.unwrap();
    let bytes = p.t.get_snapshot(&id).await.unwrap();
    assert!(!bytes.windows(10).any(|s| s == b"searchable"));
    assert_eq!(b.restore_latest().await.unwrap()[&p.id], 1);
    assert_eq!(state, b.export().await.unwrap().state);
    assert!(p.b.sync_clock().await.unwrap().0 >= 1900000000000);
    for (sql, expected) in [
        ("SELECT count(*) FROM sync_outbox", 0),
        (
            "SELECT count(*) FROM note_search WHERE note_search MATCH 'searchable'",
            1,
        ),
        (
            "SELECT count(*) FROM note_search WHERE note_search MATCH 'gone'",
            0,
        ),
        (
            "SELECT count(*) FROM capture_contexts WHERE length(blob_id)=64 AND managed_path IS NULL",
            1,
        ),
    ] {
        assert_eq!(
            sqlx::query_scalar::<_, i64>(sql)
                .fetch_one(p.b.pool())
                .await
                .unwrap(),
            expected
        );
    }
    assert!(b.restore_latest().await.is_err());
    b.publish_ack().await.unwrap();
    assert_eq!(
        a.active_acks().await.unwrap()[&p.other]
            .as_ref()
            .unwrap()
            .applied_snapshot_id
            .as_ref(),
        Some(&id)
    );
}
#[tokio::test]
async fn missing_lagging_and_swapped_acks() {
    let p = Pair::new().await;
    let a = p.mailbox(&p.a);
    let b = p.mailbox(&p.b);
    p.append(1, "initial").await;
    p.append(2, "later").await;
    a.publish_ack().await.unwrap();
    assert_eq!(a.trim_log().await.unwrap(), 0);
    assert!(b.apply_log_item(&p.id, 2).await.is_err());
    assert!(p.b.sync_cursors().await.unwrap().is_empty());
    b.apply_log_item(&p.id, 1).await.unwrap();
    b.publish_ack().await.unwrap();
    assert_eq!(a.trim_log().await.unwrap(), 1);
    p.t.put_ack(&p.other, &p.t.get_ack(&p.id).await.unwrap())
        .await
        .unwrap();
    assert!(a.trim_log().await.is_err());
    b.apply_log_item(&p.id, 2).await.unwrap();
    b.publish_ack().await.unwrap();
    assert_eq!(a.trim_log().await.unwrap(), 1);
    assert!(p.t.list_log_items(&p.id, 0, None).await.unwrap().is_empty());
}
#[tokio::test]
async fn checkpoint_then_tail_and_grace_window() {
    let p = Pair::new().await;
    let a = p.mailbox(&p.a);
    let b = p.mailbox(&p.b);
    p.append(1, "initial").await;
    let first = a.publish_snapshot().await.unwrap();
    p.append(2, "later").await;
    assert_eq!(a.trim_log().await.unwrap(), 1);
    let cursor = b.restore_latest().await.unwrap()[&p.id];
    let tail = p.t.list_log_items(&p.id, cursor, None).await.unwrap();
    assert_eq!(tail, vec![2]);
    b.apply_log_item(&p.id, 2).await.unwrap();
    assert_eq!(
        a.export().await.unwrap().state,
        b.export().await.unwrap().state
    );
    let second = a.publish_snapshot().await.unwrap();
    let third = a.publish_snapshot().await.unwrap();
    assert_eq!(a.compact_snapshots().await.unwrap(), 1);
    assert!(p.t.get_snapshot(&first).await.is_err());
    assert!(p.t.get_snapshot(&second).await.is_ok());
    p.t.delete_snapshot(&third).await.unwrap();
    assert!(a.trim_log().await.is_err());
    assert!(p.t.get_log_item(&p.id, 2).await.is_ok());
}

#[tokio::test]
async fn revoked_reader_no_longer_blocks_the_writer() {
    let p = Pair::new().await;
    let a = p.mailbox(&p.a);
    p.append(1, "initial").await;
    a.publish_ack().await.unwrap();
    let (mut m, etag) = a.manifest().await.unwrap();
    m.devices.get_mut(&p.other).unwrap().status = "revoked".into();
    m.manifest_seq += 1;
    p.t.put_manifest(&a.seal(Object::Manifest, &m).unwrap(), etag.as_deref())
        .await
        .unwrap();
    assert!(p.mailbox(&p.b).publish_ack().await.is_err());
    assert_eq!(a.trim_log().await.unwrap(), 1);
}

#[tokio::test]
async fn failed_restore_rolls_back_state_clock_and_suppression() {
    let p = Pair::new().await;
    let a = p.mailbox(&p.a);
    let b = p.mailbox(&p.b);
    p.append(1, "initial").await;
    let id = a.publish_snapshot().await.unwrap();
    let mut s = a.latest(&a.manifest().await.unwrap().0).await.unwrap();
    s.state["note_links"] = json!([{"id":"invalid"}]);
    p.t.delete_snapshot(&id).await.unwrap();
    p.t.put_snapshot(&id, &a.seal(Object::Snapshot(&id), &s).unwrap())
        .await
        .unwrap();
    let before = p.b.sync_clock().await.unwrap();
    assert!(b.restore_latest().await.is_err());
    assert_eq!(before, p.b.sync_clock().await.unwrap());
    assert!(p.b.sync_cursors().await.unwrap().is_empty());
    assert_eq!(
        sqlx::query_scalar::<_, i64>(
            "SELECT applying_remote+(SELECT count(*) FROM notes) FROM sync_state"
        )
        .fetch_one(p.b.pool())
        .await
        .unwrap(),
        0
    );
}

#[tokio::test]
async fn periodic_publication_protects_pre_log_notes() {
    let p = Pair::new().await;
    let a = p.mailbox(&p.a);
    let b = p.mailbox(&p.b);
    p.a.set_sync_enabled(false).await.unwrap();
    sqlx::query("INSERT INTO notes(id,body,content_hash,analysis_status,created_at,updated_at) VALUES('n','legacy','h','not_requested','1','1')").execute(p.a.pool()).await.unwrap();
    p.a.set_sync_enabled(true).await.unwrap();
    let interval = std::time::Duration::from_secs(3600);
    assert!(a.publish_snapshot_if_due(interval).await.unwrap().is_some());
    assert!(a.publish_snapshot_if_due(interval).await.unwrap().is_none());
    assert!(b.publish_snapshot().await.is_err());
    b.restore_latest().await.unwrap();
    b.publish_snapshot().await.unwrap();
}
