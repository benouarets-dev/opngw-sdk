//! Contract tests against a real bindings proxy: opngw-agent's test-only RPC server
//! (scripts/bindings-rpc-test-server.sh there) in front of a real storage node and database node.
//!
//! Set OPNGW_SDK_TEST_RPC_URL (e.g. http://127.0.0.1:7787); skipped otherwise. The server's
//! bindings: files (bucket), archive (a bucket with versioning, ADR-0107), cache (SQLite), gone (SQLite without a database), db (PostgreSQL),
//! payments (a service binding to an echo server), down (a service binding without a target),
//! config (a KV namespace), jobs and jobs-dlq (queues), checkout (a workflow binding to a
//! stand-in of the control plane, whose status answers carry the params and events as output);
//! in some setups also mail (an email binding) and vectors (a vector index: 3 dimensions,
//! cosine, a metadata index on genre).

use std::collections::BTreeMap;
use std::sync::OnceLock;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use bytes::Bytes;
use opngw::bucket::{
    GetOptions, HttpMetadata, ListOptions, ListVersionsOptions, ObjectRange, PutOptions, Range,
};
use opngw::kv::{GetOptions as KvGet, ListOptions as KvList, PutOptions as KvPut};
use opngw::postgres::{ConnInfo, Role, parse_connection_string};
use opngw::queue::{MessageBody, PullOptions, QueueMessage, Retry};
use opngw::workflow_binding::{CreateOptions, valid_instance_id};
use opngw::{BindingConfig, Env, ErrorKind, OptionalExt, RequestBody};
use serde_json::{Value as Json, json};

fn url() -> Option<String> {
    std::env::var("OPNGW_SDK_TEST_RPC_URL")
        .ok()
        .filter(|u| !u.is_empty())
}

macro_rules! contract {
    () => {
        match url() {
            Some(u) => u,
            None => {
                eprintln!("OPNGW_SDK_TEST_RPC_URL is not set: skipped");
                return;
            }
        }
    };
}

fn run_id() -> &'static str {
    static RUN: OnceLock<String> = OnceLock::new();
    RUN.get_or_init(|| {
        format!(
            "rs-{}",
            SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        )
    })
}

async fn contract_env(url: &str, extra: &[(&str, &str)]) -> Env {
    let mut b = Env::builder().url(url).vars([("X", "y")]);
    for (name, kind) in extra {
        b = b.binding(*name, BindingConfig::new(*kind));
    }
    let env = b.build().unwrap();
    env.discover().await.unwrap();
    env
}

/// A raw request: (status, x-opngw-error).
async fn raw(url: &str, method: &str, path: &str, body: Option<&str>) -> (u16, String) {
    let env = Env::builder()
        .url(url)
        .vars([("X", "y")])
        .binding(
            "raw",
            BindingConfig {
                target: Some(url.to_string()),
                ..BindingConfig::new("service")
            },
        )
        .build()
        .unwrap();
    let request = http::Request::builder()
        .method(method)
        .uri(path)
        .body(body.map_or_else(RequestBody::empty, |b| RequestBody::from(b.to_string())))
        .unwrap();
    let res = env.service("raw").unwrap().fetch(request).await.unwrap();
    let code = res
        .headers()
        .get("x-opngw-error")
        .and_then(|v| v.to_str().ok())
        .unwrap_or_default()
        .to_string();
    let status = res.status().as_u16();
    let _ = res.into_body().bytes().await;
    (status, code)
}

fn repeat(byte: u8, size: usize) -> RequestBody {
    let chunks = (0..size.div_ceil(1 << 20)).map(move |i| {
        let n = (size - i * (1 << 20)).min(1 << 20);
        Ok::<_, std::io::Error>(Bytes::from(vec![byte; n]))
    });
    RequestBody::stream(Iter(chunks))
}

/// A stream over an iterator (the tests need no futures crate).
struct Iter<I>(I);
impl<I: Iterator + Unpin> futures_core::Stream for Iter<I> {
    type Item = I::Item;
    fn poll_next(
        mut self: std::pin::Pin<&mut Self>,
        _: &mut std::task::Context<'_>,
    ) -> std::task::Poll<Option<I::Item>> {
        std::task::Poll::Ready(self.0.next())
    }
}

#[tokio::test]
async fn discovery_and_calls() {
    let url = contract!();
    let env = contract_env(&url, &[]).await;
    // mail (an email binding) and vectors (a vector index) are there in some setups only.
    let names: Vec<String> = env
        .names()
        .into_iter()
        .filter(|n| {
            !["mail", "vectors", "images", "browser", "stream", "media"].contains(&n.as_str())
        })
        .collect();
    assert_eq!(
        names,
        [
            "archive", "cache", "checkout", "config", "db", "down", "files", "gone", "jobs",
            "jobs-dlq", "payments"
        ]
    );
    let missing = format!("/v1/buckets/files/objects/{}-missing", run_id());
    for (method, path, code, status) in [
        ("GET", "/v1/nope", "unknown_call", 404),
        ("POST", "/v1/bindings", "method_not_allowed", 405),
        (
            "PATCH",
            "/v1/buckets/files/objects/x",
            "method_not_allowed",
            405,
        ),
        ("GET", "/v1/sqlite/cache/query", "method_not_allowed", 405),
        (
            "HEAD",
            "/v1/buckets/nope/objects/x",
            "binding_not_found",
            404,
        ),
        ("HEAD", missing.as_str(), "object_not_found", 404),
    ] {
        assert_eq!(
            raw(&url, method, path, None).await,
            (status, code.to_string()),
            "{method} {path}"
        );
    }
}

#[tokio::test]
async fn sqlite() {
    let url = contract!();
    let env = contract_env(&url, &[("nope", "sqlite")]).await;
    let db = env.sqlite("cache").unwrap();
    let table = format!("t_{}", run_id().replace('-', "_"));
    db.exec(&format!(
        "CREATE TABLE {table} (id INTEGER PRIMARY KEY, big INTEGER, flag INTEGER, data BLOB, r REAL, t TEXT)"
    ))
    .await
    .unwrap();
    let result = async {
        let meta = db
            .prepare(format!(
                "INSERT INTO {table} (id, big, flag, data, r, t) VALUES (?, ?, ?, ?, ?, ?)"
            ))
            .bind((i64::MAX, i64::MIN, true, vec![0u8, 255], 3.0, "zwölf"))
            .run()
            .await
            .unwrap()
            .meta;
        assert_eq!((meta.changes, meta.last_row_id), (1, i64::MAX));
        let row = db
            .prepare(format!(
                "SELECT id, big, flag, data, r, typeof(r) AS tr, t FROM {table}"
            ))
            .first()
            .await
            .unwrap()
            .unwrap();
        assert_eq!(
            row.value("id"),
            Some(&opngw::sqlite::Value::Text("9223372036854775807".into()))
        );
        assert_eq!(
            row.value("big"),
            Some(&opngw::sqlite::Value::Text("-9223372036854775808".into()))
        );
        #[derive(serde::Deserialize, Debug, PartialEq)]
        struct R {
            id: i64,
            big: i64,
            flag: bool,
            data: Vec<u8>,
            r: f64,
            tr: String,
            t: String,
        }
        assert_eq!(
            row.deserialize::<R>().unwrap(),
            R {
                id: i64::MAX,
                big: i64::MIN,
                flag: true,
                data: vec![0, 255],
                r: 3.0,
                tr: "real".into(),
                t: "zwölf".into()
            }
        );
        let e = db
            .prepare("SELECT * FROM missing_table")
            .all()
            .await
            .unwrap_err();
        assert_eq!((e.kind(), e.code()), (ErrorKind::Sqlite, "sql"));
        let e = db
            .batch([
                db.prepare(format!("INSERT INTO {table} (id) VALUES (1)")),
                db.prepare("INSERT INTO nowhere VALUES (1)"),
            ])
            .await
            .unwrap_err();
        assert_eq!(e.kind(), ErrorKind::Sqlite);
        let n: Option<i64> = db
            .prepare(format!("SELECT count(*) AS n FROM {table}"))
            .first_value("n")
            .await
            .unwrap();
        assert_eq!(n, Some(1));
        // Sessions (opngw ADR-0125): servers before read replicas send no bookmark.
        let session = db.with_session(opngw::sqlite::SessionConstraint::FirstPrimary);
        let n: Option<i64> = session
            .prepare(format!("SELECT count(*) AS n FROM {table}"))
            .first_value("n")
            .await
            .unwrap();
        assert_eq!(n, Some(1));
        if let Some(b) = session.bookmark() {
            let (g, s) = b.split_once('-').unwrap();
            assert!(g.len() == 16 && s.len() == 16, "bookmark {b}");
        }
        assert!(
            db.prepare(format!("SELECT * FROM {table} WHERE id = 5"))
                .first()
                .await
                .unwrap()
                .is_none()
        );
        let results = db
            .batch([
                db.prepare(format!("INSERT INTO {table} (id) VALUES (?)"))
                    .bind(1),
                db.prepare(format!("SELECT id FROM {table} ORDER BY id")),
            ])
            .await
            .unwrap();
        let ids: Vec<(i64,)> = results[1].deserialize().unwrap();
        assert_eq!(ids, vec![(1,), (i64::MAX,)]);
    };
    result.await;
    db.exec(&format!("DROP TABLE {table}")).await.unwrap();
    let kind = |r: opngw::Result<opngw::sqlite::QueryResult>| r.unwrap_err().kind();
    assert_eq!(
        kind(env.sqlite("nope").unwrap().prepare("SELECT 1").all().await),
        ErrorKind::BindingNotFound
    );
    assert_eq!(
        kind(env.sqlite("gone").unwrap().prepare("SELECT 1").all().await),
        ErrorKind::Unavailable
    );
    let wrong = Env::builder()
        .url(&url)
        .vars([("X", "y")])
        .binding("files", BindingConfig::new("sqlite"))
        .build()
        .unwrap();
    assert_eq!(
        kind(
            wrong
                .sqlite("files")
                .unwrap()
                .prepare("SELECT 1")
                .all()
                .await
        ),
        ErrorKind::WrongKind
    );
}

#[tokio::test]
async fn bucket() {
    let url = contract!();
    let env = contract_env(&url, &[("nobucket", "bucket")]).await;
    let files = env.bucket("files").unwrap();
    let key = |k: &str| format!("{}/{k}", run_id());

    let meta = HttpMetadata {
        content_type: Some("text/plain; charset=utf-8".into()),
        content_language: Some("de".into()),
        content_disposition: Some("attachment; filename=\"a.txt\"".into()),
        content_encoding: None,
        cache_control: Some("max-age=60".into()),
    };
    let custom = BTreeMap::from([
        ("Owner".to_string(), "ada".to_string()),
        ("trace-id".to_string(), "1 2 3".to_string()),
    ]);
    let put = files
        .put(
            &key("a.txt"),
            "hello world",
            PutOptions {
                http_metadata: meta.clone(),
                custom_metadata: custom,
                ..Default::default()
            },
        )
        .await
        .unwrap();
    assert_eq!((put.size, put.key.as_str()), (11, key("a.txt").as_str()));
    let got = files
        .get(&key("a.txt"), GetOptions::default())
        .await
        .unwrap();
    assert_eq!(got.etag, put.etag);
    assert_eq!(got.http_metadata, meta);
    assert_eq!(
        got.custom_metadata,
        BTreeMap::from([
            ("owner".to_string(), "ada".to_string()),
            ("trace-id".to_string(), "1 2 3".to_string())
        ])
    );
    let uploaded = got.uploaded.unwrap();
    assert!(
        SystemTime::now()
            .duration_since(uploaded)
            .unwrap_or_default()
            < Duration::from_secs(600)
    );
    assert_eq!(&got.body.bytes().await.unwrap()[..], b"hello world");
    let head = files.head(&key("a.txt")).await.unwrap();
    assert_eq!((head.size, &head.http_metadata), (11, &meta));
    let part = files
        .get(
            &key("a.txt"),
            GetOptions {
                range: Some(Range::from(6)),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    assert_eq!(
        (part.size, part.range),
        (
            11,
            Some(ObjectRange {
                offset: 6,
                length: 5
            })
        )
    );
    assert_eq!(part.body.text().await.unwrap(), "world");
    let e = files
        .get(
            &key("a.txt"),
            GetOptions {
                range: Some(Range::from(50).length(2)),
                ..Default::default()
            },
        )
        .await
        .unwrap_err();
    assert_eq!(
        (e.kind(), e.size(), e.status()),
        (ErrorKind::RangeNotSatisfiable, Some(11), 416)
    );

    // Conditions.
    let get_err = |o: GetOptions| {
        let files = files.clone();
        let k = key("a.txt");
        async move { files.get(&k, o).await.map(drop).err().map(|e| e.kind()) }
    };
    assert_eq!(
        get_err(GetOptions {
            if_match: Some("nope".into()),
            ..Default::default()
        })
        .await,
        Some(ErrorKind::PreconditionFailed)
    );
    assert_eq!(
        get_err(GetOptions {
            if_none_match: Some(put.etag.clone()),
            ..Default::default()
        })
        .await,
        Some(ErrorKind::NotModified)
    );
    assert_eq!(
        get_err(GetOptions {
            if_match: Some(put.http_etag.clone()),
            if_none_match: Some("old".into()),
            ..Default::default()
        })
        .await,
        None
    );
    let at = head.uploaded.unwrap();
    let second = Duration::from_secs(1);
    assert_eq!(
        get_err(GetOptions {
            uploaded_before: Some(at),
            ..Default::default()
        })
        .await,
        None
    );
    assert_eq!(
        get_err(GetOptions {
            uploaded_before: Some(at - second),
            ..Default::default()
        })
        .await,
        Some(ErrorKind::PreconditionFailed)
    );
    assert_eq!(
        get_err(GetOptions {
            uploaded_after: Some(at - second),
            ..Default::default()
        })
        .await,
        None
    );
    assert_eq!(
        get_err(GetOptions {
            uploaded_after: Some(at),
            ..Default::default()
        })
        .await,
        Some(ErrorKind::NotModified)
    );
    for options in [
        PutOptions {
            if_none_match: Some("*".into()),
            ..Default::default()
        },
        PutOptions {
            if_match: Some("other".into()),
            ..Default::default()
        },
        PutOptions {
            if_none_match: Some(put.etag.clone()),
            ..Default::default()
        },
        PutOptions {
            uploaded_before: Some(at - second),
            ..Default::default()
        },
        PutOptions {
            uploaded_after: Some(at),
            ..Default::default()
        },
    ] {
        let e = files.put(&key("a.txt"), "v2", options).await.unwrap_err();
        assert_eq!(e.kind(), ErrorKind::PreconditionFailed);
    }
    let e = files
        .put(
            &key("none"),
            "x",
            PutOptions {
                if_match: Some("*".into()),
                ..Default::default()
            },
        )
        .await
        .unwrap_err();
    assert_eq!(e.kind(), ErrorKind::PreconditionFailed);
    let cond = files
        .put(
            &key("cond"),
            "v1",
            PutOptions {
                if_none_match: Some("*".into()),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    // A streamed conditional upload the proxy refuses early (and closes), several times over, and
    // in between unconditional calls on the pool.
    for _ in 0..5 {
        let e = files
            .put(
                &key("cond"),
                repeat(1, 9 << 20),
                PutOptions {
                    if_match: Some("stale".into()),
                    ..Default::default()
                },
            )
            .await
            .unwrap_err();
        assert_eq!(e.kind(), ErrorKind::PreconditionFailed, "{e}");
        files.head(&key("cond")).await.unwrap();
    }
    let big = files
        .put(
            &key("cond"),
            repeat(1, 9 << 20),
            PutOptions {
                if_match: Some(cond.etag.clone()),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    assert!(big.etag.ends_with("-2"), "{}", big.etag);

    // Metadata limits.
    let with = |pairs: &[(&str, String)]| PutOptions {
        custom_metadata: pairs
            .iter()
            .map(|(k, v)| (k.to_string(), v.clone()))
            .collect(),
        ..Default::default()
    };
    files
        .put(
            &key("m1"),
            "x",
            with(&[("a", "x".repeat(1024)), ("b", "y".repeat(1022))]),
        )
        .await
        .unwrap();
    let e = files
        .put(
            &key("m2"),
            "x",
            with(&[("a", "x".repeat(1024)), ("b", "y".repeat(1023))]),
        )
        .await
        .unwrap_err();
    assert_eq!(e.kind(), ErrorKind::TooLarge);
    let e = files
        .put(&key("m3"), "x", with(&[("a", "ü".into())]))
        .await
        .unwrap_err();
    assert_eq!(e.kind(), ErrorKind::Invalid);

    // Keys.
    let long = "k".repeat(1024 - run_id().len() - 1);
    let keys = [
        "ü/ß €.txt",
        "a b+c%20d?e#f&g=h",
        "a/./b",
        "x/../y",
        "../up",
        "trail/",
        "a//b",
        "(1)!*'~",
        long.as_str(),
    ];
    for k in keys {
        files
            .put(&key(k), k.to_string(), PutOptions::default())
            .await
            .unwrap();
        let o = files.get(&key(k), GetOptions::default()).await.unwrap();
        assert_eq!(o.body.text().await.unwrap(), k);
    }
    let listed: Vec<String> = files
        .list_all(ListOptions {
            prefix: Some(format!("{}/", run_id())),
            limit: Some(3),
            ..Default::default()
        })
        .collect()
        .await
        .unwrap()
        .into_iter()
        .map(|o| o.key)
        .collect();
    for k in keys {
        assert!(listed.contains(&key(k)), "{k}");
    }
    let e = files
        .put(&key(&"k".repeat(1024)), "x", PutOptions::default())
        .await
        .unwrap_err();
    assert_eq!(e.kind(), ErrorKind::Invalid);

    // Folders, a streamed body in parts, a reader, delete.
    for k in ["dir/one", "dir/sub/two"] {
        files
            .put(&key(k), k.to_string(), PutOptions::default())
            .await
            .unwrap();
    }
    let page = files
        .list(&ListOptions {
            prefix: Some(key("dir/")),
            delimiter: Some("/".into()),
            ..Default::default()
        })
        .await
        .unwrap();
    assert_eq!(
        page.objects
            .iter()
            .map(|o| o.key.clone())
            .collect::<Vec<_>>(),
        [key("dir/one")]
    );
    assert_eq!(page.delimited_prefixes, [key("dir/sub/")]);
    assert_eq!((page.truncated, page.cursor), (false, None));
    let stream = files
        .put(&key("big.bin"), repeat(9, 9 << 20), PutOptions::default())
        .await
        .unwrap();
    assert_eq!(stream.size, 9 << 20);
    assert!(stream.etag.ends_with("-2"));
    let sized = files
        .put(
            &key("sized.bin"),
            repeat(8, 3 << 20).with_length(3 << 20),
            PutOptions::default(),
        )
        .await
        .unwrap();
    assert_eq!(sized.size, 3 << 20);
    let reader = files
        .put(
            &key("reader.bin"),
            RequestBody::reader(std::io::Cursor::new(vec![5u8; 200_000])),
            PutOptions::default(),
        )
        .await
        .unwrap();
    assert_eq!(reader.size, 200_000);
    let tail = files
        .get(
            &key("big.bin"),
            GetOptions {
                range: Some(Range::suffix(4)),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    assert_eq!(&tail.body.bytes().await.unwrap()[..], &[9u8; 4]);
    files.delete([key("dir/one"), key("never")]).await.unwrap();
    let e = files
        .get(&key("dir/one"), GetOptions::default())
        .await
        .unwrap_err();
    assert_eq!(
        (e.kind(), e.code()),
        (ErrorKind::ObjectNotFound, "object_not_found")
    );
    assert!(
        files
            .head(&key("dir/one"))
            .await
            .optional()
            .unwrap()
            .is_none()
    );

    let missing = env.bucket("nobucket").unwrap();
    assert_eq!(
        missing
            .get("x", GetOptions::default())
            .await
            .unwrap_err()
            .kind(),
        ErrorKind::BindingNotFound
    );
    assert_eq!(
        missing.head("x").await.unwrap_err().kind(),
        ErrorKind::BindingNotFound
    );
    assert_eq!(
        missing
            .put("x", "y", PutOptions::default())
            .await
            .unwrap_err()
            .kind(),
        ErrorKind::BindingNotFound
    );
    assert_eq!(
        missing.delete(["x"]).await.unwrap_err().kind(),
        ErrorKind::BindingNotFound
    );
    assert_eq!(
        missing
            .list(&ListOptions::default())
            .await
            .unwrap_err()
            .kind(),
        ErrorKind::BindingNotFound
    );
}

/// Versions of a bucket with versioning (opngw ADR-0107): ids on put and head, reads, deletes
/// and markers by version id, and the listing by key with a cursor.
#[tokio::test]
async fn bucket_versions() {
    let url = contract!();
    let env = contract_env(&url, &[]).await;
    let archive = env.bucket("archive").unwrap();
    let key = format!("{}/versions/doc", run_id());
    let prefix = format!("{}/versions/", run_id());
    let v1 = archive
        .put(&key, "one", PutOptions::default())
        .await
        .unwrap();
    let v2 = archive
        .put(&key, "two", PutOptions::default())
        .await
        .unwrap();
    let (id1, id2) = (v1.version_id.unwrap(), v2.version_id.unwrap());
    assert_ne!(id1, id2);
    let head = archive.head(&key).await.unwrap();
    assert_eq!(head.version_id.as_deref(), Some(id2.as_str()));
    let old = archive
        .get(
            &key,
            GetOptions {
                version_id: Some(id1.clone()),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    assert_eq!(old.version_id.as_deref(), Some(id1.as_str()));
    assert_eq!(&old.body.bytes().await.unwrap()[..], b"one");
    assert_eq!(
        archive
            .head_version(&key, "no-such-version")
            .await
            .unwrap_err()
            .kind(),
        ErrorKind::ObjectNotFound
    );
    archive
        .put(&format!("{prefix}other"), "x", PutOptions::default())
        .await
        .unwrap();
    archive.delete([&key]).await.unwrap();
    assert_eq!(
        archive.head(&key).await.unwrap_err().kind(),
        ErrorKind::ObjectNotFound
    );
    let page = archive
        .list_versions(&ListVersionsOptions {
            prefix: Some(prefix.clone()),
            limit: Some(1),
            ..Default::default()
        })
        .await
        .unwrap();
    assert!(page.truncated && page.cursor.is_some(), "{page:?}");
    assert_eq!(page.versions.len(), 3, "{page:?}");
    assert!(page.versions[0].delete_marker && page.versions[0].latest);
    assert_eq!(page.versions[1].version_id, id2);
    assert_eq!(page.versions[2].version_id, id1);
    let marker = page.versions[0].version_id.clone();
    assert_eq!(
        archive
            .head_version(&key, &marker)
            .await
            .unwrap_err()
            .kind(),
        ErrorKind::ObjectNotFound
    );
    let next = archive
        .list_versions(&ListVersionsOptions {
            prefix: Some(prefix.clone()),
            cursor: page.cursor.clone(),
            ..Default::default()
        })
        .await
        .unwrap();
    assert!(!next.truncated, "{next:?}");
    assert_eq!(next.versions.len(), 1);
    assert_eq!(next.versions[0].key, format!("{prefix}other"));
    archive.delete_version(&key, &marker).await.unwrap();
    let head = archive.head(&key).await.unwrap();
    assert_eq!(head.version_id.as_deref(), Some(id2.as_str()));
    archive.delete_version(&key, &id1).await.unwrap();
    assert_eq!(
        archive
            .get(
                &key,
                GetOptions {
                    version_id: Some(id1.clone()),
                    ..Default::default()
                },
            )
            .await
            .unwrap_err()
            .kind(),
        ErrorKind::ObjectNotFound
    );
    assert_eq!(
        archive.delete_version(&key, "").await.unwrap_err().kind(),
        ErrorKind::Invalid
    );
    // An unversioned bucket: no version ids, the listing has "null".
    let files = env.bucket("files").unwrap();
    let plain_key = format!("{}/plain", run_id());
    let plain = files
        .put(&plain_key, "p", PutOptions::default())
        .await
        .unwrap();
    assert_eq!(plain.version_id, None);
    let listed = files
        .list_versions(&ListVersionsOptions {
            prefix: Some(plain_key),
            ..Default::default()
        })
        .await
        .unwrap();
    assert_eq!(listed.versions.len(), 1, "{listed:?}");
    assert_eq!(listed.versions[0].version_id, "null");
}

#[tokio::test]
async fn postgres_accessor() {
    let url = contract!();
    let db = contract_env(&url, &[]).await.postgres("db").unwrap();
    let app = db.info(Role::App).await.unwrap();
    assert_eq!(
        app,
        ConnInfo {
            connection_string:
                "postgres://shop_app:app%20p%40ss%2Fword@db:5432/shop?sslmode=disable".into(),
            host: "db".into(),
            port: 5432,
            database: "shop".into(),
            user: "shop_app".into(),
            password: "app p@ss/word".into(),
        }
    );
    let owner = db.info(Role::Owner).await.unwrap();
    assert_eq!(
        (owner.user.as_str(), owner.password.as_str()),
        ("shop_owner", "owner-secret")
    );
    let parsed = parse_connection_string(&owner.connection_string).unwrap();
    assert_eq!(
        (parsed.user.as_str(), parsed.password.as_str()),
        ("shop_owner", "owner-secret")
    );
}

#[tokio::test]
async fn service() {
    let url = contract!();
    let env = contract_env(&url, &[]).await;
    let payments = env.service("payments").unwrap();
    let request = http::Request::post("http://payments/charges/7?currency=EUR")
        .header("content-type", "text/plain")
        .header("x-opngw-caller", "forged/production")
        .body("7 EUR")
        .unwrap();
    let res = payments.fetch(request).await.unwrap();
    assert_eq!(res.status(), 200);
    assert_eq!(res.headers()["x-echo"], "1");
    let echo: Json = res.into_body().json().await.unwrap();
    for (k, v) in [
        ("method", "POST"),
        ("path", "/charges/7"),
        ("query", "currency=EUR"),
        ("host", "api"),
        ("caller", "a/production"),
        ("content_type", "text/plain"),
        ("body", "7 EUR"),
    ] {
        assert_eq!(echo[k], v, "{k}");
    }
    let teapot = payments
        .fetch(
            http::Request::get("http://payments/status/418")
                .body(())
                .unwrap(),
        )
        .await
        .unwrap();
    assert_eq!(teapot.status(), 418);
    let upload = payments
        .fetch(
            http::Request::put("http://payments/upload")
                .body(repeat(97, 3 << 20))
                .unwrap(),
        )
        .await
        .unwrap();
    assert_eq!(
        upload.into_body().json::<Json>().await.unwrap()["size"],
        3 << 20
    );
    let down = env
        .service("down")
        .unwrap()
        .fetch(http::Request::get("http://down/").body(()).unwrap())
        .await
        .unwrap_err();
    assert_eq!(down.kind(), ErrorKind::Unavailable);
    assert_eq!(
        env.service("files").unwrap_err().kind(),
        ErrorKind::WrongKind
    );
}

#[tokio::test]
async fn kv() {
    let url = contract!();
    let config = contract_env(&url, &[]).await.kv("config").unwrap();
    let k = |name: &str| format!("{}/{name}", run_id());

    let e = config
        .get(&k("nothing"), KvGet::default())
        .await
        .unwrap_err();
    assert_eq!(e.kind(), ErrorKind::KeyNotFound);
    config
        .put(
            &k("user/1 ä"),
            vec![0u8, 1, 255],
            KvPut {
                expiration_ttl: Some(Duration::from_secs(3600)),
                metadata: Some(json!({"plan": "proé"})),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    let value = config.get(&k("user/1 ä"), KvGet::default()).await.unwrap();
    assert_eq!(&value.value[..], &[0, 1, 255]);
    assert_eq!(value.metadata, Some(json!({"plan": "proé"})));
    assert!(value.expiration.unwrap() > SystemTime::now());
    for name in ["user/2", "user/3"] {
        config
            .put(&k(name), name.to_string(), KvPut::default())
            .await
            .unwrap();
    }
    let many = config
        .get_many(&[&k("user/2"), &k("nothing")], KvGet::default())
        .await
        .unwrap();
    assert_eq!(&many[&k("user/2")].as_ref().unwrap().value[..], b"user/2");
    assert!(many[&k("nothing")].is_none());
    let first = config
        .list(&KvList {
            prefix: Some(k("user/")),
            limit: Some(2),
            ..Default::default()
        })
        .await
        .unwrap();
    assert!(!first.list_complete);
    assert_eq!(
        first
            .keys
            .iter()
            .map(|x| x.name.clone())
            .collect::<Vec<_>>(),
        [k("user/1 ä"), k("user/2")]
    );
    assert_eq!(first.keys[0].metadata, Some(json!({"plan": "proé"})));
    let rest = config
        .list(&KvList {
            prefix: Some(k("user/")),
            cursor: first.cursor.clone(),
            ..Default::default()
        })
        .await
        .unwrap();
    assert_eq!((rest.list_complete, rest.cursor.as_deref()), (true, None));
    assert_eq!(
        rest.keys.iter().map(|x| x.name.clone()).collect::<Vec<_>>(),
        [k("user/3")]
    );
    config.delete(&k("user/3")).await.unwrap();
    let gone = config
        .get(
            &k("user/3"),
            KvGet {
                cache_ttl: Some(Duration::from_secs(30)),
            },
        )
        .await
        .optional()
        .unwrap();
    assert!(gone.is_none());
    let e = config
        .put(
            &k("x"),
            "v",
            KvPut {
                expiration_ttl: Some(Duration::from_secs(5)),
                ..Default::default()
            },
        )
        .await
        .unwrap_err();
    assert_eq!(e.kind(), ErrorKind::Invalid);
    let now = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_secs();
    let at = UNIX_EPOCH + Duration::from_secs(now + 7200);
    config
        .put(
            &k("absolute"),
            "a",
            KvPut {
                expiration: Some(at),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    assert_eq!(
        config
            .get(&k("absolute"), KvGet::default())
            .await
            .unwrap()
            .expiration,
        Some(at)
    );
    let listed = config
        .list(&KvList {
            prefix: Some(k("absolute")),
            ..Default::default()
        })
        .await
        .unwrap();
    assert_eq!(listed.keys[0].expiration, Some(at));
    let soon = UNIX_EPOCH + Duration::from_secs(now + 10);
    let e = config
        .put(
            &k("x"),
            "v",
            KvPut {
                expiration: Some(soon),
                ..Default::default()
            },
        )
        .await
        .unwrap_err();
    assert_eq!(e.kind(), ErrorKind::Invalid);
    config.delete(&k("absolute")).await.unwrap();
}

#[tokio::test]
async fn queue() {
    let url = contract!();
    let env = contract_env(&url, &[]).await;
    let jobs = env.queue("jobs").unwrap();
    // Leftovers of earlier runs.
    loop {
        let left = jobs
            .pull(PullOptions {
                batch_size: Some(100),
                ..Default::default()
            })
            .await
            .unwrap();
        if left.is_empty() {
            break;
        }
        let leases: Vec<String> = left.iter().filter_map(|m| m.lease_id.clone()).collect();
        jobs.ack(&leases.iter().map(String::as_str).collect::<Vec<_>>(), &[])
            .await
            .unwrap();
    }
    jobs.send_json(&json!({"run": run_id()})).await.unwrap();
    jobs.send_batch(
        vec![
            QueueMessage::text("zwei"),
            QueueMessage::bytes(vec![0, 1]),
            QueueMessage::from(json!(4)).delay(Duration::from_secs(3600)),
        ],
        None,
    )
    .await
    .unwrap();
    let pulled = jobs
        .pull(PullOptions {
            batch_size: Some(10),
            visibility_timeout: Some(Duration::from_millis(1)),
        })
        .await
        .unwrap();
    assert_eq!(
        pulled.iter().map(|m| m.body()).collect::<Vec<_>>(),
        [
            MessageBody::Json(json!({"run": run_id()})),
            MessageBody::Text("zwei".into()),
            MessageBody::Bytes(vec![0, 1])
        ]
    );
    assert_eq!(pulled[0].attempts, 1);
    tokio::time::sleep(Duration::from_millis(10)).await;
    let again = jobs.pull(PullOptions::default()).await.unwrap();
    assert_eq!(again.len(), 3);
    assert_eq!(again[0].attempts, 2);
    let lease = |m: &opngw::queue::Message| m.lease_id.clone().unwrap();
    let acked = jobs
        .ack(
            &[&lease(&again[0]), &lease(&again[1])],
            &[Retry {
                lease_id: lease(&again[2]),
                delay: None,
            }],
        )
        .await
        .unwrap();
    assert_eq!(acked, (2, 1));
    assert_eq!(jobs.ack(&[&lease(&pulled[0])], &[]).await.unwrap().0, 0);
    let last = jobs.pull(PullOptions::default()).await.unwrap();
    assert_eq!(last.len(), 1);
    assert_eq!(last[0].attempts, 3);
    jobs.ack(&[&lease(&last[0])], &[]).await.unwrap();
    let e = jobs
        .send(QueueMessage::text("x".repeat(140_000)))
        .await
        .unwrap_err();
    assert_eq!(e.kind(), ErrorKind::TooLarge);
    assert_eq!(
        env.queue("config").unwrap_err().kind(),
        ErrorKind::WrongKind
    );
}

#[tokio::test]
async fn workflow() {
    let url = contract!();
    let env = contract_env(&url, &[]).await;
    let checkout = env.workflow("checkout").unwrap();
    let id = format!("{}-order", run_id());
    let instance = checkout
        .create(CreateOptions::id(&id).params(json!({"order": 7, "run": run_id()})))
        .await
        .unwrap();
    assert_eq!(instance.id(), id);
    let status = instance.status().await.unwrap();
    assert_eq!((status.status.as_str(), &status.error), ("queued", &None));
    let output = status.output.unwrap();
    assert_eq!(output["params"]["run"], run_id());
    assert_eq!(output["events"], json!([]));
    let taken = checkout.create(CreateOptions::id(&id)).await.unwrap_err();
    assert_eq!(
        (taken.kind(), taken.code()),
        (ErrorKind::InstanceExists, "instance_exists")
    );
    let generated = checkout.create(CreateOptions::default()).await.unwrap();
    assert!(valid_instance_id(generated.id()));
    assert_ne!(generated.id(), id);
    let second = format!("{}-second", run_id());
    let batch = checkout
        .create_batch(vec![CreateOptions::id(&id), CreateOptions::id(&second)])
        .await
        .unwrap();
    assert_eq!(
        batch.iter().map(|i| i.id().to_string()).collect::<Vec<_>>(),
        [id.clone(), second]
    );
    assert_eq!(checkout.get(&id).await.unwrap().id(), id);
    let e = checkout
        .get(&format!("{}-nothing", run_id()))
        .await
        .unwrap_err();
    assert_eq!(e.kind(), ErrorKind::InstanceNotFound);

    instance
        .send_event("approved", Some(json!({"by": "ops"})))
        .await
        .unwrap();
    assert_eq!(
        instance.status().await.unwrap().output.unwrap()["events"],
        json!([{"payload": {"by": "ops"}, "type": "approved"}])
    );
    instance.pause().await.unwrap();
    assert_eq!(instance.status().await.unwrap().status, "paused");
    instance.resume().await.unwrap();
    assert_eq!(instance.status().await.unwrap().status, "queued");
    instance.pause().await.unwrap();
    instance.restart().await.unwrap();
    assert_eq!(instance.status().await.unwrap().status, "queued");
    instance.terminate().await.unwrap();
    assert_eq!(instance.status().await.unwrap().status, "terminated");
    assert_eq!(
        instance.pause().await.unwrap_err().kind(),
        ErrorKind::InstanceFinished
    );
    assert_eq!(
        instance.resume().await.unwrap_err().kind(),
        ErrorKind::InstanceFinished
    );
    let bad = checkout
        .create(CreateOptions::id(format!("-{}", run_id())))
        .await
        .unwrap_err();
    assert_eq!(bad.kind(), ErrorKind::Invalid);
    let not_found = format!("/v1/workflow/checkout/instances/-{}", run_id());
    let stop = format!("/v1/workflow/checkout/instances/{id}/stop");
    let body = format!("{{\"id\":\"-{}\"}}", run_id());
    for (method, path, body, code, status) in [
        (
            "POST",
            "/v1/workflow/checkout/instances",
            Some(body.as_str()),
            "invalid",
            400,
        ),
        ("GET", not_found.as_str(), None, "instance_not_found", 404),
        ("POST", stop.as_str(), Some("{}"), "unknown_call", 404),
        (
            "GET",
            "/v1/workflow/checkout/instances",
            None,
            "method_not_allowed",
            405,
        ),
        (
            "POST",
            "/v1/workflow/config/instances",
            Some("{}"),
            "wrong_kind",
            409,
        ),
        (
            "POST",
            "/v1/workflow/nope/instances",
            Some("{}"),
            "binding_not_found",
            404,
        ),
    ] {
        assert_eq!(
            raw(&url, method, path, body).await,
            (status, code.to_string()),
            "{method} {path}"
        );
    }
    assert_eq!(
        env.workflow("config").unwrap_err().kind(),
        ErrorKind::WrongKind
    );
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn concurrency() {
    let url = contract!();
    let env = contract_env(&url, &[]).await;
    let db = env.sqlite("cache").unwrap();
    let big: Option<String> = db
        .prepare("SELECT ? AS big")
        .bind(1i64 << 62)
        .first_value("big")
        .await
        .unwrap();
    assert_eq!(big.as_deref(), Some("4611686018427387904"));
    let small: Option<i64> = db
        .prepare("SELECT ? AS n")
        .bind(1i64 << 40)
        .first_value("n")
        .await
        .unwrap();
    assert_eq!(small, Some(1 << 40));
    let files = env.bucket("files").unwrap();
    let key = format!("{}/concurrent.bin", run_id());
    files
        .put(&key, repeat(7, 1 << 20), PutOptions::default())
        .await
        .unwrap();
    let heads = (0..16).map(|_| {
        let files = files.clone();
        let key = key.clone();
        tokio::spawn(async move { files.head(&key).await.unwrap().size })
    });
    for h in heads {
        assert_eq!(h.await.unwrap(), 1 << 20);
    }
    files.delete([key]).await.unwrap();
}

/// The vector index calls (ADR-0126) when the test server has a vector index `vectors` (3
/// dimensions, cosine, a metadata index on genre). Every SDK's suite uses the same index, so this
/// one touches only ids rs-…, filters on lang = rs and cleans up.
#[tokio::test]
async fn vectorize() {
    use opngw::{ReturnMetadata, Vector, VectorMatches, VectorQuery};
    let url = contract!();
    let env = contract_env(&url, &[]).await;
    assert_eq!(
        env.vectorize("config").unwrap_err().kind(),
        ErrorKind::WrongKind
    );
    if env.kind("vectors").as_deref() != Some("vectorize") {
        eprintln!("the test server has no vector index vectors: skipped");
        return;
    }
    let index = env.vectorize("vectors").unwrap();
    let every = ["rs-1", "rs-2", "rs-3", "rs-4", "rs-5"];
    let task = index.clone();
    let task_url = url.clone();
    let result = async move {
        let (index, url) = (task, task_url);
        let object = |v: Json| v.as_object().cloned().unwrap();
        let mine = || object(json!({"lang": "rs"}));
        let m = index
            .upsert(&[
                Vector::new("rs-1", vec![1.0, 0.0, 0.0])
                    .namespace("rs-a")
                    .metadata(object(json!({"genre": "doc", "year": 2001, "lang": "rs"}))),
                Vector::new("rs-2", vec![0.9, 0.1, 0.0])
                    .metadata(object(json!({"genre": "news", "year": 2005, "lang": "rs"}))),
                Vector::new("rs-3", vec![0.0, 1.0, 0.0])
                    .namespace("rs-b")
                    .metadata(object(json!({"genre": "doc", "year": 1999, "lang": "rs"}))),
                Vector::new("rs-4", vec![0.0, 0.0, 1.0]).metadata(mine()),
            ])
            .await
            .unwrap();
        assert_eq!(
            (m.count, m.ids.clone()),
            (
                4,
                every[..4].iter().map(|s| s.to_string()).collect::<Vec<_>>()
            )
        );
        let m2 = index
            .insert(&[
                Vector::new("rs-1", vec![0.0, 0.0, 1.0]),
                Vector::new("rs-5", vec![0.5, 0.5, 0.0]).metadata(mine()),
            ])
            .await
            .unwrap();
        assert_eq!((m2.count, m2.ids), (1, vec!["rs-5".to_string()]));
        assert!(m2.mutation_id.parse::<i64>().unwrap() > m.mutation_id.parse::<i64>().unwrap());

        let ids = |found: &VectorMatches| -> Vec<String> {
            found.matches.iter().map(|m| m.id.clone()).collect()
        };
        let q = |filter: Json| VectorQuery {
            top_k: Some(10),
            filter: Some(object(filter)),
            ..Default::default()
        };
        let found = index
            .query(
                &[1.0, 0.0, 0.0],
                &VectorQuery {
                    top_k: Some(3),
                    filter: Some(mine()),
                    ..Default::default()
                },
            )
            .await
            .unwrap();
        assert_eq!(ids(&found), ["rs-1", "rs-2", "rs-5"]);
        assert_eq!(found.count, 3);
        assert!((found.matches[0].score - 1.0).abs() < 1e-5);
        assert!(found.matches[0].score >= found.matches[1].score);
        assert!(found.matches[0].values.is_none() && found.matches[0].metadata.is_none());
        assert_eq!(found.matches[0].namespace.as_deref(), Some("rs-a"));
        let v = [1.0, 0.0, 0.0];
        let found = index
            .query(&v, &q(json!({"lang": "rs", "genre": "doc"})))
            .await
            .unwrap();
        assert_eq!(ids(&found), ["rs-1", "rs-3"]);
        let found = index
            .query(&v, &q(json!({"lang": "rs", "year": {"$gte": 2000}})))
            .await
            .unwrap();
        assert_eq!(ids(&found), ["rs-1", "rs-2"]);
        // rs-4 and rs-5 have no genre: a missing key matches $ne.
        let found = index
            .query(&v, &q(json!({"lang": "rs", "genre": {"$ne": "doc"}})))
            .await
            .unwrap();
        assert_eq!(ids(&found), ["rs-2", "rs-5", "rs-4"]);
        let found = index
            .query(
                &v,
                &VectorQuery {
                    namespace: Some("rs-b".into()),
                    return_values: true,
                    return_metadata: ReturnMetadata::All,
                    ..Default::default()
                },
            )
            .await
            .unwrap();
        assert_eq!(ids(&found), ["rs-3"]);
        assert_eq!(
            found.matches[0].values.as_deref(),
            Some(&[0.0, 1.0, 0.0][..])
        );
        assert_eq!(
            found.matches[0].metadata,
            Some(object(json!({"genre": "doc", "year": 1999, "lang": "rs"})))
        );
        let found = index
            .query(
                &v,
                &VectorQuery {
                    top_k: Some(1),
                    filter: Some(mine()),
                    return_metadata: ReturnMetadata::Indexed,
                    ..Default::default()
                },
            )
            .await
            .unwrap();
        assert_eq!(ids(&found), ["rs-1"]);
        assert_eq!(
            found.matches[0].metadata,
            Some(object(json!({"genre": "doc"})))
        );
        let found = index
            .query_by_id(
                "rs-3",
                &VectorQuery {
                    top_k: Some(1),
                    filter: Some(mine()),
                    ..Default::default()
                },
            )
            .await
            .unwrap();
        assert_eq!(ids(&found), ["rs-3"]);
        assert!((found.matches[0].score - 1.0).abs() < 1e-5);
        let none = index
            .query_by_id("rs-missing", &VectorQuery::default())
            .await
            .unwrap();
        assert_eq!(none.count, 0);

        let got = index
            .get_by_ids(["rs-3", "rs-missing", "rs-1"])
            .await
            .unwrap();
        assert_eq!(
            got.iter().map(|v| v.id.as_str()).collect::<Vec<_>>(),
            ["rs-3", "rs-1"]
        );
        assert_eq!(got[1].values, [1.0, 0.0, 0.0]);
        assert_eq!(got[1].namespace.as_deref(), Some("rs-a"));
        let m3 = index.delete_by_ids(["rs-4", "rs-missing"]).await.unwrap();
        assert_eq!((m3.count, m3.ids), (1, vec!["rs-4".to_string()]));
        let info = index.describe().await.unwrap();
        assert_eq!((info.dimensions, info.metric.as_str()), (3, "cosine"));
        assert!(info.vector_count >= 4);
        assert!(info.processed_up_to_mutation >= 3 && info.processed_up_to_datetime > 0);

        let kind = |e: opngw::Error| e.kind();
        assert_eq!(
            kind(
                index
                    .query(&[1.0, 0.0], &VectorQuery::default())
                    .await
                    .unwrap_err()
            ),
            ErrorKind::Invalid
        );
        assert_eq!(
            kind(
                index
                    .upsert(&[Vector::new("rs-1", vec![1.0, 0.0])])
                    .await
                    .unwrap_err()
            ),
            ErrorKind::Invalid
        );
        assert_eq!(
            kind(
                index
                    .query(&v, &q(json!({"genre": {"$eq": "a", "$ne": "b"}})))
                    .await
                    .unwrap_err()
            ),
            ErrorKind::Invalid
        );
        let body = Some(r#"{"vector":[1,0,0]}"#);
        assert_eq!(
            raw(&url, "POST", "/v1/vectorize/config/query", body).await,
            (409, "wrong_kind".to_string())
        );
        assert_eq!(
            raw(&url, "POST", "/v1/vectorize/nope/query", body).await,
            (404, "binding_not_found".to_string())
        );
    };
    let outcome = tokio::spawn(result).await;
    index.delete_by_ids(every).await.unwrap();
    if let Err(e) = outcome {
        std::panic::resume_unwind(e.into_panic());
    }
}
