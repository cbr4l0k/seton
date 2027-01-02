use seton_core::{
    AppPaths, Backend, NoteRepository, PairingPayload, SyncClient,
    db::schema,
    sync_crypto::{MailboxKeys, RootSecret},
    sync_transport::{InMemoryTransport, ListAnomaly, Transport, TransportError, TransportOp},
};
use std::time::Duration;
use tempfile::TempDir;

struct Device {
    dir: TempDir,
    repo: NoteRepository,
}
impl Device {
    async fn new() -> Self {
        let dir = TempDir::new().unwrap();
        let repo = Self::open(&dir).await;
        Self { dir, repo }
    }
    async fn open(dir: &TempDir) -> NoteRepository {
        let paths = AppPaths::from_root(dir.path());
        paths.ensure_dirs().unwrap();
        NoteRepository::new(schema::connect(&paths).await.unwrap(), paths)
    }
    async fn restart(&mut self) {
        self.repo.pool().close().await;
        self.repo = Self::open(&self.dir).await;
    }
    async fn exec(&self, s: &str) {
        sqlx::raw_sql(s).execute(self.repo.pool()).await.unwrap();
    }
    async fn read(&self, s: &str) -> String {
        sqlx::query_scalar(s)
            .fetch_one(self.repo.pool())
            .await
            .unwrap()
    }
}
struct Network {
    t: InMemoryTransport,
    k: MailboxKeys,
}
impl Network {
    fn new() -> Self {
        Self {
            t: InMemoryTransport::new(),
            k: RootSecret::generate()
                .unwrap()
                .derive([7; 16], 1.try_into().unwrap()),
        }
    }
    fn client<'a>(&'a self, d: &'a Device) -> SyncClient<'a, InMemoryTransport> {
        SyncClient::new(&d.repo, &self.k, &self.t)
    }
    async fn pair(&self) -> (Device, Device) {
        let a = Device::new().await;
        let b = Device::new().await;
        self.client(&a).sync().await.unwrap();
        self.client(&b).sync().await.unwrap();
        (a, b)
    }
    fn interrupt(&self, op: TransportOp) {
        self.t
            .faults()
            .fail_next_op(op, 1, TransportError::ConnectionDropped("offline".into()));
    }
}
const NOTE: &str = "INSERT INTO notes(id,body,content_hash,analysis_status,created_at,updated_at) VALUES('n','red green blue','h','not_requested','1','1')";
const BODY: &str = "SELECT body FROM notes WHERE id='n'";

#[tokio::test]
async fn bidirectional_library() {
    let net = Network::new();
    let (a, b) = net.pair().await;
    a.exec(NOTE).await;
    a.exec("INSERT INTO notes(id,body,content_hash,analysis_status,created_at,updated_at) VALUES('b','second','h','not_requested','1','1');
    INSERT INTO text_contexts VALUES('tag','Rust','rust','1','2','');
    INSERT INTO capture_contexts(id,note_id,context_type,text_context_id,created_at,updated_at) VALUES('t','n','text','tag','1','1');
    INSERT INTO capture_contexts(id,note_id,context_type,source_label,source_uri,quote,created_at,updated_at) VALUES('s','n','source','Book','https://example.org','line','1','1');
    INSERT INTO note_links VALUES('l','n',NULL,'b','connection','1');
    INSERT INTO note_memory(note_id,reps,due_at) VALUES('n',1,'3');").await;
    assert_eq!(net.client(&a).sync().await.unwrap().pushed, 1);
    assert_eq!(net.client(&b).sync().await.unwrap().pulled, 1);
    assert_eq!(
        b.read("SELECT source_label||quote||source_uri FROM capture_contexts WHERE id='s'")
            .await,
        "Booklinehttps://example.org"
    );
    assert_eq!(b.read("SELECT label FROM text_contexts JOIN capture_contexts ON text_context_id=text_contexts.id").await,"Rust");
    assert_eq!(
        b.read("SELECT relation FROM note_links").await,
        "connection"
    );
    b.exec("UPDATE note_memory SET reps=reps+1; UPDATE text_contexts SET label='Code',normalized_label='code'; DELETE FROM note_links; UPDATE notes SET deleted_at='4' WHERE id='b'; UPDATE notes SET body='new' WHERE id='n'").await;
    net.client(&b).sync().await.unwrap();
    let status = net.client(&a).sync().await.unwrap();
    assert_eq!((status.pushed, status.pulled), (0, 1));
    assert_eq!(a.read(BODY).await, "new");
    assert_eq!(a.read("SELECT label FROM text_contexts").await, "Code");
    assert_eq!(
        a.read("SELECT deleted_at FROM notes WHERE id='b'").await,
        "4"
    );
    assert_eq!(
        a.read("SELECT reps||':'||(SELECT count(*) FROM note_links) FROM note_memory")
            .await,
        "2:0"
    );
}

#[tokio::test]
async fn offline_edits_converge() {
    let net = Network::new();
    let (a, b) = net.pair().await;
    a.exec(NOTE).await;
    net.client(&a).sync().await.unwrap();
    net.client(&b).sync().await.unwrap();
    a.exec("UPDATE notes SET body='RED green blue'").await;
    b.exec("UPDATE notes SET body='red green BLUE'").await;
    for d in [&a, &b, &a] {
        assert_eq!(net.client(d).sync().await.unwrap().conflicts, 0);
    }
    for d in [&a, &b] {
        assert_eq!(d.read(BODY).await, "RED green BLUE");
    }
    a.exec("UPDATE notes SET body='RED first BLUE'").await;
    b.exec("UPDATE notes SET body='RED second BLUE'").await;
    net.client(&b).sync().await.unwrap();
    for d in [&a, &b] {
        assert_eq!(net.client(d).sync().await.unwrap().conflicts, 1);
    }
    assert_eq!(a.read(BODY).await, b.read(BODY).await);
    let versions = "SELECT base_body||current_body||incoming_body FROM note_conflicts";
    let saved = a.read(versions).await;
    assert!(saved.contains("first") && saved.contains("second") && saved.contains("green"));
    assert_eq!(saved, b.read(versions).await);
}

#[tokio::test]
async fn restart_after_ambiguous_upload_and_failed_pull() {
    let net = Network::new();
    let (mut a, mut b) = net.pair().await;
    let id = a.repo.sync_clock().await.unwrap().2;
    a.exec(NOTE).await;
    net.interrupt(TransportOp::PutLogItem);
    assert!(net.client(&a).sync().await.is_err());
    let bytes: Vec<u8> = sqlx::query_scalar("SELECT envelope FROM sync_upload")
        .fetch_one(a.repo.pool())
        .await
        .unwrap();
    // Simulate the server having persisted the write before the reply was lost.
    net.t.put_log_item(&id, 1, &bytes).await.unwrap();
    a.restart().await;
    a.exec("UPDATE notes SET body='after restart'").await;
    assert_eq!(net.client(&a).sync().await.unwrap().pushed, 2);
    assert_eq!(net.t.get_log_item(&id, 1).await.unwrap(), bytes);
    net.interrupt(TransportOp::GetLogItem);
    assert!(net.client(&b).sync().await.is_err());
    assert!(b.repo.sync_cursors().await.unwrap().is_empty());
    b.restart().await;
    net.t.faults().set_list_anomaly(ListAnomaly::Duplicate);
    net.interrupt(TransportOp::PutAck);
    assert!(net.client(&b).sync().await.is_err());
    b.restart().await;
    assert_eq!(net.client(&b).sync().await.unwrap().pulled, 0);
    assert_eq!(b.read(BODY).await, "after restart");
    assert_eq!(b.repo.sync_cursors().await.unwrap()[&id], 2);
}

#[tokio::test]
async fn pre_pairing_checkpoint_then_late_join_and_replay() {
    let net = Network::new();
    let a = Device::new().await;
    a.exec(NOTE).await;
    net.interrupt(TransportOp::PutManifest);
    assert!(net.client(&a).sync().await.is_err());
    assert_eq!(net.client(&a).sync().await.unwrap().pushed, 0);
    let mut b = Device::new().await;
    net.interrupt(TransportOp::PutManifest);
    assert!(net.client(&b).sync().await.is_err());
    b.restart().await;
    net.client(&b).sync().await.unwrap();
    assert_eq!(b.read(BODY).await, "red green blue");
    a.exec("UPDATE notes SET body='checkpoint'").await;
    let mut client = net.client(&a);
    client.snapshot_interval = Duration::ZERO;
    assert_eq!(client.sync().await.unwrap().trimmed, 0);
    net.client(&b).sync().await.unwrap();
    assert_eq!(client.sync().await.unwrap().trimmed, 1);
    a.exec("UPDATE notes SET body='tail'").await;
    net.client(&a).sync().await.unwrap();
    let c = Device::new().await;
    assert_eq!(net.client(&c).sync().await.unwrap().pulled, 1);
    assert_eq!(c.read(BODY).await, "tail");
    assert_eq!(
        c.read("SELECT applied_snapshot_id FROM sync_state")
            .await
            .len(),
        31
    );
}

#[test]
fn pairing_round_trip() {
    let mut p = PairingPayload {
        backend: Backend::WebDav,
        url: "https://example.org/notes/".parse().unwrap(),
        mailbox_id: [9; 16],
        secret: RootSecret::generate().unwrap(),
        epoch: 1.try_into().unwrap(),
        fingerprint: Some([3; 32]),
    };
    let code = p.encode().unwrap();
    assert!(code.starts_with("seton-sync://v1?b=webdav&u=https%3A%2F%2F"));
    let other = PairingPayload::decode(&code).unwrap();
    assert!(other.keys().access_key() == p.keys().access_key());
    assert_eq!(other.fingerprint, p.fingerprint);
    assert!(PairingPayload::decode(&format!("{}&e=2", code.as_str())).is_err());
    p.url = "https://user:pass@example.org/".parse().unwrap();
    assert!(p.encode().is_err());
}

#[tokio::test]
async fn failed_second_batch_never_skips_the_first_cursor() {
    let net = Network::new();
    let (a, b) = net.pair().await;
    a.exec(
        "WITH RECURSIVE ids(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM ids WHERE i<129)
        INSERT INTO notes(id,body,content_hash,analysis_status,created_at,updated_at)
        SELECT 'n'||i,'body','h','not_requested','1','1' FROM ids",
    )
    .await;
    assert_eq!(net.client(&a).sync().await.unwrap().pushed, 2);
    let id = a.repo.sync_clock().await.unwrap().2;
    let original = net.t.get_log_item(&id, 2).await.unwrap();
    net.t.delete_log_items(&id, &[2]).await.unwrap();
    net.t
        .put_log_item(&id, 2, &net.t.get_log_item(&id, 1).await.unwrap())
        .await
        .unwrap();
    assert!(net.client(&b).sync().await.is_err());
    assert_eq!(b.repo.sync_cursors().await.unwrap()[&id], 1);
    net.t.delete_log_items(&id, &[2]).await.unwrap();
    net.t.put_log_item(&id, 2, &original).await.unwrap();
    assert_eq!(net.client(&b).sync().await.unwrap().pulled, 1);
    assert_eq!(
        b.read("SELECT CAST(count(*) AS TEXT) FROM notes").await,
        "129"
    );
}

#[test]
fn independent_core_runtimes_sync_saved_notes() {
    use seton_core::{Core, CoreOptions, SaveNoteInput};
    use std::sync::Arc;
    let dirs = [TempDir::new().unwrap(), TempDir::new().unwrap()];
    let [a, b] = dirs.each_ref().map(|dir| {
        Core::start_with_options(
            AppPaths::from_root(dir.path()),
            CoreOptions {
                start_url_worker: false,
            },
        )
        .unwrap()
        .0
    });
    let net = Network::new();
    let keys = Arc::new(net.k);
    let run = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap();
    run.block_on(async {
        for core in [&a, &b] {
            core.sync(keys.clone(), net.t.clone()).await.unwrap();
        }
        for (writer, reader, body) in [(&a, &b, "desktop"), (&b, &a, "mobile")] {
            let saved = writer
                .save_note(SaveNoteInput {
                    note_id: None,
                    body: body.into(),
                    capture_contexts: vec![],
                    known_tags: None,
                })
                .await
                .unwrap();
            writer.sync(keys.clone(), net.t.clone()).await.unwrap();
            reader.sync(keys.clone(), net.t.clone()).await.unwrap();
            assert_eq!(reader.get_note(saved.id).await.unwrap().body, body);
        }
    });
    a.shutdown();
    b.shutdown();
}
