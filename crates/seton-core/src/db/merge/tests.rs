use super::*;
use crate::paths::AppPaths;
use sqlx::sqlite::SqlitePoolOptions;

async fn replica() -> NoteRepository {
    let pool = SqlitePoolOptions::new()
        .max_connections(1)
        .connect("sqlite::memory:")
        .await
        .unwrap();
    sqlx::migrate!("./migrations").run(&pool).await.unwrap();
    let repo = NoteRepository::new(pool, AppPaths::from_root(std::path::Path::new(".")));
    repo.set_sync_enabled(true).await.unwrap();
    repo
}

async fn outbox(repo: &NoteRepository) -> Vec<Operation> {
    let rows: Vec<(String, String, String, String)> =
        sqlx::query_as("SELECT op_id,hlc,kind,data FROM sync_outbox ORDER BY id")
            .fetch_all(repo.pool())
            .await
            .unwrap();
    rows.into_iter()
        .map(|(op_id, hlc, kind, data)| Operation {
            op_id,
            hlc,
            kind,
            critical: true,
            data: serde_json::from_str(&data).unwrap(),
        })
        .collect()
}

async fn write(repo: &NoteRepository, sql: &str) {
    sqlx::raw_sql(sql).execute(repo.pool()).await.unwrap();
}

const INITIAL:&str="INSERT INTO notes(id,body,content_hash,analysis_status,created_at,updated_at)
VALUES ('n','one two three','h','not_requested','1','1'),('b','second','h','not_requested','1','1'),('c','third','h','not_requested','1','1');";

#[test]
fn edits() {
    assert_eq!(merge_body("αβγδε", "ΑβγδΕ", "αβΓδε").unwrap(), "ΑβΓδΕ");
    assert_eq!(merge_body("hello", "hey", "help"), None);
    assert_eq!(merge_body("ab", "axb", "ayb"), None);
}

#[tokio::test]
async fn merge_and_redelivery() {
    for overlap in [false, true] {
        let a = replica().await;
        let b = replica().await;
        // Keep HLC ordering independent of test execution speed.
        write(&a,"UPDATE sync_state SET wall_ms=9000000000000,device_id='00000000-0000-4000-8000-000000000001'").await;
        write(&b,"UPDATE sync_state SET wall_ms=9000000000000,device_id='00000000-0000-4000-8000-000000000002'").await;
        write(&a, INITIAL).await;
        b.apply_remote_operations(&outbox(&a).await).await.unwrap();
        write(&a, "UPDATE notes SET body='ONE two three' WHERE id='n'").await;
        let other = if overlap {
            "first two three"
        } else {
            "one two THREE"
        };
        write(&b, &format!("UPDATE notes SET body='{other}' WHERE id='n'")).await;
        let mut ops = outbox(&b).await;
        ops.extend(outbox(&a).await);
        for db in [&a, &b] {
            db.apply_remote_operations(&ops).await.unwrap();
            db.apply_remote_operations(&ops).await.unwrap();
            let conflicts: Vec<(String, String)> =
                sqlx::query_as("SELECT current_body,incoming_body FROM note_conflicts")
                    .fetch_all(db.pool())
                    .await
                    .unwrap();
            if overlap {
                assert_eq!(conflicts.len(), 1);
                let (x, y) = &conflicts[0];
                assert!([x.as_str(), y.as_str()].contains(&other));
                assert!([x.as_str(), y.as_str()].contains(&"ONE two three"));
            } else {
                assert!(conflicts.is_empty());
                assert_eq!(
                    db.get_note_for_sync("n").await.unwrap().unwrap().body,
                    "ONE two THREE"
                );
            }
        }
    }
}

struct Rng(u64);
impl Rng {
    fn pick(&mut self, n: usize) -> usize {
        self.0 = self.0.wrapping_mul(6364136223846793005).wrapping_add(1);
        (self.0 >> 32) as usize % n
    }
}

async fn state(db: &NoteRepository, table: &str) -> Vec<String> {
    if table == "sync_history" {
        let rows: Vec<(String, String, String, String)> =
            sqlx::query_as("SELECT op_id,hlc,kind,data FROM sync_history ORDER BY op_id")
                .fetch_all(db.pool())
                .await
                .unwrap();
        return rows
            .into_iter()
            .map(|(id, hlc, kind, data)| {
                serde_json::json!([id, hlc, kind, serde_json::from_str::<Value>(&data).unwrap()])
                    .to_string()
            })
            .collect();
    }
    let columns: Vec<String> = sqlx::query_scalar("SELECT name FROM pragma_table_info(?)")
        .bind(table)
        .fetch_all(db.pool())
        .await
        .unwrap();
    sqlx::query_scalar(&format!(
        "SELECT json_array({}) FROM {table} ORDER BY 1",
        columns.join(",")
    ))
    .fetch_all(db.pool())
    .await
    .unwrap()
}

#[tokio::test]
async fn randomized_convergence() {
    for seed in 0..200 {
        let mut rng = Rng(seed);
        let a = replica().await;
        let b = replica().await;
        // Keep HLC ordering independent of test execution speed.
        write(&a,"UPDATE sync_state SET wall_ms=9000000000000,device_id='00000000-0000-4000-8000-000000000001'").await;
        write(&b,"UPDATE sync_state SET wall_ms=9000000000000,device_id='00000000-0000-4000-8000-000000000002'").await;
        write(&a, INITIAL).await;
        b.apply_remote_operations(&outbox(&a).await).await.unwrap();
        for (db, side) in [(&a, "a"), (&b, "b")] {
            write(db,&format!("INSERT INTO text_contexts VALUES('{side}','tag','tag','1','1','');
                INSERT INTO capture_contexts(id,note_id,context_type,text_context_id,created_at,updated_at) VALUES('t{side}','n','text','{side}','1','1');
                INSERT INTO note_memory(note_id,reps,due_at) VALUES('n',1,'2');")).await;
            for step in 0..16 {
                let id = rng.pick(4);
                let sql = match rng.pick(12) {
                    0 => format!("UPDATE notes SET body='{side}{step} two three' WHERE id='n'"),
                    1 => format!("UPDATE notes SET body='one two {side}{step}' WHERE id='n'"),
                    2 => format!(
                        "UPDATE text_contexts SET label='{side}{step}',normalized_label='{side}{step}'"
                    ),
                    3 => "DELETE FROM text_contexts".into(),
                    4 => format!(
                        "INSERT OR IGNORE INTO note_links VALUES('l{id}','n','b','c','connection','1')"
                    ),
                    5 => format!("DELETE FROM note_links WHERE id='l{id}'"),
                    6 => format!("DELETE FROM capture_contexts WHERE id='x{id}'"),
                    7 => "UPDATE note_memory SET reps=reps+1".into(),
                    8 => {
                        "UPDATE notes SET deleted_at='3' WHERE id='b' AND deleted_at IS NULL".into()
                    }
                    _ => {
                        let kind = ["image", "url", "source"][rng.pick(3)];
                        format!(
                            "INSERT OR IGNORE INTO capture_contexts(id,note_id,context_type,quote,url_value,source_uri,image_sha256,created_at,updated_at) VALUES('x{id}','n','{kind}','{side}{step}','https://test','uri','hash','1','1')"
                        )
                    }
                };
                write(db, &sql).await;
            }
        }
        let mut ops = outbox(&a).await;
        ops.extend(outbox(&b).await);
        for db in [&a, &b] {
            let before = outbox(db).await.len();
            for i in 0..ops.len() {
                let j = rng.pick(i + 1);
                ops.swap(i, j);
            }
            for chunk in ops.chunks(1 + rng.pick(13)) {
                db.apply_remote_operations(chunk).await.unwrap();
                db.apply_remote_operations(chunk).await.unwrap();
            }
            assert_eq!(outbox(db).await.len(), before);
            let reps: i64 = sqlx::query_scalar("SELECT reps FROM note_memory")
                .fetch_one(db.pool())
                .await
                .unwrap();
            assert_eq!(
                reps as usize,
                ops.iter()
                    .filter(|o| o.kind == "note_memory_review")
                    .count()
            );
        }
        for table in [
            "notes",
            "capture_contexts",
            "text_contexts",
            "text_context_aliases",
            "note_memory",
            "note_links",
            "sync_tombstones",
            "note_conflicts",
            "note_search",
            "sync_history",
        ] {
            assert_eq!(
                state(&a, table).await,
                state(&b, table).await,
                "seed {seed}, {table}"
            );
        }
    }
}

#[tokio::test]
async fn children_wait_for_parents_and_survive_outbox_drain() {
    let a = replica().await;
    let b = replica().await;
    write(&a, INITIAL).await;
    write(&a, "INSERT INTO capture_contexts(id,note_id,context_type,url_value,quote,created_at,updated_at)
        VALUES('url','n','url','https://example.org','verbatim','1','1');
        INSERT INTO capture_contexts(id,note_id,context_type,image_sha256,image_byte_len,image_mime_type,managed_path,created_at,updated_at)
        VALUES('image','n','image','digest',123,'image/png','private','1','1');
        INSERT INTO note_links VALUES('link','n','b','c','connection','1');").await;
    let ops = outbox(&a).await;
    write(&a, "DELETE FROM sync_outbox").await;
    for op in ops.iter().rev() {
        b.apply_remote_operations(std::slice::from_ref(op))
            .await
            .unwrap();
    }
    a.apply_remote_operations(&ops).await.unwrap();
    for db in [&a, &b] {
        assert!(outbox(db).await.is_empty());
        assert_eq!(state(db, "note_links").await.len(), 1);
    }
    let image:(String,i64,String,Option<String>)=sqlx::query_as(
        "SELECT image_sha256,image_byte_len,image_mime_type,managed_path FROM capture_contexts WHERE id='image'"
    ).fetch_one(b.pool()).await.unwrap();
    assert_eq!(image, ("digest".into(), 123, "image/png".into(), None));
    let found: String =
        sqlx::query_scalar("SELECT note_id FROM note_search WHERE note_search MATCH 'verbatim'")
            .fetch_one(b.pool())
            .await
            .unwrap();
    assert_eq!(found, "n");
}

#[tokio::test]
async fn unsupported_critical_operation_rolls_back_batch() {
    let a = replica().await;
    let b = replica().await;
    write(&a, INITIAL).await;
    let mut ops = outbox(&a).await;
    ops[1].kind = "future_kind".into();
    assert!(b.apply_remote_operations(&ops).await.is_err());
    assert!(state(&b, "sync_history").await.is_empty());
    ops[1].critical = false;
    b.apply_remote_operations(&ops).await.unwrap();
    assert_eq!(state(&b, "notes").await.len(), 2);
}
